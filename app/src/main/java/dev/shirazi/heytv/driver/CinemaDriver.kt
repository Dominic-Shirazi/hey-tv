// CinemaHQ driver. Reads CinemaHQ's Jetpack Compose UI through accessibility (text, content-desc,
// bounds; the app has no resource-ids) and performs the Home -> Search -> Result -> Watch ->
// Sources -> Play flow. Everything is selector-by-label, mapped on CinemaHQ 9.1 in its TV layout
// (Shield and phone-in-TV-mode share it). All public operations are suspend functions and must be
// called one at a time (CommandRouter serialises them with a Mutex).

package dev.shirazi.heytv.driver

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import dev.shirazi.heytv.util.HeyLog
import dev.shirazi.heytv.util.Prefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

const val CINEMA_PKG = "com.app.mlounge"
private const val CINEMA_ACTIVITY = "com.app.mlounge.MainActivity"

enum class Kind { MOVIE, TV }

enum class Screen { NOT_RUNNING, PERMISSION, PROFILE, UPDATE, EARN, CLOUD, INTERFACE, SEARCH, DETAIL, SHOW, EPISODE_MENU, SOURCES, BROWSE, PLAYER_OR_OTHER }

data class ResultCard(val title: String, val type: String, val rating: Float?, val index: Int)

data class DetailInfo(val title: String, val year: Int?, val meta: String, val isShow: Boolean = false)

data class SourceRow(
    val key: String,       // "page:index" position key in the sources list
    val label: String,     // e.g. "HdHub - 4K"
    val provider: String,  // e.g. "HdHub"
    val quality: String,   // e.g. "4K", "1080p", "?"
    val format: String,    // e.g. "HLS", "MKV", "?"
    val tags: List<String>,
)

open class DriverException(msg: String) : Exception(msg)

/** A show was found but the request didn't say which season/episode. */
class NeedEpisodeException(val show: String, val seasons: List<Int>) : DriverException("$show: which season and episode?")

class NoSuchEpisodeException(msg: String) : DriverException(msg)

class CinemaDriver(private val svc: AccessibilityService, private val prefs: Prefs) {

    // ---------- session state used by next_source ----------
    var currentTitle: String? = null
        private set
    var currentSource: SourceRow? = null
        private set
    private val triedKeys = linkedSetOf<String>()
    var currentShow: String? = null
        private set
    var currentSeason: Int? = null
        private set
    var currentEpisode: Int? = null
        private set

    // ======================================================================
    // Low-level access
    // ======================================================================

    /** Width of CinemaHQ's window (the service's displayMetrics can be stale after rotation). */
    private fun screenWidth(): Int =
        appRoot()?.rect?.width()?.takeIf { it > 0 } ?: svc.resources.displayMetrics.widthPixels

    /** Root of CinemaHQ's window if it has one, else the active window. */
    private fun appRoot(): AccessibilityNodeInfo? {
        // CinemaHQ can own several windows at once (e.g. the text-cursor handle popup while
        // typing), so take its largest application window, not the first one listed.
        val best = dev.shirazi.heytv.util.Displays.windows(svc)
            .filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
            .mapNotNull { w -> runCatching { w.root }.getOrNull()?.takeIf { it.packageName?.toString() == CINEMA_PKG } }
            .maxByOrNull { it.rect.width().toLong() * it.rect.height() }
        return best ?: svc.rootInActiveWindow
    }

    private fun activeRoot(): AccessibilityNodeInfo? {
        val d = dev.shirazi.heytv.util.Displays.dex(svc) ?: return svc.rootInActiveWindow
        // DeX: the focused window on the desktop display (the phone screen has its own).
        return dev.shirazi.heytv.util.Displays.windows(svc).filter { it.displayId == d }
            .firstOrNull { it.isActive || it.isFocused }?.root ?: svc.rootInActiveWindow
    }

    private fun nodes(): List<AccessibilityNodeInfo> = appRoot()?.flatten().orEmpty()

    private fun findText(text: String, exact: Boolean = true, nodes: List<AccessibilityNodeInfo> = nodes()) =
        nodes.firstOrNull { if (exact) it.txt.trim().equals(text, true) else it.txt.contains(text, true) }

    private fun findDesc(desc: String, nodes: List<AccessibilityNodeInfo> = nodes()) =
        nodes.firstOrNull { it.desc.trim().equals(desc, true) }

    /** Right edge of CinemaHQ's left sidebar, in screen coordinates (its window may not start at 0 on DeX). */
    private fun sidebarRight(): Int = (appRoot()?.rect?.left ?: 0) + (screenWidth() * 0.13f).toInt()

    fun screenSummary(): String {
        val root = activeRoot() ?: return "(no active window)"
        return "package=${root.packageName} screen=${detectScreen()}\n" + root.summary()
    }

    private suspend fun click(n: AccessibilityNodeInfo, why: String): Boolean {
        val target = n.clickableAncestor() ?: n
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (ok) {
            HeyLog.i("click '$why'")
            return true
        }
        val r = target.rect
        HeyLog.i("click '$why' via tap at ${r.centerX()},${r.centerY()}")
        return tap(r.centerX().toFloat(), r.centerY().toFloat())
    }

    suspend fun tap(x: Float, y: Float): Boolean = suspendCancellableCoroutine { cont ->
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder().apply { if (android.os.Build.VERSION.SDK_INT >= 30) setDisplayId(dev.shirazi.heytv.util.Displays.target(svc)) }
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        val accepted = svc.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) { if (cont.isActive) cont.resume(true) }
            override fun onCancelled(g: GestureDescription?) { if (cont.isActive) cont.resume(false) }
        }, null)
        if (!accepted && cont.isActive) cont.resume(false)
    }

    fun back() = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)

    private suspend fun <T> waitFor(timeoutMs: Long, pollMs: Long = 250, block: () -> T?): T? {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        var logged = false
        while (true) {
            runCatching { block() }
                .onFailure { if (!logged) { HeyLog.w("waitFor block threw", it); logged = true } }
                .getOrNull()?.let { return it }
            if (SystemClock.elapsedRealtime() >= end) return null
            delay(pollMs)
        }
    }

    // ======================================================================
    // Screen detection + interstitials
    // ======================================================================

    fun detectScreen(): Screen {
        val active = activeRoot()
        val pkg = active?.packageName?.toString()
        if (pkg != null && pkg.contains("permissioncontroller")) return Screen.PERMISSION
        val root = appRoot() ?: return Screen.NOT_RUNNING
        if (root.packageName?.toString() != CINEMA_PKG) return Screen.NOT_RUNNING
        val all = root.flatten()
        val texts = all.map { it.txt.trim() }.toSet()
        // The episode "Watch / Download" popup is its own (smaller) window.
        if (pkg == CINEMA_PKG && active.flatten().any { it.txt.trim() == EPISODE_MENU_TEXT }) return Screen.EPISODE_MENU
        return when {
            "Who is watching?" in texts -> Screen.PROFILE
            "Update Available" in texts -> Screen.UPDATE
            "Help Keep CinemaHQ Free" in texts -> Screen.EARN
            "Cloud Backup Available" in texts -> Screen.CLOUD
            "Choose Your Interface" in texts -> Screen.INTERFACE
            "Sources" in texts && all.any { it.txt.endsWith(" found") || it.txt.startsWith("Searching providers") || it.desc == "Play" } -> Screen.SOURCES
            "Watch" in texts && "Synopsis" in texts -> Screen.DETAIL
            // A show page has no Watch button: a Seasons chip row, then episodes with Play buttons.
            // When focus has scrolled it down, only the episode rows are left in the tree.
            "Seasons" in texts || (all.any { it.desc == "Mark as watched" } && all.any { EP_RE.containsMatchIn(it.txt) }) -> Screen.SHOW
            all.any { it.cls == "EditText" } -> Screen.SEARCH
            hasSidebar(all) -> Screen.BROWSE
            else -> Screen.PLAYER_OR_OTHER
        }
    }

    private fun hasSidebar(all: List<AccessibilityNodeInfo>): Boolean {
        val right = sidebarRight()
        return all.any { it.desc in SIDEBAR_LABELS && it.rect.centerX() < right }
    }

    /** When CinemaHQ was last (re)launched. A cold start shows a splash that matches no known screen. */
    private var launchedAt = 0L
    private var profileWait = 0L
    /**
     * True while CinemaHQ may still be starting: 6 s after a launch, then 3 s more and a final 3 s
     * only if CinemaHQ is actually in front (just slow). During this the driver only waits; it
     * still checks every ~0.8 s and carries on the moment a known screen shows up.
     */
    private fun starting(): Boolean {
        val since = SystemClock.elapsedRealtime() - launchedAt
        if (since < STARTUP_FIRST_MS) return true
        if (since >= STARTUP_FIRST_MS + 2 * STARTUP_EXTRA_MS) return false
        val inFront = activeRoot()?.packageName?.toString() == CINEMA_PKG
        val stage = 1 + ((since - STARTUP_FIRST_MS) / STARTUP_EXTRA_MS).toInt()
        if (inFront && stage != loggedStage) { loggedStage = stage; HeyLog.i("CinemaHQ still starting: waiting 3 s more ($stage of 2)") }
        return inFront
    }
    private var loggedStage = 0

    private fun launchApp() {
        launchedAt = SystemClock.elapsedRealtime(); loggedStage = 0
        val i = Intent(Intent.ACTION_MAIN)
            .setComponent(ComponentName(CINEMA_PKG, CINEMA_ACTIVITY))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        dev.shirazi.heytv.util.Displays.start(svc, i)
        HeyLog.i("launched CinemaHQ")
    }

    /**
     * Clears launch interstitials (permission prompt, cloud-backup, profile picker, update nag,
     * EarnFM notice, interface chooser) until CinemaHQ shows a normal screen. Never accepts the
     * update. Returns the resulting screen.
     */
    suspend fun ensureReady(timeoutMs: Long = 25_000): Screen {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        var launched = false
        while (SystemClock.elapsedRealtime() < end) {
            val s = detectScreen()
            when (s) {
                Screen.NOT_RUNNING -> {
                    // Launch once; while it starts (or a launch from another step is still
                    // starting) just wait. Relaunching here is what caused the restart loop.
                    if (!launched && !starting()) launchApp()
                    launched = true
                    delay(1200)
                }
                // The splash right after a launch matches no known screen: give it time.
                Screen.PLAYER_OR_OTHER -> if (starting() && !isPlayer(nodes())) delay(800) else return s
                Screen.PERMISSION -> {
                    val deny = activeRoot()?.flatten()?.firstOrNull {
                        it.viewIdResourceName?.endsWith("permission_deny_button") == true ||
                            it.txt.contains("allow", true) && it.txt.contains("don", true)
                    }
                    if (deny != null) click(deny, "deny notification permission") else back()
                    delay(800)
                }
                Screen.PROFILE -> {
                    // The picker's title shows before its profile buttons load: wait for them.
                    val p = findText(prefs.profileName) ?: findText("Main Profile")
                    if (p != null) { click(p, "profile ${p.txt}"); profileWait = 0L; delay(1500) }
                    else {
                        if (profileWait == 0L) profileWait = SystemClock.elapsedRealtime()
                        if (SystemClock.elapsedRealtime() - profileWait > 8000) {
                            // Named profile never appeared: take the first one rather than fail.
                            val first = appRoot()?.flatten()?.firstOrNull { it.isClickable && it.txt.isBlank() && it.labels().any { l -> l.isNotBlank() && l != "Who is watching?" } }
                                ?: throw DriverException("profile '${prefs.profileName}' not found")
                            click(first, "first profile"); profileWait = 0L
                        }
                        delay(700)
                    }
                }
                Screen.UPDATE -> { findText("Later")?.let { click(it, "update: Later") } ?: back(); delay(900) }
                Screen.EARN -> { findText("Okay")?.let { click(it, "EarnFM notice: Okay") }; delay(900) }
                Screen.CLOUD -> { findText("Keep Local Only")?.let { click(it, "cloud backup: Keep Local Only") }; delay(900) }
                Screen.INTERFACE -> { findDesc("TV")?.let { click(it, "interface: TV") }; delay(1500) }
                else -> return s
            }
        }
        return detectScreen()
    }

    /** Back out of detail/sources/player screens until the sidebar is visible. */
    suspend fun toBrowse(): Screen {
        var s = ensureReady()
        var presses = 0
        while (s !in setOf(Screen.BROWSE, Screen.SEARCH) && presses < 5) {
            // Never press Back while CinemaHQ is still starting: that closes it.
            if (s == Screen.NOT_RUNNING || (starting() && s == Screen.PLAYER_OR_OTHER)) { delay(1000); s = ensureReady(); continue }
            back(); presses++
            delay(900)
            s = ensureReady()
        }
        return s
    }

    private suspend fun clickSidebar(label: String): Boolean {
        val right = sidebarRight()
        repeat(6) { attempt ->
            val all = nodes()
            all.firstOrNull { it.desc == label && it.rect.centerX() < right && it.rect.height() > 0 }?.let {
                return click(it, "sidebar $label")
            }
            // The TV-layout sidebar is focus-driven: it pins the focused/selected item and ignores
            // touch scrolling and accessibility scroll actions (verified on the emulator). A D-pad
            // press moves focus and reveals the hidden items. Android 13+ lets an accessibility
            // service send D-pad presses; older phones fall back to relaunching CinemaHQ, whose
            // start screen has the sidebar at the top.
            val up = SIDEBAR_ORDER.indexOf(label) <= SIDEBAR_ORDER.size / 2
            if (attempt < 4 && android.os.Build.VERSION.SDK_INT >= 33) {
                val a = if (up) AccessibilityService.GLOBAL_ACTION_DPAD_UP else AccessibilityService.GLOBAL_ACTION_DPAD_DOWN
                HeyLog.i("sidebar '$label' hidden -> D-pad ${if (up) "up" else "down"}")
                svc.performGlobalAction(a)
                delay(500)
            } else if (attempt == 4 && !starting()) {
                HeyLog.i("sidebar '$label' hidden -> relaunching CinemaHQ")
                relaunchApp()
                ensureReady()
            }
        }
        return false
    }

    private suspend fun relaunchApp() {
        launchedAt = SystemClock.elapsedRealtime()
        val i = Intent(Intent.ACTION_MAIN)
            .setComponent(ComponentName(CINEMA_PKG, CINEMA_ACTIVITY))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        dev.shirazi.heytv.util.Displays.start(svc, i)
        delay(2500)
    }

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long = 250): Boolean =
        suspendCancellableCoroutine { cont ->
            val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
            val gesture = GestureDescription.Builder().apply { if (android.os.Build.VERSION.SDK_INT >= 30) setDisplayId(dev.shirazi.heytv.util.Displays.target(svc)) }.apply { if (android.os.Build.VERSION.SDK_INT >= 30) setDisplayId(dev.shirazi.heytv.util.Displays.target(svc)) }
                .addStroke(GestureDescription.StrokeDescription(path, 0, ms))
                .build()
            val accepted = svc.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) { if (cont.isActive) cont.resume(true) }
                override fun onCancelled(g: GestureDescription?) { if (cont.isActive) cont.resume(false) }
            }, null)
            if (!accepted && cont.isActive) cont.resume(false)
        }

    // ======================================================================
    // Search
    // ======================================================================

    suspend fun openSearch() {
        val s = toBrowse()
        if (s == Screen.SEARCH) return
        if (!clickSidebar("Search")) throw DriverException("couldn't find the Search item in the sidebar")
        waitFor(5000) { if (detectScreen() == Screen.SEARCH) true else null }
            ?: throw DriverException("search screen didn't open")
    }

    suspend fun search(query: String, kind: Kind?): List<ResultCard> {
        openSearch()
        // The Movies / TV Shows / Anime ... chips are a single-select tab row that stays on the
        // last choice (Movies by default), and each tab caches its last query's results: switching
        // tabs after typing shows stale cards. So pick the tab first, then type.
        // Clear first too: retyping the same text doesn't re-run the search.
        if (searchField()?.txt?.isNotBlank() == true) {
            findDesc("Clear")?.let { click(it, "clear search"); delay(400) }
        }
        if (kind != null) {
            selectChip(if (kind == Kind.TV) "TV Shows" else "Movies")
            delay(500)
        }
        typeIntoSearch(query)
        dismissIme()
        delay(900)
        val cards = stableResults(query, kind)
        HeyLog.i("results: " + cards.take(8).joinToString { "${it.title}(${it.type}${it.rating?.let { r -> " $r" } ?: ""})" })
        return cards
    }


    /**
     * Results load async; wait until the card list is non-empty, stable, and fresh: either it
     * has a card matching [query]. After 4 s take whatever is stable.
     */
    private suspend fun stableResults(query: String, kind: Kind?): List<ResultCard> {
        val start = SystemClock.elapsedRealtime()
        var last = ""
        var stable = 0
        return waitFor(10_000, 300) {
            val c = resultCards()
            val sig = c.joinToString("|") { it.title + it.type }
            if (c.isNotEmpty() && sig == last) stable++ else stable = 0
            last = sig
            // A changed list isn't proof (the tab switch can show the old query's films), so wait
            // for a title match; a query with no matches is accepted after 4 s.
            // The tab switch also lags: the cards must be of the selected tab's type.
            val rightTab = when (kind) {
                Kind.MOVIE -> c.all { it.type.startsWith("MOVIE") }
                Kind.TV -> c.all { it.type.startsWith("TV") || it.type.contains("SHOW") || it.type.contains("SERIES") }
                null -> true
            }
            val fresh = rightTab && c.any { titleScore(it.title, query) > 0f } || SystemClock.elapsedRealtime() - start > 5000
            if (stable >= 2 && fresh) c else null
        } ?: resultCards()
    }

    private fun searchField() = nodes().firstOrNull { it.cls == "EditText" }

    /** The tree is briefly unavailable while the keyboard animates, so poll instead of checking once. */
    private suspend fun fieldHas(query: String): Boolean = waitFor(1500, 150) {
        if (searchField()?.txt?.trim().equals(query.trim(), ignoreCase = true)) true else null
    } ?: false

    private fun imeVisible(): Boolean = runCatching {
        svc.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
    }.getOrDefault(false)

    /** With the keyboard up the first click on a result card is swallowed; Back only closes the IME. */
    private suspend fun dismissIme() {
        if (imeVisible()) {
            back()
            HeyLog.i("closed keyboard")
            waitFor(1500, 150) { if (!imeVisible()) true else null }
            delay(200)
        }
    }

    /**
     * CinemaHQ's Compose search field reports success for ACTION_SET_TEXT but ignores it, so:
     * 1) ACTION_SET_TEXT (works on many fields), 2) Android 13+ accessibility input method
     * (commitText through the service's own InputConnection), 3) clipboard + ACTION_PASTE.
     */
    private suspend fun typeIntoSearch(query: String) {
        searchField() ?: throw DriverException("no search field")
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query) }
        // The Compose field only accepts text once it's in editing mode (input focus). A tap gets
        // it there on a TV box; on DeX the first tap is sometimes lost, so retry a few rounds:
        // tap -> wait for the input connection -> focus by action -> set the text -> check.
        repeat(3) { round ->
            val r = searchField()?.rect ?: return@repeat
            tap(r.centerX().toFloat(), r.centerY().toFloat())
            HeyLog.i("tapped search field${if (round > 0) " (again)" else ""}")
            waitFor(2000, 150) { if (android.os.Build.VERSION.SDK_INT >= 33 && svc.inputMethod?.currentInputConnection != null) true else null }
            if (android.os.Build.VERSION.SDK_INT >= 33 && svc.inputMethod?.currentInputConnection == null) {
                searchField()?.let { f -> f.performAction(AccessibilityNodeInfo.ACTION_FOCUS); f.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                waitFor(1500, 150) { if (svc.inputMethod?.currentInputConnection != null) true else null }
            }
            // Hey TV's own keyboard, when it's the selected one (phone players): the most reliable.
            if (waitFor(1500, 150) { if (dev.shirazi.heytv.input.HeyTvIme.editing == CINEMA_PKG) true else null } != null &&
                dev.shirazi.heytv.input.HeyTvIme.type(query)) {
                delay(300)
                if (fieldHas(query)) { HeyLog.i("typed '$query' (Hey TV keyboard)"); return }
            }
            searchField()?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            delay(300)
            if (fieldHas(query)) { HeyLog.i("typed '$query' (set_text)"); return }
            if (android.os.Build.VERSION.SDK_INT >= 33) svc.inputMethod?.currentInputConnection?.let { ic ->
                ic.performContextMenuAction(android.R.id.selectAll); ic.commitText(query, 1, null)
                delay(300)
                if (fieldHas(query)) { HeyLog.i("typed '$query' (a11y input method)"); return }
            }
            delay(600)
        }

        if (android.os.Build.VERSION.SDK_INT >= 33) {
            val ic = svc.inputMethod?.currentInputConnection
            if (ic != null) {
                ic.performContextMenuAction(android.R.id.selectAll)
                ic.commitText(query, 1, null)
                delay(300)
                if (fieldHas(query)) { HeyLog.i("typed '$query' (a11y input method)"); return }
            } else HeyLog.i("a11y input method has no connection")
        }

        val cm = svc.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("heytv", query))
        searchField()?.let { f ->
            f.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, f.txt.length)
            })
            f.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }
        delay(300)
        if (fieldHas(query)) { HeyLog.i("typed '$query' (paste)"); return }
        throw DriverException("couldn't type into the search field (field shows '${searchField()?.txt}')")
    }

    private fun hideKeyboard() {
        runCatching {
            svc.softKeyboardController.showMode = AccessibilityService.SHOW_MODE_HIDDEN
            svc.softKeyboardController.showMode = AccessibilityService.SHOW_MODE_AUTO
        }
    }

    private suspend fun selectChip(label: String) {
        val all = nodes()
        val edit = all.firstOrNull { it.cls == "EditText" } ?: return
        val chip = all.firstOrNull {
            it.txt == label && it.rect.top > edit.rect.bottom && it.rect.centerX() > sidebarRight()
        } ?: return
        click(chip, "chip $label")
    }

    /** Clickable cards below the search field that carry a type label (MOVIE / TV ...). */
    fun resultCards(): List<ResultCard> {
        val all = nodes()
        val edit = all.firstOrNull { it.cls == "EditText" }
        // Cards start below the Movies/TV Shows chip row. (A fixed gap under the search box cut off
        // the whole first row on DeX, where everything is drawn smaller.)
        val chipBottom = all.filter { it.txt.trim() in CHIP_LABELS && it.rect.top >= (edit?.rect?.bottom ?: 0) }.maxOfOrNull { it.rect.bottom }
        val minTop = chipBottom ?: ((edit?.rect?.bottom ?: 0) + 60)
        val out = ArrayList<ResultCard>()
        all.filter { it.isClickable && it.rect.top > minTop && it.rect.centerX() > sidebarRight() }
            .forEach { card ->
                val texts = card.descendants().map { it.txt.trim() }.filter { it.isNotEmpty() }
                val type = texts.firstOrNull { TYPE_RE.matches(it) } ?: return@forEach
                val rating = texts.firstOrNull { RATING_RE.matches(it) }?.toFloatOrNull()
                val title = card.descendants().firstOrNull { it.desc.isNotBlank() }?.desc
                    ?: texts.firstOrNull { it != type && !RATING_RE.matches(it) } ?: return@forEach
                out += ResultCard(title, type.uppercase(), rating, out.size)
            }
        return out
    }

    suspend fun openResult(index: Int): DetailInfo {
        val card = resultCards().getOrNull(index) ?: throw DriverException("no result #$index on screen")
        val info = openCard(card) ?: throw DriverException("detail page didn't open")
        currentTitle = info.title
        return info
    }

    private fun cardNode(card: ResultCard): AccessibilityNodeInfo? {
        val all = nodes()
        val minTop = (all.firstOrNull { it.cls == "EditText" }?.rect?.bottom ?: 0) + 60
        return all.filter { it.isClickable && it.rect.top > minTop && it.rect.centerX() > sidebarRight() }
            .filter { n -> n.descendants().any { TYPE_RE.matches(it.txt.trim()) } }
            .getOrNull(card.index)
    }

    /** Opens a result's detail page: a11y click first, then a real tap if nothing happened. */
    private suspend fun openCard(card: ResultCard): DetailInfo? {
        dismissIme()
        val node = cardNode(card) ?: return null
        val r = node.rect
        click(node, "result #${card.index} ${card.title}")
        fun opened() = detectScreen().takeIf { it == Screen.DETAIL || it == Screen.SHOW }
        var s = waitFor(3500) { opened() }
        if (s == null && detectScreen() == Screen.SEARCH) {
            HeyLog.i("result click had no effect -> tap")
            tap(r.centerX().toFloat(), r.centerY().toFloat())
            s = waitFor(6000) { opened() }
        }
        if (s == null) return null
        // TV focus can land on the first episode and scroll the header (title, seasons) away.
        if (s == Screen.SHOW) { delay(400); scrollPageToTop() }
        return waitFor(2500) { detailInfo() }
    }

    // ======================================================================
    // Detail + matching
    // ======================================================================

    fun detailInfo(): DetailInfo? {
        val all = nodes()
        val seasons = findText("Seasons", nodes = all)
        if (findText("Watch", nodes = all) == null && seasons == null) return null
        val title = all.firstOrNull { it.cls == "ImageView" && it.desc.isNotBlank() && it.desc != "App icon" }?.desc
            ?: all.firstOrNull { it.cls == "TextView" && it.txt.isNotBlank() && it.rect.centerX() > sidebarRight() }?.txt
            ?: "?"
        val metaNode = all.firstOrNull { YEAR_META_RE.containsMatchIn(it.txt) }
        val year = metaNode?.let { YEAR_META_RE.find(it.txt)?.groupValues?.get(1)?.toIntOrNull() }
        return DetailInfo(title, year, metaNode?.txt.orEmpty(), isShow = seasons != null)
    }

    /**
     * Search for [title], open the best match and return its detail info. If [year] is given,
     * candidate results with the same title are opened in turn until the year matches.
     */
    suspend fun findAndOpen(title: String, year: Int?, kind: Kind?): DetailInfo {
        if (kind == null && year == null) {
            // "play severance": a film and a show can share the exact title. Look in both tabs and
            // take the better-rated exact match (Iron Man the film 7.7 beats the 1994 cartoon;
            // Severance the show 8.4 beats the 2006 film). Ties go to the film.
            fun best(cards: List<ResultCard>) = cards.filter { titleScore(it.title, title) >= 100f }.maxOfOrNull { it.rating ?: 0f }
            val m = best(search(title, Kind.MOVIE))
            val t = best(search(title, Kind.TV))
            val pick = when { t == null -> Kind.MOVIE; m == null -> Kind.TV; t > m -> Kind.TV; else -> Kind.MOVIE }
            HeyLog.i("'$title': best film ${m ?: "-"}, best show ${t ?: "-"} -> ${pick.name.lowercase()}")
            if (m != null || t != null) return findAndOpen(title, null, pick)
        }
        // Search is filtered by a sticky Movies / TV Shows tab, so an untyped request tries films
        // first and shows second (a film that matches the title wins over a same-named show).
        val kinds = if (kind != null) listOf(kind) else listOf(Kind.MOVIE, Kind.TV)
        var fallback: Kind? = null
        for ((ki, k) in kinds.withIndex()) {
            val cards = search(title, k)
            val ranked = rankCards(cards, title, k)
            val matching = ranked.filter { titleScore(it.title, title) > 0f }
            if (matching.isEmpty() && ki < kinds.lastIndex) { HeyLog.i("no ${k.name.lowercase()} titled '$title'"); continue }
            if (ranked.isEmpty()) continue
            if (fallback == null) fallback = k
            val tries = if (year != null) ranked.take(4) else ranked.take(1)
            for ((i, card) in tries.withIndex()) {
                if (i > 0) returnToResults(title, k)
                val info = openCard(card) ?: continue
                HeyLog.i("detail: ${info.title} ${info.meta}")
                if (year == null || info.year == year) {
                    currentTitle = info.title
                    return info
                }
            }
            if (ki < kinds.lastIndex) returnToResults(title, k)
        }
        // Nothing matched the year: go with the top-ranked result of the first list that had one.
        val k = fallback ?: throw DriverException("no results for '$title'")
        val best = rankCards(search(title, k), title, k).firstOrNull() ?: throw DriverException("no results for '$title'")
        val info = openCard(best) ?: throw DriverException("detail page didn't open")
        HeyLog.i("no result matched year $year; using ${info.title} ${info.meta}")
        currentTitle = info.title
        return info
    }

    /** From a detail page back to the same results (re-searching if CinemaHQ dropped them). */
    private suspend fun returnToResults(title: String, kind: Kind?) {
        if (detectScreen().let { it == Screen.DETAIL || it == Screen.SHOW }) {
            back()
            waitFor(3000) { if (detectScreen().let { it != Screen.DETAIL && it != Screen.SHOW }) true else null }
            delay(300)
        }
        dismissIme()
        if (detectScreen() != Screen.SEARCH || resultCards().isEmpty()) search(title, kind)
    }

    private fun titleScore(cardTitle: String, title: String): Float {
        val want = norm(title)
        val have = norm(cardTitle)
        return when {
            have == want -> 100f
            have.startsWith(want) || want.startsWith(have) -> 60f
            have.contains(want) -> 40f
            else -> 0f
        }
    }

    private fun rankCards(cards: List<ResultCard>, title: String, kind: Kind?): List<ResultCard> {
        fun score(c: ResultCard): Float {
            var s = titleScore(c.title, title)
            if (kind == Kind.MOVIE && c.type.startsWith("MOVIE")) s += 5f
            if (kind == Kind.TV && (c.type.startsWith("TV") || c.type.contains("SHOW") || c.type.contains("SERIES"))) s += 5f
            s += (c.rating ?: 0f)      // rated cards are the real releases; unrated ones are often noise
            s -= c.index * 0.5f        // keep CinemaHQ's own ordering as the tie-breaker
            return s
        }
        return cards.sortedByDescending(::score)
    }

    private fun norm(s: String) = s.lowercase()
        .replace("&", " and ")
        .replace(Regex("[^a-z0-9 ]"), " ")
        .replace(Regex("^the "), "")
        .replace(Regex("\\s+"), " ")
        .trim()

    // ======================================================================
    // TV shows: Seasons chip row -> episode rows ("E3: Title" + Play) -> Watch/Download popup
    // ======================================================================

    /** The show page's main vertical scroller (right of the sidebar, the biggest one). */
    private fun pageScroller(all: List<AccessibilityNodeInfo> = nodes()) =
        all.filter { it.isScrollable && it.rect.centerX() > sidebarRight() }
            .maxByOrNull { it.rect.width().toLong() * it.rect.height() }

    private fun pageSignature(): String =
        nodes().filter { it.rect.centerX() > sidebarRight() && it.txt.isNotBlank() }
            .take(14).joinToString("|") { "${it.rect.top}:${it.txt.take(24)}" }

    /** Scrolls the page one step; false when it didn't move (at an end). */
    private suspend fun scrollPage(forward: Boolean): Boolean {
        val list = pageScroller() ?: return false
        val before = pageSignature()
        list.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        delay(450)
        if (pageSignature() != before) return true
        val r = list.rect
        val x = r.centerX().toFloat()
        val (y1, y2) = if (forward) r.bottom - r.height() * 0.2f to r.top + r.height() * 0.2f
        else r.top + r.height() * 0.2f to r.bottom - r.height() * 0.2f
        swipe(x, y1, x, y2, 300)
        delay(500)
        return pageSignature() != before
    }

    private suspend fun scrollPageToTop() {
        repeat(12) {
            if (findText("Seasons")?.let { s -> s.rect.top > 0 } == true && findDesc("Back") != null) return
            if (!scrollPage(false)) return
        }
    }

    private fun seasonChip(n: Int) = nodes().firstOrNull { it.txt.trim().equals("Season $n", true) }

    /** Season numbers whose chips are currently in the tree. */
    fun seasonNumbers(): List<Int> =
        nodes().mapNotNull { SEASON_RE.matchEntire(it.txt.trim())?.groupValues?.get(1)?.toIntOrNull() }.distinct().sorted()

    private fun episodeRows(): List<Pair<Int, AccessibilityNodeInfo>> =
        nodes().mapNotNull { n -> EP_RE.find(n.txt.trim())?.groupValues?.get(1)?.toIntOrNull()?.let { it to n } }

    private fun episodeSignature() = episodeRows().take(3).joinToString("|") { it.second.txt }

    /** On a show page: tap the "Season [n]" chip (scrolling the chip row if it's off to the side). */
    suspend fun selectSeason(n: Int) {
        scrollPageToTop()
        var chip = seasonChip(n)
        if (chip == null) {
            // Long-running shows: the chip row scrolls sideways (accessibility scroll, then D-pad).
            // The page scroller contains the chips too: take the smallest scroller that does.
            fun chipRow() = nodes().filter { it.isScrollable && it.descendants().any { d -> SEASON_RE.matches(d.txt.trim()) } }
                .minByOrNull { it.rect.width().toLong() * it.rect.height() }
            for (i in 0 until 10) {
                val row = chipRow()
                val last = seasonNumbers().maxOrNull() ?: break
                if (last > n) break
                row?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                delay(450)
                if (seasonNumbers().maxOrNull() == last) {
                    // Accessibility scroll ignored: drag the row right-to-left instead.
                    val r = row?.rect ?: seasonChip(last)?.rect
                    if (r != null) {
                        val y = r.centerY().toFloat()
                        swipe(r.right - r.width() * 0.1f, y, r.left + r.width() * 0.2f, y, 350)
                        delay(500)
                    }
                }
                HeyLog.i("season row scrolled: now up to Season ${seasonNumbers().maxOrNull()}")
                chip = seasonChip(n)
                if (chip != null || seasonNumbers().maxOrNull() == last) break
            }
        }
        if (chip == null) {
            val have = seasonNumbers()
            throw NoSuchEpisodeException(
                "${currentShow ?: "This show"} has no season $n" + if (have.isNotEmpty()) " (seasons ${have.first()}-${have.last()})" else "")
        }
        val before = episodeSignature()
        click(chip, "Season $n")
        // Episodes reload async; the signature doesn't change if that season was already selected.
        waitFor(3000, 200) { if (episodeSignature().let { it.isNotEmpty() && it != before }) true else null }
        delay(400)
    }

    /** On a show page with [season] selected: find "E[episode]:" and start it (through the Watch popup). */
    suspend fun playEpisode(season: Int, episode: Int) {
        var row: AccessibilityNodeInfo? = null
        for (step in 0 until 30) {
            val rows = episodeRows()
            row = rows.firstOrNull { it.first == episode }?.second
            if (row != null) break
            val forward = rows.isEmpty() || rows.maxOf { it.first } < episode
            if (!scrollPage(forward)) break
        }
        val target = row ?: run {
            val last = episodeRows().maxOfOrNull { it.first }
            throw NoSuchEpisodeException("Season $season has no episode $episode" + (last?.let { " (last is $it)" } ?: ""))
        }
        val cy = target.rect.centerY()
        val play = nodes().filter { it.desc == "Play" }
            .minByOrNull { kotlin.math.abs(it.rect.centerY() - cy) }
            ?.takeIf { kotlin.math.abs(it.rect.centerY() - cy) < 160 }
            ?: throw DriverException("no Play button next to ${target.txt}")
        click(play, "episode ${target.txt.trim()}")
        val s = waitFor(6000) { detectScreen().takeIf { it == Screen.EPISODE_MENU || it == Screen.SOURCES } }
            ?: throw DriverException("episode didn't open (on ${detectScreen()})")
        if (s == Screen.EPISODE_MENU) {
            val watch = activeRoot()?.flatten()?.firstOrNull { it.txt.trim().equals("Watch", true) }
                ?: throw DriverException("no Watch option in the episode menu")
            click(watch, "episode menu: Watch")
            waitFor(8000) { if (detectScreen() == Screen.SOURCES) true else null }
                ?: throw DriverException("sources screen didn't open for the episode")
        }
        triedKeys.clear()
        currentSource = null
        currentSeason = season
        currentEpisode = episode
        currentShow?.let { prefs.lastEpisode = "$it|$season|$episode" }
    }

    /** On the show page, [season]/[episode] -> sources -> best source playing. */
    private suspend fun playEpisodeAndSource(season: Int, episode: Int): SourceRow {
        selectSeason(season)
        playEpisode(season, episode)
        val found = openSources()
        if (found == 0) throw DriverException("no sources for S${season}E$episode")
        return playBestSource(emptySet())
    }

    /** From anywhere (player, sources, show page) back to [show]'s page; re-searches if needed. */
    private suspend fun backToShow(show: String) {
        var s = detectScreen()
        var presses = 0
        while (s != Screen.SHOW && presses < 4 && s !in setOf(Screen.BROWSE, Screen.SEARCH, Screen.NOT_RUNNING)) {
            back(); presses++
            delay(1000)
            s = ensureReady()
        }
        if (s == Screen.SHOW) {
            scrollPageToTop()
            if (detailInfo()?.let { norm(it.title) == norm(show) } == true) { currentShow = show; return }
        }
        val info = findAndOpen(show, null, Kind.TV)
        if (!info.isShow) throw DriverException("couldn't find the show page for $show")
        currentShow = info.title
    }

    private fun lastEpisodeState(): Triple<String, Int, Int>? {
        val show = currentShow; val s = currentSeason; val e = currentEpisode
        if (show != null && s != null && e != null) return Triple(show, s, e)
        val p = prefs.lastEpisode.split('|')
        if (p.size != 3) return null
        return Triple(p[0], p[1].toIntOrNull() ?: return null, p[2].toIntOrNull() ?: return null)
    }

    /** "next episode": the following episode, rolling over to the next season's first. */
    suspend fun nextEpisode(): String {
        val (show, season, episode) = lastEpisodeState() ?: throw DriverException("no episode has been played yet")
        backToShow(show)
        val src = try {
            playEpisodeAndSource(season, episode + 1)
        } catch (e: NoSuchEpisodeException) {
            HeyLog.i("no S${season}E${episode + 1}; trying season ${season + 1}")
            if (seasonChip(season + 1) == null && (seasonNumbers().maxOrNull() ?: 0) <= season) {
                scrollPageToTop()
                if (seasonChip(season + 1) == null) throw DriverException("that was the last episode of $show")
            }
            playEpisodeAndSource(season + 1, 1)
        }
        return "Playing $show S${currentSeason}E$currentEpisode from ${src.label} ${src.quality}/${src.format}"
    }

    // ======================================================================
    // Sources
    // ======================================================================

    /** From a detail page, tap Watch and wait for providers to settle. */
    suspend fun openSources(maxWaitMs: Long = 25_000): Int {
        if (detectScreen() != Screen.SOURCES) {
            val watch = findText("Watch") ?: throw DriverException("no Watch button (not on a detail page)")
            click(watch, "Watch")
            waitFor(8000) { if (detectScreen() == Screen.SOURCES) true else null }
                ?: throw DriverException("sources screen didn't open")
            triedKeys.clear()
            currentSource = null
        }
        val start = SystemClock.elapsedRealtime()
        var lastCount = -1
        var stableSince = start
        while (SystemClock.elapsedRealtime() - start < maxWaitMs) {
            val all = nodes()
            val searching = all.any { it.txt.startsWith("Searching providers") }
            val count = all.firstNotNullOfOrNull { n ->
                FOUND_RE.find(n.txt.trim())?.groupValues?.let { g -> (g[1].ifEmpty { g[2] }).toIntOrNull() }
            } ?: 0
            val now = SystemClock.elapsedRealtime()
            if (count != lastCount) { lastCount = count; stableSince = now }
            if (!searching && count > 0) break
            // Don't wait for every slow provider, but early lists are mostly raw files: wait until
            // the count has been flat for 3 s (after 8 s), or take what's there at 14 s.
            if (now - start > 8000 && count >= 8 && now - stableSince > 3000) break
            if (now - start > 14_000 && count >= 8) break
            delay(400)
        }
        HeyLog.i("sources settled: $lastCount found after ${SystemClock.elapsedRealtime() - start} ms")
        return lastCount
    }

    private fun sourceList(all: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? =
        all.filter { it.isScrollable && it.rect.centerX() > sidebarRight() }
            .firstOrNull { n -> n.descendants().any { it.desc == "Play" } }

    private fun visibleRows(page: Int): List<Pair<SourceRow, AccessibilityNodeInfo>> {
        val all = nodes()
        val rows = all.filter { it.isClickable && it.descendants().any { d -> d.desc == "Play" } }
        return rows.mapIndexed { i, n ->
            val texts = n.descendants().map { it.txt.trim() }.filter { it.isNotEmpty() }
            val label = texts.firstOrNull().orEmpty()
            val tags = texts.drop(1)
            val quality = (tags + label).firstNotNullOfOrNull { QUALITY_RE.find(it)?.value } ?: "?"
            val format = tags.firstOrNull { FORMAT_RE.matches(it) } ?: "?"
            SourceRow("$page:$i", label, label.substringBefore(" - ").trim(), quality, format.uppercase(), tags) to n
        }
    }

    private fun rowSignature(): String =
        nodes().filter { it.isClickable && it.descendants().any { d -> d.desc == "Play" } }
            .joinToString("|") { "${it.rect.top}:${it.descendants().firstOrNull { d -> d.txt.isNotBlank() }?.txt}" }

    /** Scrolls the sources list one page; returns false when the list didn't move (at an end). */
    private suspend fun scrollSources(forward: Boolean): Boolean {
        val list = sourceList(nodes()) ?: return false
        val before = rowSignature()
        list.performAction(
            if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        )
        delay(450)
        if (rowSignature() != before) return true
        val r = list.rect
        val x = r.centerX().toFloat()
        val (y1, y2) = if (forward) r.bottom - r.height() * 0.15f to r.top + r.height() * 0.15f
        else r.top + r.height() * 0.15f to r.bottom - r.height() * 0.15f
        swipe(x, y1, x, y2, 300)
        delay(500)
        return rowSignature() != before
    }

    private suspend fun scrollSourcesToTop() {
        repeat(8) { if (!scrollSources(false)) return }
    }

    /** Collects up to [maxPages] pages of the sources list (scrolling), then returns to the top. */
    suspend fun listSources(maxPages: Int = 3): List<SourceRow> {
        if (detectScreen() != Screen.SOURCES) throw DriverException("not on the sources screen")
        scrollSourcesToTop()
        val out = ArrayList<SourceRow>()
        for (page in 0 until maxPages) {
            out += visibleRows(page).map { it.first }
            if (page < maxPages - 1 && !scrollSources(true)) break
        }
        scrollSourcesToTop()
        return out
    }

    /** Lower is better is NOT used: higher score = better. Least buffering beats resolution. */
    fun sourceScore(r: SourceRow): Float {
        val q = r.quality.lowercase()
        var s = when {
            q == "720p" -> 3.0f
            q == "1080p" -> 2.9f
            q == "480p" -> 1.8f
            q.contains("4k") || q.contains("2160") -> 1.0f   // often mislabelled and slower to start
            q == "cam" -> 0.2f
            else -> 2.0f
        }
        if (r.format == "HLS") s += 0.5f
        val text = r.label + " " + r.tags.joinToString(" ")
        if (r.format == "MKV" || (r.format == "?" && MKV_FILE_RE.containsMatchIn(r.label))) s -= 0.4f
        // Codecs an older phone may not decode in hardware: stutters regardless of network.
        if (HEAVY_CODEC_RE.containsMatchIn(text)) s -= 1.2f
        // Big raw release files (often several GB) take longer to start than adaptive streams.
        SIZE_GB_RE.find(text)?.groupValues?.get(1)?.toFloatOrNull()?.let { if (it >= 3f) s -= 0.5f }
        if (FOREIGN_RE.containsMatchIn(text)) s -= 2.5f
        s += prefs.providerScore(r.provider) * 0.6f
        return s
    }

    suspend fun playBestSource(
        exclude: Set<String> = triedKeys,
        excludeLabels: Set<String> = emptySet(),
        attempt: Int = 1,
    ): SourceRow {
        val rows = listSources()
        if (rows.isEmpty()) throw DriverException("no sources found")
        val candidates = rows.filter { it.key !in exclude && it.label !in excludeLabels }
        if (candidates.isEmpty()) throw DriverException("tried all ${rows.size} visible sources")
        val best = candidates.withIndex()
            .maxBy { (i, r) -> sourceScore(r) - i * 0.01f }   // earlier rows win ties
            .value
        HeyLog.i("picked source ${best.key} ${best.label} ${best.quality}/${best.format} score=%.2f".format(sourceScore(best)))
        val t0 = SystemClock.elapsedRealtime()
        playSource(best)
        if (waitForPlayer()) {
            val ms = SystemClock.elapsedRealtime() - t0
            HeyLog.i("player up after $ms ms")
            // Learn "starts quickly" per provider (the user cares about buffering, not resolution).
            if (ms < 8000) prefs.recordProvider(best.provider, 0.25f)
            return best
        }
        // Some sources (raw files, dead links) never open the player: penalise and try the next.
        prefs.recordProvider(best.provider, -0.5f)
        if (detectScreen() != Screen.SOURCES) { back(); delay(800) }
        if (detectScreen() != Screen.SOURCES) throw DriverException("${best.label} didn't start and sources page is gone")
        if (attempt >= 3) throw DriverException("3 sources failed to start")
        HeyLog.w("${best.label} didn't start; trying the next source")
        return playBestSource(exclude + best.key, excludeLabels + best.label, attempt + 1)
    }

    /**
     * True once the player is up (ExoPlayer frame present). Some providers resolve slowly behind a
     * loading screen, so keep waiting (up to [maxMs]) as long as we've left the sources list; give
     * up early only if we're still on the list after [listMs] (the click did nothing).
     */
    suspend fun waitForPlayer(listMs: Long = 8_000, maxMs: Long = 25_000): Boolean {
        val start = SystemClock.elapsedRealtime()
        while (true) {
            val all = nodes()
            if (isPlayer(all)) return true
            val elapsed = SystemClock.elapsedRealtime() - start
            if (elapsed > maxMs) return false
            if (elapsed > listMs && detectScreen() == Screen.SOURCES) return false
            delay(300)
        }
    }

    suspend fun playSource(row: SourceRow) {
        val page = row.key.substringBefore(':').toInt()
        val idx = row.key.substringAfter(':').toInt()
        // Find the row by what it says, scrolling down from the top: how many rows fit on a "page"
        // differs between screens (a 1080p TV vs a phone), so the remembered page:row can be off.
        fun same(r: SourceRow) = r.label == row.label && r.tags == row.tags
        scrollSourcesToTop()
        var target: Pair<SourceRow, AccessibilityNodeInfo>? = null
        for (p in 0..8) {
            val visible = visibleRows(p)
            target = (if (p == page) visible.getOrNull(idx)?.takeIf { same(it.first) } else null)
                ?: visible.firstOrNull { same(it.first) }
            if (target != null || !scrollSources(true)) break
        }
        if (target == null) throw DriverException("source ${row.label} no longer visible")
        triedKeys += row.key
        currentSource = row
        prefs.lastSource = "${row.provider}|${row.label}"
        click(target.second, "source ${row.label}")
    }

    /** Called after "it keeps buffering" etc.: penalise this provider, go back, play the next best. */
    suspend fun nextSource(reason: String): SourceRow {
        // After a service restart the in-memory state is gone; fall back to the persisted source.
        val bad = currentSource?.let { it.provider to it.label }
            ?: prefs.lastSource.takeIf { it.contains('|') }?.let { it.substringBefore('|') to it.substringAfter('|') }
        bad?.let { prefs.recordProvider(it.first, -1f) }
        HeyLog.i("next source requested ($reason); leaving ${bad?.second ?: "unknown source"}")
        var s = detectScreen()
        var presses = 0
        while (s != Screen.SOURCES && presses < 3) {
            if (s == Screen.DETAIL) { openSources(); s = Screen.SOURCES; break }
            if (s == Screen.SHOW) {
                val (_, season, episode) = lastEpisodeState() ?: break
                selectSeason(season); playEpisode(season, episode); openSources()
                s = Screen.SOURCES; break
            }
            back(); presses++
            delay(1000)
            s = ensureReady()
        }
        if (s != Screen.SOURCES) throw DriverException("couldn't get back to the sources list (on $s)")
        return playBestSource(triedKeys, setOfNotNull(bad?.second))
    }

    /** Reward the current source when playback is accepted (e.g. user never complained). */
    fun markCurrentGood() { currentSource?.let { prefs.recordProvider(it.provider, +0.3f) } }

    // ======================================================================
    // Playback control
    // ======================================================================

    fun mediaKey(code: Int) {
        val am = svc.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val t = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
        HeyLog.i("media key ${KeyEvent.keyCodeToString(code)}")
    }

    // CinemaHQ's player (ExoPlayer + Compose overlay) registers no MediaSession, so media keys do
    // nothing. Its controls auto-hide; a tap on the video shows them (and a second tap hides them),
    // so only tap when the wanted button isn't already visible.

    private fun isPlayer(all: List<AccessibilityNodeInfo>) =
        all.any { it.viewIdResourceName?.endsWith("exo_content_frame") == true }

    private suspend fun pressPlayerButton(desc: String): Boolean {
        var all = nodes()
        if (!isPlayer(all)) throw DriverException("no video is playing")
        all.firstOrNull { it.desc.equals(desc, true) }?.let { return click(it, "player $desc") }
        val other = if (desc == "Pause") "Play" else "Pause"
        if (all.any { it.desc.equals(other, true) }) {
            HeyLog.i("player already in the requested state ($other showing)")
            return true
        }
        val r = displayRect()
        tap(r.centerX().toFloat(), r.centerY().toFloat())
        val btn = waitFor(1500, 150) { nodes().firstOrNull { it.desc.equals(desc, true) || it.desc.equals(other, true) } }
            ?: throw DriverException("player controls didn't appear")
        if (btn.desc.equals(other, true)) { HeyLog.i("player already ${if (desc == "Pause") "paused" else "playing"}"); return true }
        return click(btn, "player $desc")
    }

    suspend fun pause() { pressPlayerButton("Pause") }

    suspend fun resume() { pressPlayerButton("Play") }

    /** Current position/duration from the player overlay (shows controls if needed). */
    fun playerTimes(): Pair<String, String>? {
        val times = nodes().map { it.txt.trim() }.filter { TIME_RE.matches(it) }
        return if (times.size >= 2) times[0] to times[1] else null
    }

    /** Full macro: search, pick the right title (year-aware), open sources, play the best one. */
    suspend fun play(title: String, year: Int?, kind: Kind?, season: Int? = null, episode: Int? = null): String {
        val t0 = SystemClock.elapsedRealtime()
        // A follow-up like "season 2 episode 3" while the show page is open skips the search.
        val onPage = if (season != null && detectScreen() == Screen.SHOW) {
            scrollPageToTop(); detailInfo()?.takeIf { it.isShow && norm(it.title) == norm(title) }
        } else null
        val info = onPage ?: findAndOpen(title, year, if (season != null) Kind.TV else kind)
        if (info.isShow) {
            currentShow = info.title
            if (season == null) throw NeedEpisodeException(info.title, seasonNumbers())
            val src = playEpisodeAndSource(season, episode ?: 1)
            val secs = (SystemClock.elapsedRealtime() - t0) / 1000.0
            return "Playing ${info.title} S${season}E${episode ?: 1} from ${src.label} ${src.quality}/${src.format} — %.1fs".format(secs)
        }
        currentShow = null; currentSeason = null; currentEpisode = null; prefs.lastEpisode = ""
        val found = openSources()
        if (found == 0) throw DriverException("no sources for ${info.title}")
        val src = playBestSource(emptySet())
        val secs = (SystemClock.elapsedRealtime() - t0) / 1000.0
        return "Playing ${info.title} (${info.meta}) from ${src.label} ${src.quality}/${src.format} — %.1fs".format(secs)
    }

    fun displayRect(): Rect = appRoot()?.rect?.takeIf { !it.isEmpty }
        ?: Rect(0, 0, svc.resources.displayMetrics.widthPixels, svc.resources.displayMetrics.heightPixels)

    companion object {
        private val CHIP_LABELS = setOf("Movies", "TV Shows", "Anime", "Games", "Live TV", "Music")
        private const val STARTUP_FIRST_MS = 6_000L
        private const val STARTUP_EXTRA_MS = 3_000L
        val SIDEBAR_ORDER = listOf("Search", "Movies", "TV Shows", "Live TV", "Anime", "Music", "Games",
            "Favourites", "Downloads", "History", "Services", "Settings")
        val SIDEBAR_LABELS = SIDEBAR_ORDER.toSet()
        private val TYPE_RE = Regex("^(MOVIE|TV|TV SHOW|SHOW|SERIES|ANIME|EPISODE)$", RegexOption.IGNORE_CASE)
        private val RATING_RE = Regex("^\\d{1,2}(\\.\\d)?$")
        // "2008 • ..." for films, "2022 - 2025 • ..." / "2022 - • ..." for shows.
        private val YEAR_META_RE = Regex("^((?:19|20)\\d{2})(?:\\s*-\\s*(?:(?:19|20)\\d{2})?)?\\s*•")
        private val EP_RE = Regex("^E(\\d+):")
        private val SEASON_RE = Regex("^Season (\\d+)$", RegexOption.IGNORE_CASE)
        private const val EPISODE_MENU_TEXT = "What would you like to do?"
        private val TIME_RE = Regex("^\\d{1,2}(:\\d{2}){1,2}$")
        // "18 found" (Shield, while loading) or the "All (58)" filter chip (both layouts).
        private val FOUND_RE = Regex("^(?:(\\d+) found|All \\((\\d+)\\))$")
        private val FOREIGN_RE = Regex("(?i)\\b(hindi|tamil|telugu|malayalam|kannada|bengali|urdu|spanish|español|latino|castellano|french|français|german|deutsch|italian|italiano|portuguese|russian|turkish|arabic|korean|japanese|dub(bed)?)\\b")
        private val QUALITY_RE = Regex("(?i)\\b(4K|2160p|1440p|1080p|720p|480p|360p|CAM|HD|SD)\\b")
        private val MKV_FILE_RE = Regex("(?i)\\.mkv\\b")
        private val HEAVY_CODEC_RE = Regex("(?i)\\b(av1|x265|h\\.?265|hevc|10.?bit|hdr10?|dolby.?vision|dv)\\b")
        private val SIZE_GB_RE = Regex("(?i)\\b(\\d+(?:\\.\\d+)?)\\s*GB\\b")
        private val FORMAT_RE = Regex("(?i)^(HLS|MKV|MP4|DASH|M3U8)$")
    }
}
