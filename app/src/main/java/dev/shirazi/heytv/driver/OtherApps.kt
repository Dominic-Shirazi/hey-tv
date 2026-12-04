// Drivers for the other apps on the family's Shields:
//   * Al Jazeera English (net.aljazeera.english): the home screen has a "Watch Now" button for
//     the live channel (a short ad may play first).
//   * SportzX (com.sportzx.live): Live Events tab -> "Live now / Today's / All" chips -> game
//     cards ("NBA | PORTLAND TRAIL BLAZERS VS UTAH JAZZ", teamA/teamB) -> a "Multiple Streams
//     Available" list -> the player. Streams are ranked like CinemaHQ providers: one that starts
//     quickly scores up, one that fails or buffers scores down ("sx:<stream title>").
// SportzX is a classic View app with resource ids; Al Jazeera too.

package dev.shirazi.heytv.driver

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.view.accessibility.AccessibilityNodeInfo
import dev.shirazi.heytv.sports.Game
import dev.shirazi.heytv.util.HeyLog
import dev.shirazi.heytv.util.Prefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import kotlin.coroutines.resume

class OtherApps(private val svc: AccessibilityService, private val prefs: Prefs) {
    val context: android.content.Context get() = svc

    // What's on, for "new source" / pause.
    private var lastGame: Game? = null
    private var lastCardText: String? = null
    private val triedStreams = linkedSetOf<String>()
    var currentStream: String? = null
        private set

    fun foreground(): String? = activeRoot()?.packageName?.toString()

    /** The focused window on the display apps are shown on (DeX desktop on a phone Player). */
    private fun activeRoot(): AccessibilityNodeInfo? {
        val d = dev.shirazi.heytv.util.Displays.dex(svc) ?: return svc.rootInActiveWindow
        return dev.shirazi.heytv.util.Displays.windows(svc).filter { it.displayId == d && it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
            .let { ws -> ws.firstOrNull { it.isActive || it.isFocused } ?: ws.firstOrNull() }?.root ?: svc.rootInActiveWindow
    }

    /**
     * Wakes the device if it's asleep. On a Shield that also turns the TV on and switches it to
     * this input over HDMI-CEC (when the TV allows it: Anynet+ / Bravia Sync / SimpLink...).
     * Returns true if it had to wake (callers give the TV a moment).
     */
    @Suppress("DEPRECATION")
    suspend fun wakeUp(): Boolean {
        val pm = svc.getSystemService(android.os.PowerManager::class.java)
        if (pm.isInteractive) return false
        HeyLog.i("waking the device (and the TV over HDMI-CEC)")
        pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "heytv:wake")
            .acquire(5000)
        delay(3000)
        return true
    }
    fun isSportzX() = foreground() == SPORTZX
    fun isAlJazeera() = foreground() == ALJAZEERA

    /**
     * SportzX's player drops into picture-in-picture when another app opens, so the old game keeps
     * playing in a corner. Leave its player first (Back) whenever we switch to something else.
     */
    suspend fun leaveSportzPlayer() {
        repeat(2) {
            if (foreground() != SPORTZX || !isPlayer(nodes())) return
            HeyLog.i("leaving the SportzX player")
            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            delay(900)
        }
    }

    /**
     * Stops whatever media app is in front (and any left running in the background), except
     * [keep]: pause, Home, then end its process (allowed once it's in the background). Switching
     * apps used to leave the movie playing behind the new app, or even on top of it.
     */
    suspend fun closeCurrent(keep: String? = null) {
        val fg = foreground()
        if (fg == SPORTZX && keep != SPORTZX) leaveSportzPlayer()
        if (fg != null && fg in MEDIA_APPS && fg != keep) {
            HeyLog.i("closing $fg")
            // Leave the video player first: Android won't end an app while its player is open,
            // and some players ignore the pause key.
            repeat(3) {
                if (foreground() == fg && isAnyPlayer(nodes())) { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); delay(800) }
            }
            mediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PAUSE)
            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            delay(1200)
        }
        // Fully stop it (ADB force-stop, like "Force stop" in Settings); fall back to ending its
        // background process, which Android allows only once nothing of it is showing.
        val am = svc.getSystemService(android.app.ActivityManager::class.java)
        if (fg != null && fg in MEDIA_APPS && fg != keep && dev.shirazi.heytv.util.SelfAdb.forceStop(svc, fg)) HeyLog.i("force-stopped $fg")
        (MEDIA_APPS - setOfNotNull(keep)).forEach { pkg -> runCatching { am.killBackgroundProcesses(pkg) } }
    }

    private fun mediaKey(code: Int) {
        val audio = svc.getSystemService(android.media.AudioManager::class.java)
        audio.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code))
    }

    private fun liveNav(): AccessibilityNodeInfo? = nodes().firstOrNull { it.idIs2("navBarIcon-sensorsIcon") }?.let { it.clickableAncestor() ?: it }

    /** React Native ids have no package prefix ("navBarIcon-sensorsIcon"). */
    private fun AccessibilityNodeInfo.idIs2(id: String) = viewIdResourceName?.let { it == id || it.endsWith(":id/$id") || it.endsWith("/$id") } == true

    private fun soundPlaying() = svc.getSystemService(android.media.AudioManager::class.java).isMusicActive

    // ------------------------------------------------------------------ Al Jazeera

    suspend fun alJazeeraLive(): String {
        if (!installed(ALJAZEERA)) throw DriverException("Al Jazeera isn't installed on this TV")
        closeCurrent(keep = ALJAZEERA)
        repeat(2) { attempt ->
            launch(ALJAZEERA, force = attempt > 0)
            val end = System.currentTimeMillis() + 15_000
            // Wait for the home screen (only ever press things while Al Jazeera itself is in front).
            while (System.currentTimeMillis() < end && !(foreground() == ALJAZEERA && nodes().any { it.idIs2("navBarIcon-sensorsIcon") || it.desc.equals("Watch Now", true) })) delay(500)
            // The sidebar's Live ((·)) item is what reliably starts the channel (an ad, then live).
            // It's a React Native TV app: depending on the box a click, a focus change or a tap is
            // what it reacts to, so try those in turn, checking for sound after each.
            val tries: List<suspend () -> Unit> = listOf(
                // A real remote OK press on the focused Live item (needs HeyTV's own ADB on Android 11).
                // Real remote keys (HeyTV's own ADB): the app keeps its own highlight, which starts
                // on Watch Now, so Left -> sidebar, Down -> Live ((·)), OK.
                { if (dev.shirazi.heytv.util.SelfAdb.shell(svc, "input keyevent 21; sleep 0.6; input keyevent 20; sleep 0.6; input keyevent 23") != null)
                    HeyLog.i("keys Left, Down, OK -> 'Al Jazeera Live'") },
                { liveNav()?.let { click(it, "Al Jazeera Live") } },
                { liveNav()?.let { it.performAction(AccessibilityNodeInfo.ACTION_FOCUS); HeyLog.i("focus 'Al Jazeera Live'") } },
                { liveNav()?.let { val r = it.rect; tap(r.exactCenterX(), r.exactCenterY()); HeyLog.i("tap 'Al Jazeera Live'") } },
                { nodes().firstOrNull { it.desc.equals("Watch Now", true) || it.txt.equals("Watch Now", true) }?.let { click(it, "Al Jazeera Watch Now") } },
            )
            for (t in tries) {
                if (foreground() != ALJAZEERA) break
                t()
                val until = System.currentTimeMillis() + 6000
                while (System.currentTimeMillis() < until) { if (soundPlaying()) return "Al Jazeera live"; delay(400) }
            }

            HeyLog.w("Al Jazeera isn't playing yet (attempt ${attempt + 1}; in front: ${foreground()})")
            if (foreground() != ALJAZEERA) closeCurrent(keep = ALJAZEERA)
        }
        throw DriverException("Al Jazeera didn't start playing")
    }

    // ------------------------------------------------------------------ YouTube (Android TV app)

    /**
     * YouTube's TV app (com.google.android.youtube.tv) takes youtube.com/results links. Its screen
     * isn't visible to accessibility (it draws everything itself), but the first result always sits
     * in the same spot and is focused, so "play" taps it and then checks that sound started.
     * [playlists] filters to playlists/mixes (music: keeps playing song after song).
     */
    suspend fun youtube(query: String, play: Boolean, playlists: Boolean = false): String {
        if (!installed(YOUTUBE_TV)) throw DriverException("YouTube isn't installed on this TV")
        closeCurrent(keep = YOUTUBE_TV)
        val url = "https://www.youtube.com/results?search_query=" + java.net.URLEncoder.encode(query, "UTF-8") +
            if (playlists) "&sp=EgIQAw%3D%3D" else ""
        dev.shirazi.heytv.util.Displays.start(svc, Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).setPackage(YOUTUBE_TV))
        HeyLog.i("youtube: searching \"$query\"${if (playlists) " (playlists)" else ""}")
        if (!play) return "YouTube results for $query"
        val audio = svc.getSystemService(android.media.AudioManager::class.java)
        val (w, h) = screenSize()
        repeat(3) { attempt ->
            // Results take a few seconds (longer from cold).
            delay(if (attempt == 0) 5500 else 3000)
            if (foreground() != YOUTUBE_TV) return@repeat
            tap(w * 0.22f, h * 0.39f)
            HeyLog.i("youtube: tapped the first result")
            val end = System.currentTimeMillis() + 8000
            while (System.currentTimeMillis() < end) { if (audio.isMusicActive) return "playing YouTube: $query"; delay(400) }
        }
        throw DriverException("YouTube didn't start playing")
    }

    private fun screenSize(): Pair<Float, Float> {
        val m = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        svc.getSystemService(android.view.WindowManager::class.java).defaultDisplay.getRealMetrics(m)
        return m.widthPixels.toFloat() to m.heightPixels.toFloat()
    }

    // ------------------------------------------------------------------ SportzX

    /** Finds [game] in SportzX's Live Events and starts the best stream. */
    suspend fun playGame(game: Game): String {
        if (!installed(SPORTZX)) throw DriverException("SportzX isn't installed on this TV")
        lastGame = game
        triedStreams.clear()
        closeCurrent(keep = SPORTZX)
        openEvents()
        val card = findCard(game) ?: throw DriverException("SportzX doesn't list ${game.team.displayName} vs ${game.opponent}")
        lastCardText = card.second
        return openCardAndPlay(card.first, card.second)
    }

    /** "It keeps buffering" while on SportzX: mark this stream down and try the next one. */
    suspend fun nextStream(): String {
        val g = lastGame ?: throw DriverException("I don't know which game is on")
        currentStream?.let { prefs.recordProvider("sx:$it", -1f) }
        // Player -> back to the events list (the stream list is a dialog over it).
        repeat(3) { if (nodes().none { it.idIs("streamsRecycler") || it.idIs("recycler_view_events") }) { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); delay(900) } }
        nodes().firstOrNull { it.idIs("streamsRecycler") }?.let { return pickStream() }
        openEvents()
        val card = findCard(g) ?: throw DriverException("the game isn't listed any more")
        return openCardAndPlay(card.first, card.second)
    }

    private suspend fun openEvents() {
        launch(SPORTZX)
        // Splash (~6 s cold) -> main: wait for the top bar. A launch can be dropped (seen right
        // after HeyTV restarted, with another app in front): if SportzX isn't in front, ask again.
        if (waitFor(12_000) { it.any { n -> n.idIs("events_btn") } } == null) {
            if (foreground() != SPORTZX) { HeyLog.w("SportzX didn't come up; launching again"); launch(SPORTZX, force = true) }
            waitFor(15_000) { it.any { n -> n.idIs("events_btn") } } ?: throw DriverException("SportzX didn't open")
        }
        nodes().firstOrNull { it.idIs("events_btn") }?.let { click(it, "SportzX Live Events") }
        waitFor(8_000) { it.any { n -> n.idIs("cardRoot") || n.idIs("chip_group") } }
    }

    /** Looks under Live now, then Today's, then All; scrolls each list. Returns (card, its text). */
    private suspend fun findCard(game: Game): Pair<AccessibilityNodeInfo, String>? {
        val mine = keyWords(game.team.displayName, game.team.location, game.team.nickname, game.team.abbrev)
        val theirs = keyWords(game.opponent, game.opponentShort)
        for (chip in listOf("Live now", "Today", "All")) {
            nodes().firstOrNull { it.cls == "RadioButton" && it.txt.startsWith(chip, true) }?.let { click(it, "chip ${it.txt}"); delay(1200) }
            repeat(6) {
                val cards = nodes().filter { it.idIs("cardRoot") }.map { c ->
                    c to c.flatten().filter { n -> n.idIs("txt_top") || n.idIs("teamA") || n.idIs("teamB") }.joinToString(" ") { n -> n.txt }
                }
                cards.map { (c, text) -> Triple(c, text, score(text, mine, theirs)) }
                    .filter { it.third >= 2 }.maxByOrNull { it.third }
                    ?.let { HeyLog.i("sportzx: matched \"${it.second}\" under $chip"); return it.first to it.second }
                val grid = nodes().firstOrNull { it.idIs("recycler_view_events") } ?: return@repeat
                if (!grid.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return@repeat
                delay(700)
            }
        }
        return null
    }

    private suspend fun openCardAndPlay(card: AccessibilityNodeInfo, text: String): String {
        click(card, "game $text")
        // Several streams -> a chooser dialog; a single stream may go straight to the player.
        waitFor(8_000) { all -> all.any { it.idIs("streamsRecycler") } || isPlayer(all) }
        return if (nodes().any { it.idIs("streamsRecycler") }) pickStream() else "playing $text"
    }

    private suspend fun pickStream(): String {
        val rows = nodes().filter { it.isClickable && it.flatten().any { n -> n.idIs("streamTitle") } }
            .map { r -> r to r.flatten().first { n -> n.idIs("streamTitle") }.txt.trim() }
        if (rows.isEmpty()) throw DriverException("SportzX shows no streams for this game")
        // Listed order is SportzX's own preference; learned scores (fast starts, complaints) reorder it.
        val ranked = rows.withIndex().sortedByDescending { (i, r) -> prefs.providerScore("sx:${r.second}") - i * 0.1f + if (r.second.contains("LOW", true)) -0.5f else 0f }
            .map { it.value }.filter { it.second !in triedStreams }
        val (row, title) = ranked.firstOrNull() ?: throw DriverException("all ${rows.size} streams were tried")
        triedStreams += title
        currentStream = title
        val t0 = System.currentTimeMillis()
        click(row, "stream $title")
        val up = waitFor(20_000) { isPlayer(it) } != null
        val ms = System.currentTimeMillis() - t0
        if (up) {
            if (ms < 8000) prefs.recordProvider("sx:$title", 0.25f)
            HeyLog.i("sportzx: $title up after $ms ms")
            return "playing ${lastCardText ?: "the game"} ($title)"
        }
        prefs.recordProvider("sx:$title", -0.5f)
        throw DriverException("stream $title didn't start")
    }

    /** Any app's video player on screen (ExoPlayer and friends). */
    private fun isAnyPlayer(all: List<AccessibilityNodeInfo>) =
        all.any { n -> n.viewIdResourceName?.let { it.contains("exo_") || it.contains("player", true) || it.contains("video", true) } == true }

    private fun isPlayer(all: List<AccessibilityNodeInfo>) =
        all.any { n -> n.viewIdResourceName?.let { it.contains("exo_") || it.contains("player", true) || it.contains("video", true) } == true } &&
            all.none { it.idIs("streamsRecycler") || it.idIs("recycler_view_events") }

    private fun score(text: String, mine: Set<String>, theirs: Set<String>): Int {
        val words = keyWords(text)
        return (if (mine.any { it in words }) 2 else 0) + (if (theirs.any { it in words }) 1 else 0)
    }

    /** Distinctive lower-case words ("oregon", "ducks", "ore"), minus filler. */
    private fun keyWords(vararg s: String): Set<String> = s.flatMap { it.lowercase(Locale.US).split(Regex("[^a-z0-9]+")) }
        .filter { it.length >= 3 && it !in FILLER }.toSet()

    // ------------------------------------------------------------------ player controls

    /** Pause/play in Al Jazeera or SportzX's player: show the controls, press the button. */
    suspend fun pressPlayPause(wantPause: Boolean): Boolean {
        // The media pause/play key reaches whichever app owns the playing media session (YouTube
        // included, whose buttons accessibility can't see).
        val audio = svc.getSystemService(android.media.AudioManager::class.java)
        val code = if (wantPause) android.view.KeyEvent.KEYCODE_MEDIA_PAUSE else android.view.KeyEvent.KEYCODE_MEDIA_PLAY
        audio.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code))
        delay(900)
        if (audio.isMusicActive != wantPause) { HeyLog.i("media key ${if (wantPause) "pause" else "play"}"); return true }
        val want = if (wantPause) "Pause" else "Play"
        fun find() = nodes().firstOrNull { it.desc.equals(want, true) || it.idIs("exo_${want.lowercase()}") }
        find()?.let { return click(it, "player $want") }
        val r = activeRoot()?.rect ?: return false
        tap(r.exactCenterX(), r.exactCenterY()); delay(700)
        find()?.let { return click(it, "player $want") }
        return false
    }

    // ------------------------------------------------------------------ helpers

    private fun installed(pkg: String) = runCatching { svc.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)

    private suspend fun launch(pkg: String, force: Boolean = false) {
        if (!force && foreground() == pkg) return
        val pm = svc.packageManager
        val i = pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg) ?: throw DriverException("can't open $pkg")
        dev.shirazi.heytv.util.Displays.start(svc, i)
        HeyLog.i("launched $pkg")
        delay(1500)
    }

    private fun nodes(): List<AccessibilityNodeInfo> = activeRoot()?.flatten().orEmpty()

    private suspend fun waitFor(ms: Long, ok: (List<AccessibilityNodeInfo>) -> Boolean): List<AccessibilityNodeInfo>? {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            val all = nodes()
            if (ok(all)) return all
            delay(400)
        }
        return null
    }

    private fun AccessibilityNodeInfo.idIs(id: String) = viewIdResourceName?.endsWith(":id/$id") == true

    private suspend fun click(n: AccessibilityNodeInfo, why: String): Boolean {
        val target = n.clickableAncestor() ?: n
        if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { HeyLog.i("click '$why'"); return true }
        val r = target.rect
        HeyLog.i("click '$why' via tap")
        return tap(r.exactCenterX(), r.exactCenterY())
    }

    private suspend fun tap(x: Float, y: Float): Boolean = suspendCancellableCoroutine { cont ->
        val g = GestureDescription.Builder().apply { if (android.os.Build.VERSION.SDK_INT >= 30) setDisplayId(dev.shirazi.heytv.util.Displays.target(svc)) }.addStroke(GestureDescription.StrokeDescription(Path().apply { moveTo(x, y) }, 0, 60)).build()
        val ok = svc.dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { if (cont.isActive) cont.resume(true) }
            override fun onCancelled(d: GestureDescription?) { if (cont.isActive) cont.resume(false) }
        }, null)
        if (!ok && cont.isActive) cont.resume(false)
    }

    companion object {
        const val ALJAZEERA = "net.aljazeera.english"
        const val SPORTZX = "com.sportzx.live"
        const val YOUTUBE_TV = "com.google.android.youtube.tv"
        const val CINEMAHQ = "com.app.mlounge"
        /** Apps that play video/audio; at most one should be running. */
        val MEDIA_APPS = setOf(CINEMAHQ, SPORTZX, ALJAZEERA, YOUTUBE_TV, "com.google.android.youtube.tvmusic")
        private val FILLER = setOf("the", "vs", "and", "fc", "state", "university", "college", "nba", "nfl", "nhl", "mlb", "ncaa", "ncaaf", "ncaab", "live")
    }
}
