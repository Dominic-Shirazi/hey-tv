// Players announce themselves on the local network (mDNS / DNS-SD, service "_heytv._tcp") under
// their display name; Remotes browse for them. mDNS doesn't cross Tailscale, so a Player there is
// added by address instead (same pairing code flow).

package dev.shirazi.heytv.remote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import dev.shirazi.heytv.util.HeyLog
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

private const val SERVICE_TYPE = "_heytv._tcp."

/** Player side: keeps this device announced while registered. */
class Announcer(context: Context) {
    private val nsd = context.applicationContext.getSystemService(NsdManager::class.java)
    private var listener: NsdManager.RegistrationListener? = null

    fun start(name: String, port: Int) {
        stop()
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute("role", "player")
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) = HeyLog.i("announced as \"${i.serviceName}\" on the network")
            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) = HeyLog.w("network announce failed ($code)")
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) {}
        }
        listener = l
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l) }.onFailure { HeyLog.w("network announce failed", it) }
    }

    fun stop() {
        listener?.let { runCatching { nsd.unregisterService(it) } }
        listener = null
    }
}

/** Remote side: what's announced right now. [onChange] runs on a background thread. */
class Browser(context: Context, private val onChange: (List<Found>) -> Unit) {
    data class Found(val name: String, val host: String, val port: Int)

    private val nsd = context.applicationContext.getSystemService(NsdManager::class.java)
    private val found = ConcurrentHashMap<String, Found>()
    // Older Android resolves one service at a time; queue them.
    private var resolver = Executors.newSingleThreadExecutor()
    private var listener: NsdManager.DiscoveryListener? = null

    fun start() {
        if (listener != null) return
        if (resolver.isShutdown) resolver = Executors.newSingleThreadExecutor()
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, code: Int) = HeyLog.w("network browse failed ($code)")
            override fun onStopDiscoveryFailed(t: String, code: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) { resolver.execute { resolve(info) } }
            override fun onServiceLost(info: NsdServiceInfo) {
                if (found.remove(info.serviceName) != null) onChange(found.values.sortedBy { it.name })
            }
        }
        listener = l
        runCatching { nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l) }.onFailure { HeyLog.w("network browse failed", it) }
    }

    fun stop() {
        listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        listener = null
        resolver.shutdownNow()
    }

    @Suppress("DEPRECATION")
    private fun resolve(info: NsdServiceInfo) {
        val done = java.util.concurrent.CountDownLatch(1)
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(i: NsdServiceInfo, code: Int) { done.countDown() }
            override fun onServiceResolved(i: NsdServiceInfo) {
                val addr = if (Build.VERSION.SDK_INT >= 34) i.hostAddresses.firstOrNull { it is Inet4Address } ?: i.hostAddresses.firstOrNull() else i.host
                addr?.hostAddress?.let { host ->
                    found[i.serviceName] = Found(i.serviceName, host, i.port)
                    onChange(found.values.sortedBy { it.name })
                }
                done.countDown()
            }
        })
        done.await(5, java.util.concurrent.TimeUnit.SECONDS)
    }
}
