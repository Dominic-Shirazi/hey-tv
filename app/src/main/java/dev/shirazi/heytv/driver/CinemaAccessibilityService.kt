// The long-lived component: Android keeps an enabled accessibility service running and starts it
// again after a reboot, so everything that should "just be on" hangs off it.
//   * Player (the default): owns the CinemaHQ driver, runs the LAN control server, announces
//     itself on the network, and shows pairing codes as an overlay on its own screen.
//   * Remote: keeps the driver (so "send to TV" can read what's open in CinemaHQ here) but no
//     server; it sends commands to a paired Player.
//   * Both: start the "hey tv" listener if it was left on, and switch Wireless debugging back on
//     after a reboot when granted WRITE_SECURE_SETTINGS (adb shell pm grant dev.shirazi.heytv
//     android.permission.WRITE_SECURE_SETTINGS).

package dev.shirazi.heytv.driver

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import dev.shirazi.heytv.command.CommandRouter
import dev.shirazi.heytv.remote.Announcer
import dev.shirazi.heytv.server.ControlServer
import dev.shirazi.heytv.util.HeyLog
import dev.shirazi.heytv.util.Prefs
import dev.shirazi.heytv.voice.VoiceService

class CinemaAccessibilityService : AccessibilityService() {

    private var server: ControlServer? = null
    private var announcer: Announcer? = null
    private val main = Handler(Looper.getMainLooper())
    private var pairView: View? = null
    lateinit var driver: CinemaDriver
        private set
    lateinit var router: CommandRouter
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        val prefs = Prefs(this)
        driver = CinemaDriver(this, prefs)
        router = CommandRouter(driver, prefs)
        instance = this
        keepWirelessDebuggingOn()
        applyRole()
        if (prefs.voiceAutostart && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            runCatching { startForegroundService(Intent(this, VoiceService::class.java).setAction(VoiceService.ACTION_START)) }
                .onFailure { HeyLog.w("voice autostart failed", it) }
        }
    }

    /** Starts or stops the Player parts to match the current role and name (also after a change). */
    @Synchronized
    fun applyRole() {
        val prefs = Prefs(this)
        announcer?.stop(); announcer = null
        runCatching { server?.stop() }; server = null
        if (!prefs.isRemote) {
            server = ControlServer(this, prefs, router).also {
                runCatching { it.start() }.onFailure { e -> HeyLog.w("control server failed to start", e) }
            }
            announcer = Announcer(this).also { it.start(prefs.displayName, prefs.serverPort) }
            HeyLog.i("player \"${prefs.displayName}\" ready; control server on :${prefs.serverPort}")
        } else {
            HeyLog.i("remote ready (no control server)")
        }
    }

    private fun keepWirelessDebuggingOn() {
        if (checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != PackageManager.PERMISSION_GRANTED) return
        runCatching {
            if (Settings.Global.getInt(contentResolver, "adb_wifi_enabled", 0) != 1) {
                Settings.Global.putInt(contentResolver, "adb_wifi_enabled", 1)
                HeyLog.i("switched Wireless debugging back on")
            }
        }.onFailure { HeyLog.w("could not switch Wireless debugging on", it) }
    }

    /** Big code across the middle of the screen (the TV, for a Player) for two minutes. */
    fun showPairingCode(code: String, from: String) = main.post {
        hidePairingCodeNow()
        val tv = TextView(this).apply {
            text = "Hey TV pairing code\n$code\nType it on $from"
            textSize = 34f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xE0101828.toInt())
            gravity = Gravity.CENTER
            val p = (32 * resources.displayMetrics.density).toInt()
            setPadding(p, p, p, p)
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.CENTER }
        runCatching { getSystemService(WindowManager::class.java).addView(tv, lp); pairView = tv }
            .onFailure { HeyLog.w("could not show the pairing code (code $code)", it) }
        main.postDelayed({ hidePairingCodeNow() }, 120_000)
    }

    fun hidePairingCode() = main.post { hidePairingCodeNow() }

    private fun hidePairingCodeNow() {
        pairView?.let { v -> runCatching { getSystemService(WindowManager::class.java).removeView(v) } }
        pairView = null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Polling driver: events are not needed.
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        hidePairingCodeNow()
        announcer?.stop()
        runCatching { server?.stop() }
        server = null
        if (instance === this) instance = null
        HeyLog.i("accessibility service destroyed")
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: CinemaAccessibilityService? = null
            private set
    }
}
