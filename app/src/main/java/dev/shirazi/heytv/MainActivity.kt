// Setup + test screen: accessibility status, control-server address/token, LLM settings, a typed
// command box (same path as voice), and the live log. Built with plain Views to keep M1 small.

package dev.shirazi.heytv

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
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
import dev.shirazi.heytv.voice.VoiceService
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

        col.addView(Button(this).apply {
            text = "Start listening (\"hey tv\")"
            setOnClickListener { startVoice() }
        })
        col.addView(Button(this).apply {
            text = "Stop listening"
            setOnClickListener { stopService(Intent(this@MainActivity, VoiceService::class.java)); refreshStatus() }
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
        val stt = EditText(this).apply { setText(prefs.sttBaseUrl); setSingleLine(); hint = "Whisper Unchained base URL" }
        col.addView(url)
        col.addView(key)
        col.addView(stt)
        val tts = EditText(this).apply { setText(prefs.ttsBaseUrl); setSingleLine(); hint = "Voicebox base URL (talk-back)" }
        col.addView(tts)
        col.addView(Button(this).apply {
            text = "Save LLM / STT / talk-back settings"
            setOnClickListener {
                prefs.llmBaseUrl = url.text.toString()
                prefs.sttBaseUrl = stt.text.toString()
                prefs.ttsBaseUrl = tts.text.toString()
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
            append("Voice: ").append(VoiceService.state).append(" | STT ").append(prefs.sttBaseUrl).append('\n')
            if (VoiceService.lastHeard.isNotBlank()) append("Last heard: \"").append(VoiceService.lastHeard).append("\"\n")
            append("LLM: ").append(prefs.llmBaseUrl).append(if (prefs.llmApiKey.isBlank()) " (no key — regex parser only)" else " (key set)")
        }
    }

    private fun startVoice() {
        val need = buildList {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (need.isNotEmpty()) { requestPermissions(need.toTypedArray(), REQ_MIC); return }
        startForegroundService(Intent(this, VoiceService::class.java).setAction(VoiceService.ACTION_START))
        refreshStatus()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startVoice()
    }

    private fun refreshLog() { log.text = HeyLog.tail(60).reversed().joinToString("\n") }

    private fun ipv4(): String? {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return null
        val lp: LinkProperties = cm.getLinkProperties(cm.activeNetwork) ?: return null
        return lp.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address }?.hostAddress
    }

    companion object { private const val REQ_MIC = 11 }
}
