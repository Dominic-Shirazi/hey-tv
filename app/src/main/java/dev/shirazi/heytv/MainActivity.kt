// The app's screens. First run asks what this device is:
//   * Player — hooked up to a TV; runs CinemaHQ, the driver and the control server, and shows up
//     on the network under its name. Remotes pair by typing the 4-digit code it shows on the TV.
//   * Remote — the phone by the couch. TVs as tabs across the top, what's playing, a big talk
//     button, playback controls; it speaks the replies itself.
// Settings (servers, listening, permissions, paired TVs, role, log) live on their own page.
// Built from plain Views via ui/Ui.kt; everything is D-pad reachable (Shields have no touch).

package dev.shirazi.heytv

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.app.UiModeManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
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
import dev.shirazi.heytv.ui.DPad
import dev.shirazi.heytv.ui.Icon
import dev.shirazi.heytv.ui.MicButton
import dev.shirazi.heytv.ui.Palette
import dev.shirazi.heytv.ui.Ui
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
import org.json.JSONObject
import java.net.Inet4Address

class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefs: Prefs
    private lateinit var ui: Ui
    private enum class Page { HOME, SETTINGS }
    private var page = Page.HOME

    private var log: TextView? = null
    private val logListener: () -> Unit = { runOnUiThread { refreshLog() } }
    private var loops: Job? = null

    // remote home
    private var chips: LinearLayout? = null
    private var nowName: TextView? = null
    private var nowTitle: TextView? = null
    private var nowSub: TextView? = null
    private var mic: MicButton? = null
    private var micLabel: TextView? = null
    private var browser: Browser? = null
    private var found: List<Browser.Found> = emptyList()
    private var addDialogList: LinearLayout? = null
    private var addDialog: Dialog? = null
    @Volatile private var commandRunning = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        ui = Ui(this)
        window.statusBarColor = Palette.BG
        window.navigationBarColor = Palette.BG
        render()
    }

    override fun onResume() {
        super.onResume()
        HeyLog.addListener(logListener)
        render()
        startLoops()
    }

    override fun onPause() {
        HeyLog.removeListener(logListener)
        stopLoops()
        super.onPause()
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    @Deprecated("Activity back handling")
    override fun onBackPressed() {
        if (page == Page.SETTINGS) { page = Page.HOME; render() } else super.onBackPressed()
    }

    private fun render() {
        val content = when {
            prefs.role.isBlank() -> chooser()
            page == Page.SETTINGS -> settings()
            prefs.isRemote -> remoteHome()
            else -> playerHome()
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Palette.BG)
            addView(ScrollView(this@MainActivity).apply {
                isFillViewport = true
                addView(content, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            })
        })
        refreshLog()
    }

    // ------------------------------------------------------------------ first run

    private fun chooser(): View = ui.column(24).apply {
        val isTv = isTv()
        addView(ui.space(12))
        addView(logo(84), LinearLayout.LayoutParams(ui.dp(84), ui.dp(84)).apply { bottomMargin = ui.dp(10) })
        addView(ui.text("Hey TV", 34f, bold = true))
        addView(ui.text("What will this device do?", 17f, Palette.MUTED), ui.lp(top = 6, bottom = 24))
        addView(roleCard("📺", "TV player", "It's plugged into a TV. It plays from CinemaHQ when a remote asks." +
            if (isTv) "\nRecommended for this device." else "") { setRole(Prefs.ROLE_PLAYER) }, ui.lp(bottom = 14))
        addView(roleCard("🎙️", "Remote", "Keep it near where you sit. Say \"Hey TV\" or tap to talk, and pick which TV to control.") {
            setRole(Prefs.ROLE_REMOTE)
        })
        addView(ui.text("You can change this later in Settings.", 13f, Palette.MUTED), ui.lp(top = 18))
    }

    private fun roleCard(icon: String, title: String, sub: String, onClick: () -> Unit) = ui.row(Gravity.CENTER_VERTICAL).apply {
        setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(20))
        background = ui.pressable(Palette.SURFACE, 22, Palette.LINE)
        isFocusable = true; isClickable = true
        setOnClickListener { onClick() }
        addView(ui.text(icon, 34f), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = ui.dp(18) })
        addView(ui.column().apply {
            addView(ui.text(title, 20f, bold = true))
            addView(ui.text(sub, 14f, Palette.MUTED), ui.lp(top = 4))
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }

    private fun setRole(role: String) {
        askBatteryExemption()
        prefs.role = role
        CinemaAccessibilityService.instance?.applyRole()
        page = Page.HOME
        stopLoops(); render(); startLoops()
    }

    // ------------------------------------------------------------------ remote home

    private fun remoteHome(): View = ui.column(20).apply {
        addView(header("Hey TV", gear = true))

        chips = ui.row()
        addView(HorizontalScrollView(this@MainActivity).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
        }, ui.lp(top = 14, bottom = 16))
        renderChips()

        addView(ui.card(20).apply {
            nowName = ui.caps("").also { addView(it) }
            nowTitle = ui.text("", 24f, bold = true).also { addView(it, ui.lp(top = 6)) }
            nowSub = ui.text("", 14f, Palette.MUTED).also { addView(it, ui.lp(top = 4)) }
        })
        renderNowPlaying(null)

        // Remote layout: D-pad, then Back / talk / Home, then the playback row.
        addView(ui.row(Gravity.CENTER).apply {
            addView(DPad(this@MainActivity, ui) { k -> sendKey(k) })
        }, ui.lp(top = 24))

        addView(ui.row(Gravity.CENTER).apply {
            addView(ui.iconButton(Icon.BACK, Palette.SURFACE_2, 30, 24, "Back") { sendKey("back") }, LinearLayout.LayoutParams(ui.dp(60), ui.dp(60)))
            mic = MicButton(this@MainActivity, ui, 104) { onTalk() }.also {
                addView(it, LinearLayout.LayoutParams(ui.dp(104), ui.dp(104)).apply { leftMargin = ui.dp(36); rightMargin = ui.dp(36) })
            }
            addView(ui.iconButton(Icon.HOME, Palette.SURFACE_2, 30, 24, "Home") { sendKey("home") }, LinearLayout.LayoutParams(ui.dp(60), ui.dp(60)))
        }, ui.lp(top = 22))
        micLabel = ui.text("", 14f, Palette.MUTED).apply { gravity = Gravity.CENTER }.also { addView(it, ui.lp(top = 6, bottom = 22)) }
        updateMic()

        addView(ui.row(Gravity.CENTER).apply {
            fun add(v: View) = addView(v, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            add(ui.roundControl(Icon.STOP, "Stop") { sendText("stop") })
            add(ui.roundControl(Icon.PAUSE, "Pause") { sendText("pause") })
            add(ui.roundControl(Icon.PLAY, "Play") { sendText("resume") })
            add(ui.roundControl(Icon.SOURCE, "New source") { sendText("next source") })
            add(ui.roundControl(Icon.NEXT, "Next episode") { sendText("next episode") })
        })

        val input = ui.input("Type a command, e.g. play severance s2e3")
        addView(ui.row().apply {
            addView(input, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(ui.iconButton(Icon.SEND, Palette.ACCENT, 14, 22, "Send", android.graphics.Color.WHITE) {
                sendText(input.text.toString()); input.setText("")
            }, LinearLayout.LayoutParams(ui.dp(52), ui.dp(50)).apply { leftMargin = ui.dp(10) })
        }, ui.lp(top = 28))
        input.imeOptions = EditorInfo.IME_ACTION_SEND
        input.setOnEditorActionListener { _, _, _ -> sendText(input.text.toString()); input.setText(""); true }

        addView(ui.linkButton("Play what's open in CinemaHQ on this phone  →") { sendOpenTitle() }, ui.lp(top = 10))
    }

    private fun header(title: String, gear: Boolean = false, back: Boolean = false) = ui.row().apply {
        if (back) addView(ui.iconButton(Icon.BACK, android.graphics.Color.TRANSPARENT, 22, 22, "Back") {
            page = Page.HOME; render()
        }, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)).apply { rightMargin = ui.dp(6) })
        addView(ui.text(title, 26f, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (gear) addView(ui.iconButton(Icon.GEAR, Palette.SURFACE, 22, 22, "Settings", Palette.MUTED) {
            page = Page.SETTINGS; render()
        }, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)))
    }

    private fun renderChips() {
        val box = chips ?: return
        box.removeAllViews()
        val sel = Targets.selected(prefs)?.key
        Targets.all(prefs).forEach { t ->
            box.addView(ui.chip(t.name, t.key == sel) {
                prefs.selectedTarget = t.key
                renderChips(); renderNowPlaying(null); pollNow()
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = ui.dp(8) })
        }
        box.addView(ui.chip("＋ Add TV", false) { showAddTv() })
    }

    private fun renderNowPlaying(s: JSONObject?) {
        val t = Targets.selected(prefs)
        if (t == null) {
            nowName?.text = "NO TV YET"
            nowTitle?.text = "Add a TV to control"
            nowSub?.text = "Tap ＋ Add TV. TVs running Hey TV on this Wi-Fi show up by name."
            return
        }
        nowName?.text = t.name.uppercase()
        if (s == null) { if (nowTitle?.text.isNullOrBlank() || nowSub?.text == "") { nowTitle?.text = "…"; nowSub?.text = "Checking" }; return }
        if (s.has("unreachable")) { nowTitle?.text = "Can't reach it"; nowSub?.text = "Is it on, and on the same network or Tailscale?"; return }
        val screen = s.optString("screen")
        val show = s.optString("current_show").takeIf { it.isNotBlank() && it != "null" }
        val title = if (show != null && s.has("current_episode")) "$show · S${s.optInt("current_season")} E${s.optInt("current_episode")}"
            else s.optString("current_title").takeIf { it.isNotBlank() && it != "null" }
        val src = s.optJSONObject("current_source")?.let { "${it.optString("label")} ${it.optString("quality")}" }
        when {
            screen == "PLAYER_OR_OTHER" && title != null -> { nowTitle?.text = title; nowSub?.text = "Playing" + (src?.let { " · $it" } ?: "") }
            screen == "NOT_RUNNING" -> { nowTitle?.text = "Nothing playing"; nowSub?.text = "Say \"Hey TV, play …\"" }
            title != null -> { nowTitle?.text = title; nowSub?.text = screenWords(screen) }
            else -> { nowTitle?.text = "Nothing playing"; nowSub?.text = screenWords(screen) }
        }
    }

    private fun screenWords(screen: String) = when (screen) {
        "SOURCES" -> "Choosing a source"
        "SEARCH", "BROWSE" -> "In CinemaHQ"
        "DETAIL", "SHOW" -> "On the title page"
        "PLAYER_OR_OTHER" -> "Another app or the player"
        else -> screen.lowercase().replace('_', ' ')
    }

    private fun updateMic() {
        val st = VoiceService.state
        val listening = st == "capturing"
        val busy = st == "transcribing" || st == "executing" || commandRunning
        mic?.setState(listening, busy)
        micLabel?.text = when {
            listening -> "Listening… (tap to cancel)"
            busy || commandRunning -> "Working on it… (tap to cancel)"
            Speaker.speaking -> "Speaking…"
            st == "listening" -> "Say \"Hey TV\" — or tap to talk"
            st.startsWith("error") -> "Microphone problem: ${st.removePrefix("error: ")}"
            else -> "Tap to talk"
        }
    }

    private fun onTalk() {
        if (!haveMic()) { askMic(); return }
        // Tap again while it's listening or working = cancel.
        val st = VoiceService.state
        if (st == "capturing" || st == "transcribing" || st == "executing" || commandRunning) {
            VoiceService.cancel(this)
            Targets.selected(prefs)?.let { t -> if (commandRunning) scope.launch(Dispatchers.IO) { RemoteClient(t).cancel() } }
            micLabel?.text = "Cancelled"
            return
        }
        if (Targets.selected(prefs) == null) { showAddTv(); return }
        VoiceService.talk(this)
    }

    private fun showAddTv() {
        val d = Dialog(this)
        val body = ui.column(22).apply {
            background = ui.shape(Palette.SURFACE, 24)
            addView(ui.text("Add a TV", 22f, bold = true))
            addView(ui.text("TVs running Hey TV as a player on this Wi-Fi:", 14f, Palette.MUTED), ui.lp(top = 6, bottom = 10))
            addDialogList = ui.column().also { addView(it) }
            addView(ui.divider())
            addView(ui.text("Somewhere else (Tailscale)? Type its address:", 14f, Palette.MUTED), ui.lp(top = 6, bottom = 8))
            val addr = ui.input("100.x.y.z or 192.168.0.x")
            addView(addr)
            addView(ui.primaryButton("Pair by address") {
                val (h, p) = splitHostPort(addr.text.toString().trim())
                if (h.isBlank()) toast("Type the TV's address") else { d.dismiss(); pair(h, p) }
            }, ui.lp(top = 10))
            addView(ui.linkButton("Close") { d.dismiss() }, ui.lp(top = 4))
        }
        addDialog = d
        renderFound()
        d.setContentView(body)
        d.window?.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
        d.window?.setLayout((resources.displayMetrics.widthPixels * if (isTv()) 0.5 else 0.92).toInt(), WRAP_CONTENT)
        d.setOnDismissListener { addDialogList = null; addDialog = null }
        d.show()
    }

    private fun renderFound() {
        val list = addDialogList ?: return
        list.removeAllViews()
        if (found.isEmpty()) {
            list.addView(ui.text("Looking…", 15f, Palette.MUTED), ui.lp(bottom = 8))
            return
        }
        val paired = Targets.all(prefs).map { it.key }.toSet()
        found.forEach { f ->
            val isPaired = "${f.host}:${f.port}" in paired
            list.addView(ui.row().apply {
                setPadding(ui.dp(14), ui.dp(12), ui.dp(10), ui.dp(12))
                background = ui.shape(Palette.SURFACE_2, 16)
                addView(ui.text("📺", 22f), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = ui.dp(12) })
                addView(ui.column().apply {
                    addView(ui.text(f.name, 16f, bold = true))
                    addView(ui.text(f.host, 13f, Palette.MUTED))
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(if (isPaired) ui.text("Paired ✓", 14f, Palette.OK).apply { setPadding(ui.dp(8), 0, ui.dp(8), 0) }
                    else ui.primaryButton("Pair") { addDialog?.dismiss(); pair(f.host, f.port) }.apply { setPadding(ui.dp(18), ui.dp(9), ui.dp(18), ui.dp(9)) })
            }, ui.lp(bottom = 8))
        }
    }

    private fun pair(host: String, port: Int) {
        scope.launch {
            val asked = withContext(Dispatchers.IO) { runCatching { RemoteClient.requestPairing(host, port, prefs.displayName) } }
            val o = asked.getOrElse { toast("Couldn't reach $host: ${it.message}"); return@launch }
            val name = o.optString("name", host)
            val d = Dialog(this@MainActivity)
            val code = ui.input("0000", number = true).apply { textSize = 30f; gravity = Gravity.CENTER; letterSpacing = 0.4f }
            fun confirm() {
                d.dismiss()
                scope.launch {
                    val r = withContext(Dispatchers.IO) { runCatching { RemoteClient.confirmPairing(host, port, code.text.toString()) } }
                    r.onSuccess { t -> Targets.upsert(prefs, t); renderChips(); renderNowPlaying(null); pollNow(); toast("Paired with ${t.name}") }
                        .onFailure { toast("That didn't work: ${it.message?.substringAfter(": ")}") }
                }
            }
            code.imeOptions = EditorInfo.IME_ACTION_DONE
            code.setOnEditorActionListener { _, _, _ -> confirm(); true }
            d.setContentView(ui.column(24).apply {
                background = ui.shape(Palette.SURFACE, 24)
                addView(ui.text("Pair with $name", 22f, bold = true))
                addView(ui.text("A 4-digit code is showing on $name's screen now. Type it here.", 15f, Palette.MUTED), ui.lp(top = 6, bottom = 16))
                addView(code)
                addView(ui.primaryButton("Pair") { confirm() }, ui.lp(top = 14))
                addView(ui.linkButton("Cancel") { d.dismiss() }, ui.lp(top = 4))
            })
            d.window?.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
            d.window?.setLayout((resources.displayMetrics.widthPixels * 0.9).toInt(), WRAP_CONTENT)
            d.show()
            code.requestFocus()
        }
    }

    /** D-pad presses go straight to the TV (no talk-back, no command queue). */
    private fun sendKey(k: String) {
        val t = Targets.selected(prefs) ?: run { showAddTv(); return }
        scope.launch {
            val ok = withContext(Dispatchers.IO) { RemoteClient(t).key(k) }
            if (!ok) nowSub?.text = "Couldn't press $k on ${t.name}"
        }
    }

    private fun sendText(text: String) {
        if (text.isBlank()) return
        val t = Targets.selected(prefs) ?: run { showAddTv(); return }
        run(t) { c, ack -> c.handleText(text, ack) }
    }

    /** Reads the movie/show open in CinemaHQ on this phone and plays it on the selected TV. */
    private fun sendOpenTitle() {
        val t = Targets.selected(prefs) ?: run { showAddTv(); return }
        val svc = CinemaAccessibilityService.instance ?: run { toast("Turn on Hey TV in accessibility settings first (Settings → Permissions)"); return }
        scope.launch {
            val d = withContext(Dispatchers.Default) { runCatching { svc.driver.detailInfo() }.getOrNull() }
            if (d == null) { toast("Open a movie or show in CinemaHQ on this phone first"); return@launch }
            val intent = TvIntent(Action.PLAY, title = d.title, year = d.year, kind = if (d.isShow) Kind.TV else Kind.MOVIE, source = "send-to-tv")
            run(t) { c, ack -> c.execute(intent, ack) }
        }
    }

    private fun run(t: Target, block: suspend (RemoteClient, (String) -> Unit) -> CommandResult) {
        val speaker = Speaker.get(this)
        nowSub?.text = "Working on it…"
        commandRunning = true
        scope.launch {
            val r = try { withContext(Dispatchers.IO) { block(RemoteClient(t)) { ack -> speaker.say(ack) } } } finally { commandRunning = false }
            HeyLog.i("result: ${if (r.ok) "OK" else "FAIL"} ${r.message}")
            r.speech?.let { sp -> speaker.say(sp) { if (r.expectReply && haveMic()) VoiceService.talk(this@MainActivity) } }
            if (!r.ok && r.speech == null) toast(r.message)
            pollNow()
        }
    }

    private fun pollNow() {
        val t = Targets.selected(prefs) ?: return
        scope.launch {
            val s = withContext(Dispatchers.IO) { runCatching { RemoteClient(t).status() }.getOrElse { JSONObject().put("unreachable", true) } }
            if (Targets.selected(prefs)?.key == t.key) renderNowPlaying(s)
        }
    }

    // ------------------------------------------------------------------ player home

    private fun playerHome(): View = ui.column(28).apply {
        gravity = Gravity.CENTER_HORIZONTAL
        val wide = isTv() || resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val inner = ui.column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        addView(inner, LinearLayout.LayoutParams(if (wide) ui.dp(620) else MATCH_PARENT, WRAP_CONTENT))
        val a11y = CinemaAccessibilityService.instance != null
        inner.addView(ui.row().apply {
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(header("", gear = true))
        })
        inner.addView(logo(112), LinearLayout.LayoutParams(ui.dp(112), ui.dp(112)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        inner.addView(ui.text(prefs.displayName, 34f, bold = true).apply { gravity = Gravity.CENTER }, ui.lp(top = 6))
        inner.addView(ui.text(if (a11y) "Ready for remotes" else "Almost ready", 16f, if (a11y) Palette.OK else Palette.WARN).apply { gravity = Gravity.CENTER }, ui.lp(top = 4, bottom = 22))
        inner.addView(ui.card(22).apply {
            addView(ui.text("Pair a remote", 18f, bold = true))
            addView(ui.text("On your phone, open Hey TV → ＋ Add TV → ${prefs.displayName}. A 4-digit code will pop up on this screen.", 15f, Palette.MUTED), ui.lp(top = 6))
            val ips = allIpv4()
            val ts = ips.firstOrNull { it.startsWith("100.") }
            val lan = ips.firstOrNull { !it.startsWith("100.") }
            addView(ui.text(buildString {
                append("Address: ").append(lan ?: "?")
                append(if (ts != null) "   ·   Tailscale: $ts" else "   ·   Tailscale isn't running on this device")
            }, 13f, Palette.MUTED), ui.lp(top = 10))
        }, ui.lp(bottom = 14))
        inner.addView(ui.card(18).apply {
            addView(ui.statusRow(a11y, if (a11y) "CinemaHQ driver is on" else "Turn on Hey TV in accessibility settings", if (a11y) null else "Open") {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            })
            addView(ui.statusRow(batteryExempt(), if (batteryExempt()) "Reachable while the TV sleeps" else "May drop off the network while asleep", if (batteryExempt()) null else "Fix") { askBatteryExemption() })
            addView(ui.statusRow(cinemaInstalled(), if (cinemaInstalled()) "CinemaHQ installed" else "CinemaHQ isn't installed"))
        })
    }

    // ------------------------------------------------------------------ settings

    private fun settings(): View = ui.column(20).apply {
        addView(header("Settings", back = true), ui.lp(bottom = 12))
        val remote = prefs.isRemote

        section(this, "This device") {
            if (!remote) {
                val name = ui.input("Name remotes see", prefs.displayName)
                addView(ui.text("Name", 14f, Palette.MUTED), ui.lp(bottom = 6))
                addView(name)
                addView(ui.secondaryButton("Save name") {
                    prefs.deviceName = name.text.toString()
                    CinemaAccessibilityService.instance?.applyRole(); toast("Saved")
                }, ui.lp(top = 8))
            }
            addView(ui.text(if (remote) "This is a remote." else "This is a TV player.", 15f), ui.lp(top = if (remote) 0 else 14))
            addView(ui.linkButton(if (remote) "Make this a TV player instead" else "Make this a remote instead") {
                setRole(if (remote) Prefs.ROLE_PLAYER else Prefs.ROLE_REMOTE)
            }.apply { gravity = Gravity.START })
        }

        section(this, "Listening") {
            val running = VoiceService.state != "off"
            addView(ui.toggle("Listen for \"Hey TV\"", if (remote) "Needs the microphone" else "Uses this device's microphone", running) { on ->
                if (on) startVoice() else stopService(Intent(this@MainActivity, VoiceService::class.java))
            })
            addView(ui.toggle("Start listening after a restart", "Needs the accessibility service", prefs.voiceAutostart) { on ->
                prefs.voiceAutostart = on; if (on) startVoice()
            })
            addView(ui.toggle("Talk back", "Spoken replies through Voicebox", prefs.talkBack) { on -> prefs.talkBack = on })
        }

        section(this, "Permissions") {
            val a11y = CinemaAccessibilityService.instance != null
            addView(ui.statusRow(a11y, if (a11y) "Accessibility service on" else "Accessibility service off", "Open") {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            })
            addView(ui.statusRow(haveMic(), if (haveMic()) "Microphone allowed" else "Microphone not allowed", if (haveMic()) null else "Allow") { askMic() })
            addView(ui.statusRow(batteryExempt(), if (batteryExempt()) "Stays connected while asleep" else "Battery saving can cut the connection", if (batteryExempt()) null else "Fix") { askBatteryExemption() })
        }

        if (remote) section(this, "Paired TVs") {
            val list = Targets.all(prefs)
            if (list.isEmpty()) addView(ui.text("None yet.", 15f, Palette.MUTED))
            list.forEach { t ->
                addView(ui.row().apply {
                    setPadding(0, ui.dp(6), 0, ui.dp(6))
                    addView(ui.column().apply {
                        addView(ui.text(t.name, 16f))
                        addView(ui.text(t.key, 13f, Palette.MUTED))
                    }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    addView(ui.linkButton("Forget") { Targets.remove(prefs, t.key); render() }.apply { setTextColor(Palette.BAD) })
                })
            }
        }

        if (!remote) section(this, "Household memory") {
            val m = dev.shirazi.heytv.memory.Memory.get(this@MainActivity)
            addView(ui.text("Hey TV uses these to understand this home. Add by voice: \"remember that the Ducks means Oregon\".", 13f, Palette.MUTED), ui.lp(bottom = 8))
            val items = m.aliases().map { (k, v) -> "\"$k\" means $v" to k } + m.notes().map { it to it }
            if (items.isEmpty()) addView(ui.text("Nothing yet.", 15f, Palette.MUTED))
            items.forEach { (label, key) ->
                addView(ui.row().apply {
                    addView(ui.text(label, 15f), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    addView(ui.linkButton("Forget") { m.forget(key); render() }.apply { setTextColor(Palette.BAD) })
                })
            }
            val add = ui.input("e.g. the Ducks means Oregon Ducks")
            addView(add, ui.lp(top = 8))
            addView(ui.secondaryButton("Remember this") {
                val t = add.text.toString().trim()
                val svc = CinemaAccessibilityService.instance
                if (t.isNotEmpty() && svc != null) scope.launch(Dispatchers.Default) {
                    svc.router.handleText("remember that $t"); runOnUiThread { render() }
                }
            }, ui.lp(top = 8))
            m.watched().take(5).takeIf { it.isNotEmpty() }?.let { w ->
                addView(ui.text("Recently watched: " + w.joinToString(", ") { it.optString("title") }, 13f, Palette.MUTED), ui.lp(top = 10))
            }
        }

        if (!remote) section(this, "Try a command") {
            val cmd = ui.input("e.g. play iron man 2008")
            addView(cmd)
            addView(ui.secondaryButton("Run on this TV") {
                val svc = CinemaAccessibilityService.instance ?: run { toast("Turn on the accessibility service first"); return@secondaryButton }
                val t = cmd.text.toString()
                scope.launch(Dispatchers.Default) {
                    val r = svc.router.handleText(t)
                    HeyLog.i("result: ${if (r.ok) "OK" else "FAIL"} ${r.message}")
                }
            }, ui.lp(top = 8))
        }

        section(this, "Servers (Head-PC)") {
            val stt = ui.input("Whisper Unchained URL", prefs.sttBaseUrl)
            val tts = ui.input("Voicebox URL", prefs.ttsBaseUrl)
            val url = ui.input("Bonsai2 URL", prefs.llmBaseUrl)
            val key = ui.input(if (prefs.llmApiKey.isBlank()) "Bonsai2 API key" else "Bonsai2 API key (set — type to replace)", password = true)
            label(this, "Speech to text"); addView(stt)
            label(this, "Talk-back voice"); addView(tts)
            val tmdb = ui.input(if (prefs.tmdbKey.isBlank()) "TMDB key (optional, themoviedb.org)" else "TMDB key (set — type to replace)", password = true)
            if (!remote) {
                label(this, "Command understanding (LLM)"); addView(url); addView(key, ui.lp(top = 8))
                label(this, "Title lookups (TMDB, free key)"); addView(tmdb)
            }
            addView(ui.secondaryButton("Save") {
                prefs.sttBaseUrl = stt.text.toString(); prefs.ttsBaseUrl = tts.text.toString()
                if (!remote) {
                    prefs.llmBaseUrl = url.text.toString()
                    if (key.text.isNotBlank()) prefs.llmApiKey = key.text.toString()
                    if (tmdb.text.isNotBlank()) prefs.tmdbKey = tmdb.text.toString()
                    key.setText(""); tmdb.setText("")
                }
                toast("Saved")
            }, ui.lp(top = 12))
            if (!remote) addView(ui.text("Control address ${ipv4() ?: "?"}:${prefs.serverPort} · token ${prefs.serverToken.take(6)}…", 12f, Palette.MUTED), ui.lp(top = 10))
        }

        section(this, "Activity log") {
            log = ui.text("", 11f, Palette.MUTED).apply { typeface = android.graphics.Typeface.MONOSPACE }
            addView(log)
        }
    }

    private fun section(parent: LinearLayout, title: String, body: LinearLayout.() -> Unit) {
        parent.addView(ui.caps(title), ui.lp(top = 14, bottom = 8))
        parent.addView(ui.card(18).apply(body), ui.lp(bottom = 4))
    }

    private fun label(parent: LinearLayout, t: String) = parent.addView(ui.text(t, 14f, Palette.MUTED), ui.lp(top = 10, bottom = 6))

    // ------------------------------------------------------------------ loops

    private fun startLoops() {
        stopLoops()
        if (prefs.isRemote && page == Page.HOME) {
            browser = Browser(this) { list -> runOnUiThread { found = list; renderFound() } }.also { it.start() }
        }
        loops = scope.launch {
            var n = 0
            while (isActive) {
                updateMic()
                if (prefs.isRemote && page == Page.HOME && n % 10 == 0) pollNow()
                n++
                delay(500)
            }
        }
    }

    private fun stopLoops() {
        browser?.stop(); browser = null
        loops?.cancel(); loops = null
    }

    // ------------------------------------------------------------------ helpers

    /** The app icon (TV with antennas, "Hey" on the screen), rounded. */
    private fun logo(sizeDp: Int) = android.widget.ImageView(this).apply {
        setImageDrawable(packageManager.getApplicationIcon(applicationInfo))
        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        clipToOutline = true
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, ui.dp(sizeDp * 0.22f).toFloat()) }
        }
    }

    private fun isTv() = getSystemService(UiModeManager::class.java)?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION

    private fun cinemaInstalled() = runCatching { packageManager.getPackageInfo("com.app.mlounge", 0); true }.getOrDefault(false)

    private fun batteryExempt() = getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    /**
     * Android's power saving blocks network traffic to a sleeping device's apps, so a Player in
     * standby can't hear its Remote unless Hey TV is exempt. TV boxes may not have this screen:
     * adb shell dumpsys deviceidle whitelist +dev.shirazi.heytv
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
        startForegroundService(Intent(this, VoiceService::class.java).setAction(VoiceService.ACTION_START))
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

    private fun allIpv4(): List<String> = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())

    private fun splitHostPort(s: String): Pair<String, Int> {
        val t = s.removePrefix("http://").trimEnd('/')
        val i = t.lastIndexOf(':')
        return if (i > 0 && t.count { it == ':' } == 1) t.substring(0, i) to (t.substring(i + 1).toIntOrNull() ?: 8765) else t to 8765
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    companion object {
        private const val REQ_MIC = 11
    }
}
