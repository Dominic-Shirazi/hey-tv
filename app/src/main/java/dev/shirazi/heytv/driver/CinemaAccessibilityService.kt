// The AccessibilityService that owns the CinemaHQ driver and starts the LAN control server.
// It is the long-lived component in M1: while it is enabled, the MCP/HTTP tools are reachable.

package dev.shirazi.heytv.driver

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import dev.shirazi.heytv.command.CommandRouter
import dev.shirazi.heytv.server.ControlServer
import dev.shirazi.heytv.util.HeyLog
import dev.shirazi.heytv.util.Prefs

class CinemaAccessibilityService : AccessibilityService() {

    private var server: ControlServer? = null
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
        server = ControlServer(this, prefs, router).also {
            runCatching { it.start() }.onFailure { e -> HeyLog.w("control server failed to start", e) }
        }
        HeyLog.i("accessibility service connected; control server on :${prefs.serverPort}")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Polling driver: events are not needed for M1.
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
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
