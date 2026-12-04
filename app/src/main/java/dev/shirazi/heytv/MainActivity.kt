// The app screen. First run asks what this device is:
//   * Player — the device hooked to a TV. It runs CinemaHQ, the driver and the control server, and
//     announces itself on the network under its name. Remotes pair by typing the 4-digit code it
//     shows on the TV.
//   * Remote — the phone by the couch (or in the corner of the room). It listens for "hey TV" and
//     sends commands to the Player picked in the dropdown; it speaks the replies itself.
// Plain Views, D-pad friendly (Shields have no touchscreen).

package dev.shirazi.heytv

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.UiModeManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import dev.shirazi.heytv.command.Action
import dev.shirazi.heytv.command.CommandResult
import dev.shirazi.heytv.command.TvIntent
import dev.shirazi.heytv.driver.CinemaAccessibilityService
import dev.shirazi.heytv.driver.Kind
import dev.shirazi.heytv.remote.Browser
import dev.shirazi.heytv.remote.RemoteClient
import dev.shirazi.heytv.remote.Target
import dev.shirazi.heytv.remote.Targets
import dev.shirazi.heytv.util.HeyLog
import dev.shirazi.heytv.util.Prefs
import dev.shirazi.heytv.voice.Speaker
import dev.shirazi.heytv.voice.VoiceService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Inet4Address

class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefs: Prefs
    private var status: TextView? = null
    private var log: TextView? = null
    private val logListener: () -> Unit = { runOnUiThread { refreshLog() } }
    private var pad = 0

    // Remote screen state
    private var targetSpinner: Spinner? = null
    private var nowPlaying: TextView? = null
    private var foundBox: LinearLayout? = null
    private var browser: Browser? = null
    private var poller: Job? = null
    private var found: List<Browser.Found> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        pad = (16 * resources.displayMetrics.density).toInt()
        when (prefs.role) {
            Prefs.ROLE_PLAYER -> buildPlayer()
            Prefs.ROLE_REMOTE -> buildRemote()
            else -> buildChooser()
        }
    }

    override fun onResume() {
        super.onResume()
        HeyLog.addListener(logListener)
        refreshStatus(); refreshLog()
        if (prefs.isRemote) startRemoteLoops()
    }

    override fun onPause() {
        HeyLog.removeListener(logListener)
        browser?.stop(); browser = null
        poller?.cancel(); poller = null
        super.onPause()
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    // ------------------------------------------------------------------ first run

    private fun buildChooser() {
        val col = column()
        val isTv = getSystemService(UiModeManager::class.java)?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        col.addView(title("What is this device?"))
        col.addView(text("A Player is hooked up to a TV and plays from CinemaHQ. A Remote listens for \"hey TV\" " +
            "and controls any Player on your Wi-Fi or Tailscale. You can change this later."))
        col.addView(button(if (isTv) "Player — this is the TV box (recommended here)" else "Player — this one is hooked up to a TV") { setRole(Prefs.ROLE_PLAYER) })
        col.addView(button("Remote — I'll talk to this one") { setRole(Prefs.ROLE_REMOTE) })
        show(col)
    }

    private fun setRole(role: String) {
        askBatteryExemption()
        prefs.role = role
        CinemaAccessibilityService.instance?.applyRole()
        recreate()
    }

    // ------------------------------------------------------------------ player

    private fun buildPlayer() {
        val col = column()
        col.addView(title("Hey TV — Player"))
        status = text("").also { col.addView(it) }
        col.addView(button("Open accessibility settings (turn on 'Hey TV')") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
        col.addView(button("Stay reachable while asleep (battery exemption)") { askBatteryExemption() })

        col.addView(label("This TV's name (what remotes see)"))
        val name = EditText(this).apply { setText(prefs.displayName); setSingleLine() }
        col.addView(name)
        col.addView(button("Save name") {
            prefs.deviceName = name.text.toString()
            CinemaAccessibilityService.instance?.applyRole()
            refreshStatus()
        })

        addVoiceControls(col, "Listen for \"hey TV\" on this device too")

        col.addView(label("Try a command here"))
        val cmd = EditText(this).apply { hint = "e.g. play iron man"; setSingleLine() }
        col.addView(cmd)
        col.addView(button("Run command") {
            val svc = CinemaAccessibilityService.instance
            if (svc == null) { toast("Turn on the accessibility service first"); return@button }
            val t = cmd.text.toString()
            scope.launch(Dispatchers.Default) {
                val r = svc.router.handleText(t)
                HeyLog.i("result: ${if (r.ok) "OK" else "FAIL"} ${r.message}")
            }
        })

        addServerSettings(col, withLlm = true)
        col.addView(button("Change: make this a Remote") { setRole(Prefs.ROLE_REMOTE) })
        addLog(col)
        show(col)
    }

    // ------------------------------------------------------------------ remote

    private fun buildRemote() {
        val col = column()
        col.addView(title("Hey TV — Remote"))

        col.addView(label("Controlling"))
        val spinner = Spinner(this)
        targetSpinner = spinner
        col.addView(spinner)
        nowPlaying = text("").also { col.addView(it) }
        refreshTargets()

        col.addView(button("🎤  Talk") {
            if (!haveMic()) { askMic(); return@button }
            VoiceService.talk(this)
        }.apply { textSize = 22f; minHeight = (72 * resources.displayMetrics.density).toInt() })

        val cmd = EditText(this).apply { hint = "Or type: play severance season 2 episode 3"; setSingleLine() }
        col.addView(cmd)
        col.addView(button("Send") { sendText(cmd.text.toString()); cmd.setText("") })

        col.addView(row(
            button("Pause") { sendText("pause") },
            button("Resume") { sendText("resume") },
            button("Back") { sendText("back") },
        ))
        col.addView(row(
            button("New source") { sendText("next source") },
            button("Next episode") { sendText("next episode") },
        ))
        col.addView(button("Send what's open in CinemaHQ here to the TV") { sendOpenTitle() })

        col.addView(label("TVs on this Wi-Fi"))
        foundBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(foundBox)
        col.addView(text("Not listed (another network, Tailscale)? Add it by address:"))
        val addr = EditText(this).apply { hint = "100.x.y.z or 192.168.0.x"; setSingleLine(); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI }
        col.addView(addr)
        col.addView(button("Pair with that address") {
            val (h, p) = splitHostPort(addr.text.toString().trim())
            if (h.isBlank()) toast("Type the TV's address") else pair(h, p)
        })
        col.addView(button("Forget the selected TV") {
            Targets.selected(prefs)?.let { Targets.remove(prefs, it.key); refreshTargets() }
        })

        addVoiceControls(col, "Listen for \"hey TV\" whenever this phone is on")
        col.addView(text("Turn on the accessibility service too: it restarts listening after a reboot and " +
            "lets \"send to TV\" read CinemaHQ on this phone."))
        col.addView(button("Open accessibility settings") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
        col.addView(button("Stay reachable while asleep (battery exemption)") { askBatteryExemption() })
        status = text("").also { col.addView(it) }
        addServerSettings(col, withLlm = false)
        col.addView(button("Change: make this a Player") { setRole(Prefs.ROLE_PLAYER) })
        addLog(col)
        show(col)
    }

    private fun refreshTargets() {
        val spinner = targetSpinner ?: return
        val list = Targets.all(prefs)
        val names = if (list.isEmpty()) listOf("No TV paired yet — pick one below") else list.map { "${it.name}  (${it.host})" }
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        val sel = list.indexOfFirst { it.key == Targets.selected(prefs)?.key }
        if (sel >= 0) spinner.setSelection(sel)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                list.getOrNull(pos)?.let { if (prefs.selectedTarget != it.key) { prefs.selectedTarget = it.key; pollNow() } }
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        renderFound()
    }

    private fun startRemoteLoops() {
        browser = Browser(this) { list -> runOnUiThread { found = list; renderFound() } }.also { it.start() }
        poller = scope.launch {
            while (isActive) { pollNow(); delay(5000) }
        }
    }

    private fun pollNow() {
        val t = Targets.selected(prefs) ?: run { nowPlaying?.text = ""; return }
        scope.launch {
            val s = withContext(Dispatchers.IO) { runCatching { RemoteClient(t).status() }.getOrNull() }
            nowPlaying?.text = if (s == null) "${t.name}: not reachable right now" else describe(s)
        }
    }

    private fun describe(s: org.json.JSONObject): String {
        val screen = s.optString("screen")
        val show = s.optString("current_show").takeIf { it.isNotBlank() && it != "null" }
        val what = if (show != null && s.has("current_episode")) "$show S${s.optInt("current_season")}E${s.optInt("current_episode")}"
            else s.optString("current_title").takeIf { it.isNotBlank() && it != "null" }
        return "${s.optString("name")}: " + when {
            screen == "PLAYER_OR_OTHER" && what != null -> "playing $what"
            screen == "NOT_RUNNING" -> "CinemaHQ closed"
            what != null -> "$what (${screen.lowercase()})"
            else -> screen.lowercase()
        }
    }

    private fun renderFound() {
        val box = foundBox ?: return
        box.removeAllViews()
        val paired = Targets.all(prefs).map { it.key }.toSet()
        if (found.isEmpty()) box.addView(text("Looking… (a TV shows up here once Hey TV is running on it as a Player)"))
        found.forEach { f ->
            val isPaired = "${f.host}:${f.port}" in paired
            box.addView(button(if (isPaired) "${f.name} — paired" else "Pair with ${f.name}") { pair(f.host, f.port) })
        }
    }

    private fun pair(host: String, port: Int) {
        scope.launch {
            val asked = withContext(Dispatchers.IO) {
                runCatching { RemoteClient.requestPairing(host, port, prefs.displayName) }
            }
            val o = asked.getOrElse { toast("Couldn't reach $host: ${it.message}"); return@launch }
            val name = o.optString("name", host)
            val code = EditText(this@MainActivity).apply { inputType = InputType.TYPE_CLASS_NUMBER; hint = "4-digit code" }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Pair with $name")
                .setMessage("Type the code now showing on $name's screen.")
                .setView(code)
                .setPositiveButton("Pair") { _, _ ->
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { runCatching { RemoteClient.confirmPairing(host, port, code.text.toString()) } }
                        r.onSuccess { t -> Targets.upsert(prefs, t); refreshTargets(); pollNow(); toast("Paired with ${t.name}") }
                            .onFailure { toast("Pairing failed: ${it.message}") }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun sendText(text: String) {
        if (text.isBlank()) return
        val t = Targets.selected(prefs) ?: run { toast("Pair with a TV first"); return }
        run(t) { c, ack -> c.handleText(text, ack) }
    }

    /** Reads the movie/show open in CinemaHQ on this phone and plays it on the selected TV. */
    private fun sendOpenTitle() {
        val t = Targets.selected(prefs) ?: run { toast("Pair with a TV first"); return }
        val svc = CinemaAccessibilityService.instance ?: run { toast("Turn on the accessibility service on this phone first"); return }
        scope.launch {
            val d = withContext(Dispatchers.Default) { runCatching { svc.driver.detailInfo() }.getOrNull() }
            if (d == null) { toast("Open a movie or show in CinemaHQ on this phone first"); return@launch }
            val intent = TvIntent(Action.PLAY, title = d.title, year = d.year, kind = if (d.isShow) Kind.TV else Kind.MOVIE, source = "send-to-tv")
            run(t) { c, ack -> c.execute(intent, ack) }
        }
    }

    private fun run(t: Target, block: suspend (RemoteClient, (String) -> Unit) -> CommandResult) {
        val speaker = Speaker.get(this)
        nowPlaying?.text = "${t.name}: working…"
        scope.launch {
            val r = withContext(Dispatchers.IO) { block(RemoteClient(t)) { ack -> speaker.say(ack) } }
            HeyLog.i("result: ${if (r.ok) "OK" else "FAIL"} ${r.message}")
            r.speech?.let { sp -> speaker.say(sp) { if (r.expectReply && haveMic()) VoiceService.talk(this@MainActivity) } }
            if (!r.ok && r.speech == null) toast(r.message)
            pollNow()
        }
    }

    // ------------------------------------------------------------------ shared pieces

    private fun addVoiceControls(col: LinearLayout, autostartLabel: String) {
        col.addView(row(
            button("Start listening") { startVoice() },
            button("Stop listening") { stopService(Intent(this, VoiceService::class.java)); refreshStatus() },
        ))
        col.addView(CheckBox(this).apply {
            text = autostartLabel
            isChecked = prefs.voiceAutostart
            setOnCheckedChangeListener { _, on -> prefs.voiceAutostart = on; if (on) startVoice() }
        })
    }

    private fun addServerSettings(col: LinearLayout, withLlm: Boolean) {
        col.addView(label("Servers (Head-PC)"))
        val stt = EditText(this).apply { setText(prefs.sttBaseUrl); setSingleLine(); hint = "Whisper Unchained base URL" }
        val tts = EditText(this).apply { setText(prefs.ttsBaseUrl); setSingleLine(); hint = "Voicebox base URL (talk-back)" }
        val url = EditText(this).apply { setText(prefs.llmBaseUrl); setSingleLine(); hint = "Bonsai2 base URL" }
        val key = EditText(this).apply {
            hint = "Bonsai2 API key (stored on this device only)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
        }
        col.addView(stt); col.addView(tts)
        if (withLlm) { col.addView(url); col.addView(key) }
        col.addView(button("Save server settings") {
            prefs.sttBaseUrl = stt.text.toString()
            prefs.ttsBaseUrl = tts.text.toString()
            if (withLlm) {
                prefs.llmBaseUrl = url.text.toString()
                if (key.text.isNotBlank()) prefs.llmApiKey = key.text.toString()
                key.setText("")
            }
            refreshStatus(); toast("Saved")
        })
    }

    private fun addLog(col: LinearLayout) {
        log = TextView(this).apply { textSize = 11f; typeface = android.graphics.Typeface.MONOSPACE }
        col.addView(log)
    }

    private fun refreshStatus() {
        val st = status ?: return
        val on = CinemaAccessibilityService.instance != null
        st.text = buildString {
            append("Accessibility service: ").append(if (on) "ON" else "OFF").append('\n')
            if (!prefs.isRemote) {
                append("Name on the network: ").append(prefs.displayName).append('\n')
                append("Address: ").append(ipv4() ?: "<ip>").append(':').append(prefs.serverPort)
                    .append("  (MCP: /mcp, token ").append(prefs.serverToken.take(6)).append("…)\n")
            }
            append("Voice: ").append(VoiceService.state).append('\n')
            if (VoiceService.lastHeard.isNotBlank()) append("Last heard: \"").append(VoiceService.lastHeard).append("\"\n")
            if (!prefs.isRemote) append("LLM: ").append(if (prefs.llmApiKey.isBlank()) "no key — quick parser only" else "key set")
        }
    }

    private fun batteryExempt() = getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    /**
     * Android's power saving blocks network traffic to a sleeping device's apps, so a Player in
     * standby can't hear its Remote (and a Remote can't reach a Player) unless Hey TV is exempt.
     * TV boxes may not have this screen: adb shell dumpsys deviceidle whitelist +dev.shirazi.heytv
     */
    @android.annotation.SuppressLint("BatteryLife")
    private fun askBatteryExemption() {
        if (batteryExempt()) return
        runCatching {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:$packageName")))
        }.onFailure { HeyLog.w("battery exemption screen not available here", it) }
    }

    private fun haveMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun askMic() {
        val need = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        requestPermissions(need.toTypedArray(), REQ_MIC)
    }

    private fun startVoice() {
        if (!haveMic()) { askMic(); return }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
        startForegroundService(Intent(this, VoiceService::class.java).setAction(VoiceService.ACTION_START))
        refreshStatus()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC && haveMic()) startVoice()
    }

    private fun refreshLog() { log?.text = HeyLog.tail(60).reversed().joinToString("\n") }

    private fun ipv4(): String? {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return null
        val lp = cm.getLinkProperties(cm.activeNetwork) ?: return null
        return lp.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address }?.hostAddress
    }

    private fun splitHostPort(s: String): Pair<String, Int> {
        val t = s.removePrefix("http://").trimEnd('/')
        val i = t.lastIndexOf(':')
        return if (i > 0 && t.count { it == ':' } == 1) t.substring(0, i) to (t.substring(i + 1).toIntOrNull() ?: 8765) else t to 8765
    }

    // view helpers
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
    private fun show(col: LinearLayout) = setContentView(ScrollView(this).apply { addView(col, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) })
    private fun title(t: String) = TextView(this).apply { text = t; textSize = 22f; setPadding(0, 0, 0, pad / 2) }
    private fun label(t: String) = TextView(this).apply { text = t; textSize = 16f; setPadding(0, pad, 0, 0) }
    private fun text(t: String) = TextView(this).apply { text = t; textSize = 14f }
    private fun button(t: String, onClick: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; setOnClickListener { onClick() } }
    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { addView(it, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)) }
    }
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    companion object {
        private const val REQ_MIC = 11
        private const val REQ_NOTIF = 12
    }
}
