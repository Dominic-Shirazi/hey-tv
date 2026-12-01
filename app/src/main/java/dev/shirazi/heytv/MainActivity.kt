// Setup + test screen: accessibility status, control-server address/token, LLM settings, a typed
// command box (same path as voice), and the live log. Built with plain Views to keep M1 small.

package dev.shirazi.heytv

import android.app.Activity
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.shirazi.heytv.driver.CinemaAccessibilityService
import dev.shirazi.heytv.util.HeyLog
import dev.shirazi.heytv.util.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.net.Inet4Address

class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefs: Prefs
    private lateinit var status: TextView
    private lateinit var log: TextView
    private val logListener: () -> Unit = { runOnUiThread { refreshLog() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }

        status = TextView(this).apply { textSize = 15f }
        col.addView(status)
        col.addView(Button(this).apply {
            text = "Open accessibility settings"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        })

        val cmd = EditText(this).apply { hint = "Command, e.g. play iron man"; setSingleLine() }
        col.addView(cmd)
        col.addView(Button(this).apply {
            text = "Run command"
            setOnClickListener {
                val svc = CinemaAccessibilityService.instance
                if (svc == null) { HeyLog.i("enable the accessibility service first"); return@setOnClickListener }
                val t = cmd.text.toString()
                scope.launch(Dispatchers.Default) {
                    val r = svc.router.handleText(t)
                    HeyLog.i("result: ${if (r.ok) "OK" else "FAIL"} ${r.message}")
                }
            }
        })

        val key = EditText(this).apply {
            hint = "Bonsai2 API key (stored on this device only)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
        }
        val url = EditText(this).apply { setText(prefs.llmBaseUrl); setSingleLine() }
        col.addView(url)
        col.addView(key)
        col.addView(Button(this).apply {
            text = "Save LLM settings"
            setOnClickListener {
                prefs.llmBaseUrl = url.text.toString()
                if (key.text.isNotBlank()) prefs.llmApiKey = key.text.toString()
                key.setText("")
                refreshStatus()
            }
        })

        log = TextView(this).apply { textSize = 11f; typeface = android.graphics.Typeface.MONOSPACE }
        col.addView(log)
        setContentView(ScrollView(this).apply { addView(col, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) })
    }

    override fun onResume() {
        super.onResume()
        HeyLog.addListener(logListener)
        refreshStatus(); refreshLog()
    }

    override fun onPause() {
        HeyLog.removeListener(logListener)
        super.onPause()
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private fun refreshStatus() {
        val on = CinemaAccessibilityService.instance != null
        status.text = buildString {
            append("Accessibility driver: ").append(if (on) "ON" else "OFF — enable 'Hey TV' in accessibility settings").append('\n')
            append("Control server: http://").append(ipv4() ?: "<ip>").append(':').append(prefs.serverPort).append("/mcp\n")
            append("Token: ").append(prefs.serverToken).append('\n')
            append("LLM: ").append(prefs.llmBaseUrl).append(if (prefs.llmApiKey.isBlank()) " (no key — regex parser only)" else " (key set)")
        }
    }

    private fun refreshLog() { log.text = HeyLog.tail(60).reversed().joinToString("\n") }

    private fun ipv4(): String? {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return null
        val lp: LinkProperties = cm.getLinkProperties(cm.activeNetwork) ?: return null
        return lp.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address }?.hostAddress
    }
}
