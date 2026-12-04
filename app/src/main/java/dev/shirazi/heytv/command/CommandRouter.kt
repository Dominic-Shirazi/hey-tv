// Single entry point for every command source: text -> TvIntent (regex fast path, Bonsai2 for the
// rest) -> CinemaDriver. A Mutex makes sure only one UI-driving operation runs at a time.
// Results carry short phrases for talk-back: an acknowledgement spoken while slow work runs, then
// a result phrase only when there's something to say (errors, questions). Successful plays stay
// quiet: the movie starting is the answer.

package dev.shirazi.heytv.command

import dev.shirazi.heytv.driver.CinemaDriver
import dev.shirazi.heytv.driver.DriverException
import dev.shirazi.heytv.driver.Kind
import dev.shirazi.heytv.driver.NeedEpisodeException
import dev.shirazi.heytv.driver.NoSuchEpisodeException
import dev.shirazi.heytv.driver.OtherApps
import dev.shirazi.heytv.memory.Memory
import dev.shirazi.heytv.memory.Tmdb
import dev.shirazi.heytv.memory.TurnLog
import dev.shirazi.heytv.sports.Schedule
import dev.shirazi.heytv.sports.Verdict
import dev.shirazi.heytv.util.HeyLog
import dev.shirazi.heytv.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class CommandResult(
    val ok: Boolean,
    val message: String,
    val intent: TvIntent? = null,
    /** What to say out loud afterwards (null = nothing). */
    val speech: String? = null,
    /** The speech asks a question: listen again right after it, no wake word needed. */
    val expectReply: Boolean = false,
)

class CommandRouter(
    val driver: CinemaDriver,
    private val prefs: Prefs,
    /** Al Jazeera / SportzX (null in tests). */
    val apps: OtherApps? = null,
    cacheDir: java.io.File? = null,
    /** Household memory on this Player (null in tests). */
    val memory: Memory? = null,
) : CommandSink {
    private val llm = LlmParser(prefs)
    private val lock = Mutex()
    private val schedule = Schedule(cacheDir ?: java.io.File(System.getProperty("java.io.tmpdir") ?: "/tmp"),
        runCatching { java.time.ZoneId.of(prefs.homeZone) }.getOrDefault(java.time.ZoneId.systemDefault()), prefs.favoriteTeams)
    // The schedule answer from the acknowledgement step, reused by execute (same team, < 2 min old).
    private var lastVerdict: Triple<String, Long, Verdict>? = null

    private fun verdict(team: String): Verdict {
        lastVerdict?.let { (t, at, v) -> if (t.equals(team, true) && System.currentTimeMillis() - at < 120_000) return v }
        return schedule.check(team).also { lastVerdict = Triple(team, System.currentTimeMillis(), it) }
    }

    suspend fun parse(text: String): TvIntent {
        val quick = RegexParser.parse(text)
        // A play request still goes past Bonsai2 when it can help (~1 s): it fixes speech-to-text
        // and accent errors ("grumpier old man"), resolves "Superman, the original" to Superman
        // (1978), and says movie vs show, which saves searching both CinemaHQ tabs (~15 s).
        if (quick != null && !(quick.action == Action.PLAY && quick.title != null && (quick.kind == null || quick.year == null))) return quick
        val smart = if (prefs.llmApiKey.isNotBlank()) withContext(Dispatchers.IO) { llm.parse(text, memory?.promptBlock().orEmpty()) } else null
        if (quick != null) {
            if (smart?.action == Action.PLAY && !smart.title.isNullOrBlank()) {
                return trustYear(text, smart.copy(season = smart.season ?: quick.season, episode = smart.episode ?: quick.episode,
                    kind = smart.kind ?: quick.kind, year = quick.year ?: smart.year))
            }
            return quick
        }
        if (smart != null && smart.action != Action.UNKNOWN) return if (smart.action == Action.PLAY) trustYear(text, smart) else smart
        // Nothing understood it. A few words with no question in them is most likely a title said
        // on its own ("Grumpy Old Men"): try to play it rather than give up.
        val t = text.trim().trimEnd('.', '!', '?')
        if (t.lowercase() !in NOT_A_TITLE && t.length >= 3 && t.split(Regex("\\s+")).size in 1..6 && !t.contains(Regex("(?i)^(what|why|how|who|when|where|is|are|can|do|does)\\b")))
            return TvIntent(Action.PLAY, title = t, source = "bare-title")
        return smart ?: TvIntent(Action.UNKNOWN, reason = text)
    }

    /**
     * Bonsai2's year is a guess (it said 1994 for My Cousin Vinny, 1992). Keep it only when the
     * person picked a version ("the original", "the new one", a year); otherwise CinemaHQ's best
     * title match decides.
     */
    private fun trustYear(text: String, i: TvIntent): TvIntent =
        if (i.year != null && !VERSION_WORDS.containsMatchIn(
                i.title?.split(' ')?.fold(text.lowercase()) { acc, w -> acc.replace(w.lowercase(), " ") } ?: text)) i.copy(year = null) else i

    /** Parse plus filling in the open/last show; what a Remote asks for before speaking its ack. */
    suspend fun prepare(text: String): TvIntent {
        // Household aliases first ("the ducks" -> "Oregon Ducks", a word Whisper keeps mishearing).
        val said = memory?.applyAliases(text) ?: text
        if (said != text) HeyLog.i("aliases: \"$text\" -> \"$said\"")
        return withContext(Dispatchers.IO) { resolveTitle(text, fillShow(parse(said))) }
    }

    /**
     * TMDB check for a play request (when a key is set): the real title, movie vs show, and —
     * when a version was asked for or several titles share the name — its year.
     */
    private fun resolveTitle(text: String, i: TvIntent): TvIntent {
        if (i.action != Action.PLAY || i.title.isNullOrBlank() || i.season != null) return i
        val t = Tmdb(prefs.tmdbKey).takeIf { it.enabled } ?: return i
        val hit = t.resolve(i.title, i.year, i.kind?.name?.lowercase()) ?: return i
        return i.copy(title = hit.title, kind = if (hit.kind == "tv") Kind.TV else Kind.MOVIE,
            // Keep a year when one was asked for, or when several titles share the name (then the
            // most popular one's year, e.g. Iron Man 2008 rather than 1951).
            year = if (i.year != null || hit.ambiguous) hit.year else null)
    }

    /** Free text ("play iron man", "it keeps buffering") end to end. [ack] hears the acknowledgement. */
    override suspend fun handleText(text: String, ack: ((String) -> Unit)?): CommandResult {
        HeyLog.i("command: \"$text\"")
        val intent = prepare(text)
        HeyLog.i("intent: ${intent.toJson()}")
        val said = ack(intent)
        said?.let { a -> ack?.invoke(a) }
        val t0 = System.currentTimeMillis()
        return execute(intent).also { r -> logTurn(text, intent, said, r, System.currentTimeMillis() - t0) }
    }

    /** Turn log (files/turns.jsonl) for this Player; the Context comes from the driver's service. */
    fun logTurn(text: String?, intent: TvIntent?, ack: String?, r: CommandResult, ms: Long) {
        val ctx = apps?.context ?: return
        TurnLog.add(ctx, org.json.JSONObject().put("heard", text).put("intent", intent?.toJson()).put("ack", ack)
            .put("ok", r.ok).put("message", r.message).put("speech", r.speech).put("ms", ms))
    }

    /**
     * What to say while the command runs. For a game this already checks the schedule (a second
     * or so): "The Ducks are playing USC right now. Putting it on." — or nothing, when the answer
     * is that there's no game (execute says that instead).
     */
    suspend fun ack(i: TvIntent): String? = when (i.action) {
        Action.GAME -> i.title?.let { t -> withContext(Dispatchers.IO) { runCatching { verdict(t) }.getOrNull() } }
            ?.let { v -> if (v is Verdict.On) schedule.say(v) else null }
        else -> acknowledgement(i)
    }

    /** "season 2 episode 3" with no title means the show that's open or was last played. */
    private fun fillShow(i: TvIntent): TvIntent {
        if (i.action != Action.PLAY || i.title != null || i.season == null && i.episode == null) return i
        val show = driver.currentShow ?: prefs.lastEpisode.substringBefore('|').takeIf { it.isNotBlank() } ?: return i
        return i.copy(title = show, kind = Kind.TV, season = i.season ?: driver.currentSeason ?: 1)
    }

    /** Said right away, while the (slow) driver work runs. Quick actions get none. */
    fun acknowledgement(i: TvIntent): String? = when (i.action) {
        Action.PLAY -> i.title?.let { t ->
            // Without an episode it may turn out to be a show (and end in a question), so stay neutral.
            if (i.season != null) "Putting on $t, season ${i.season}, episode ${i.episode ?: 1}." else "Finding $t."
        }
        Action.NEXT_SOURCE -> "Okay, trying another source."
        Action.NEXT_EPISODE -> "Next episode."
        Action.CHANNEL -> "Putting on ${i.title ?: "the channel"}."
        Action.YOUTUBE -> if (i.reason == "play") "Playing ${i.title} from YouTube." else "Searching YouTube for ${i.title}."
        Action.MUSIC -> if (i.title.isNullOrBlank() || i.title == "music") "Putting on some music." else "Playing ${i.title}."
        else -> null
    }

    /** The command running now, so a remote's "cancel" (tapping the mic again) can stop it. */
    @Volatile private var running: kotlinx.coroutines.Job? = null

    /** Stops the command in progress (if any). Returns true if there was one. */
    fun cancel(): Boolean = running?.let { if (it.isActive) { HeyLog.i("command cancelled"); it.cancel(); true } else false } ?: false

    suspend fun execute(intent: TvIntent): CommandResult {
        // "cancel" / "stop" don't wait their turn behind the command they're meant to stop.
        if (intent.action == Action.CANCEL) {
            val stopped = cancel()
            return CommandResult(true, if (stopped) "Cancelled" else "Okay", intent, speech = if (stopped) "Okay, cancelled." else "Okay.")
        }
        if (intent.action == Action.STOP) cancel()
        return executeCancellable(intent)
    }

    private suspend fun executeCancellable(intent: TvIntent): CommandResult = try {
        kotlinx.coroutines.coroutineScope {
            val job = async { executeUnsafe(intent) }
            running = job
            try { job.await() } finally { if (running === job) running = null }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        CommandResult(false, "Cancelled", intent, speech = "Okay, cancelled.")
    } catch (e: NeedEpisodeException) {
        val n = e.seasons.size
        val q = if (n > 1) "${e.show} has $n seasons. Which season and episode?" else "Which episode of ${e.show}?"
        CommandResult(false, q, intent, speech = q, expectReply = true)
    } catch (e: NoSuchEpisodeException) {
        CommandResult(false, e.message.orEmpty(), intent, speech = e.message + ".")
    } catch (e: DriverException) {
        HeyLog.w("command failed", e)
        CommandResult(false, e.message.orEmpty(), intent, speech = spokenFailure(intent))
    } catch (e: Exception) {
        HeyLog.w("command failed", e)
        CommandResult(false, e.message ?: e.javaClass.simpleName, intent, speech = spokenFailure(intent))
    }

    private fun spokenFailure(i: TvIntent) = when (i.action) {
        Action.PLAY -> "Sorry, I couldn't get ${i.title ?: "that"} to play."
        Action.NEXT_SOURCE -> "Sorry, I couldn't find a better source."
        Action.NEXT_EPISODE -> "Sorry, I couldn't start the next episode."
        Action.CHANNEL -> "Sorry, I couldn't put on ${i.title ?: "that channel"}."
        Action.GAME -> "Sorry, I couldn't find a stream for the ${i.title ?: ""} game."
        Action.SCHEDULE -> "Sorry, I couldn't get the schedule."
        Action.YOUTUBE -> "Sorry, YouTube didn't work."
        Action.MUSIC -> "Sorry, I couldn't get the music going."
        Action.REMEMBER, Action.FORGET -> "Sorry, I couldn't save that."
        Action.PAUSE, Action.RESUME -> "Nothing is playing."
        else -> "Sorry, that didn't work."
    }

    private suspend fun executeUnsafe(intent: TvIntent): CommandResult = locked {
        // Anything that changes the screen wakes a sleeping box (and the TV) first.
        if (intent.action !in setOf(Action.SCHEDULE, Action.UNKNOWN)) apps?.wakeUp()
        when (intent.action) {
            Action.PLAY -> {
                val title = intent.title ?: return@locked CommandResult(false, "play needs a title", intent,
                    speech = "Which show?")
                apps?.closeCurrent(keep = OtherApps.CINEMAHQ)
                if (apps != null && intent.kind == null && intent.year == null && intent.season == null) {
                    // "play fleetwood mac": nothing in CinemaHQ by that name -> it's probably music.
                    try { return@locked CommandResult(true, driver.play(title, null, null, null, null), intent) }
                    catch (e: DriverException) {
                        if (e.message?.startsWith("no results") != true) throw e
                        HeyLog.i("no movie/show called '$title'; trying music")
                        return@locked CommandResult(true, apps.youtube("$title mix", play = true, playlists = true), intent,
                            speech = "I didn't find a movie called $title, so here's music.")
                    }
                }
                CommandResult(true, driver.play(title, intent.year, intent.kind, intent.season, intent.episode), intent)
                    .also { remembered(title, intent) }
            }
            Action.PAUSE -> {
                if (apps?.foreground() in OTHER_APPS) { if (!apps!!.pressPlayPause(true)) throw DriverException("no pause button") }
                else driver.pause()
                CommandResult(true, "Paused", intent)
            }
            Action.RESUME -> {
                if (apps?.foreground() in OTHER_APPS) { if (!apps!!.pressPlayPause(false)) throw DriverException("no play button") }
                else driver.resume()
                CommandResult(true, "Resumed", intent)
            }
            Action.NEXT_SOURCE -> if (apps?.isSportzX() == true) {
                CommandResult(true, apps.nextStream(), intent)
            } else {
                val s = driver.nextSource(intent.reason ?: "user asked")
                CommandResult(true, "Switched to ${s.label} ${s.quality}/${s.format}", intent)
            }
            Action.CHANNEL -> {
                val a = apps ?: throw DriverException("no app driver")
                if (intent.title?.contains(Regex("(?i)jaz")) != true) {
                    val say = "I only know Al Jazeera so far."
                    return@locked CommandResult(false, say, intent, speech = say)
                }
                CommandResult(true, a.alJazeeraLive(), intent)
            }
            Action.REMEMBER -> {
                val m = memory ?: throw DriverException("no memory here")
                val fact = intent.reason?.trim()?.trimEnd('.') ?: return@locked CommandResult(false, "remember what?", intent, speech = "What should I remember?", expectReply = true)
                // "the ducks means Oregon", "when I say X I mean Y", "by X I mean Y" -> an alias.
                val alias = ALIAS_RES.firstNotNullOfOrNull { it.matchEntire(fact) }
                val say = if (alias != null) {
                    val (k, v) = alias.groupValues[1].trim() to alias.groupValues[2].trim()
                    m.addAlias(k, v); "Got it. $k means $v."
                } else { m.addNote(fact); "Got it. I'll remember that $fact." }
                CommandResult(true, say, intent, speech = say)
            }
            Action.FORGET -> {
                val n = memory?.forget(intent.reason.orEmpty()) ?: 0
                val say = if (n > 0) "Okay, I forgot that." else "I didn't have anything about that."
                CommandResult(n > 0, say, intent, speech = say)
            }
            Action.YOUTUBE -> {
                val a = apps ?: throw DriverException("no app driver")
                val q = intent.title ?: return@locked CommandResult(false, "search for what?", intent, speech = "What should I look for?", expectReply = true)
                CommandResult(true, a.youtube(q, play = intent.reason == "play"), intent)
            }
            Action.MUSIC -> {
                val a = apps ?: throw DriverException("no app driver")
                val q = intent.title?.takeIf { it.isNotBlank() && it != "music" } ?: "feel good music"
                // One song: that video (autoplay continues with similar songs). Artist/genre: a
                // playlist or mix, so it keeps going.
                CommandResult(true, if (intent.reason == "song") a.youtube("$q official audio", play = true)
                    else a.youtube("$q mix", play = true, playlists = true), intent)
            }
            Action.GAME, Action.SCHEDULE -> {
                val team = intent.title ?: return@locked CommandResult(false, "which team?", intent, speech = "Which team?", expectReply = true)
                val v = withContext(Dispatchers.IO) { verdict(team) }
                lastVerdict = null
                val say = schedule.say(v)
                when {
                    v is Verdict.On && intent.action == Action.GAME -> {
                        val a = apps ?: throw DriverException("no app driver")
                        CommandResult(true, a.playGame(v.game), intent)
                    }
                    v is Verdict.On -> {
                        val now = say.substringBefore(" Putting it on.").removeSuffix(".") + ". Say \"put the game on\" to watch it."
                        CommandResult(true, now, intent, speech = now)
                    }
                    else -> CommandResult(v !is Verdict.NoTeam, say, intent, speech = say)
                }
            }
            Action.NEXT_EPISODE -> CommandResult(true, driver.nextEpisode(), intent)
                .also { driver.currentShow?.let { sh -> memory?.recordWatched(sh, "tv", null, driver.currentSeason, driver.currentEpisode) } }
            // "stop" / "close this" / "turn it off": end whatever is playing, back to the home screen.
            Action.STOP -> { apps?.closeCurrent() ?: driver.back(); CommandResult(true, "Stopped", intent) }
            Action.CANCEL -> CommandResult(true, "Okay", intent, speech = "Okay.")
            Action.BACK -> { driver.back(); CommandResult(true, "Back", intent) }
            Action.UNKNOWN -> CommandResult(false, "Didn't understand: ${intent.reason}", intent,
                speech = "Sorry, I didn't catch that.")
        }
    }

    private fun remembered(title: String, i: TvIntent) {
        val show = driver.currentShow
        if (show != null && i.kind != Kind.MOVIE) memory?.recordWatched(show, "tv", null, driver.currentSeason, driver.currentEpisode)
        else memory?.recordWatched(driver.currentTitle ?: title, i.kind?.name?.lowercase(), i.year)
    }

    /** Runs a single driver operation under the lock (used by the individual MCP tools). */
    suspend fun <T> locked(block: suspend () -> T): T = lock.withLock {
        withContext(Dispatchers.Default) { block() }
    }

    fun kindOf(s: String?): Kind? = when (s?.lowercase()) {
        "movie", "film" -> Kind.MOVIE
        "tv", "show", "series" -> Kind.TV
        else -> null
    }

    companion object {
        /** Fixed phrases worth caching on the phone at startup. */
        /** Things people say that are never a title ("Oh.", "Okay."). */
        private val NOT_A_TITLE = setOf("oh", "ok", "okay", "yes", "yeah", "no", "nope", "um", "uh", "hmm", "thanks", "thank you",
            "never mind", "nevermind", "cancel", "nothing", "what", "huh", "sorry", "wait", "hello", "hi", "hey")
        private val ALIAS_RES = listOf(
            Regex("(?i)^(?:when (?:i|we|dad|he|she) says? )(.+?),? (?:i|we|he|she) means? (.+)$"),
            Regex("(?i)^by (.+?),? (?:i|we|he|she) means? (.+)$"),
            Regex("(?i)^(.+?) (?:means|is short for|refers to) (?:the )?(.+)$"),
        )
        private val VERSION_WORDS = Regex("(?i)\\b(original|first|old|older|classic|new|newer|newest|latest|remake|reboot|(19|20)\\d\\d)\\b")
        private val OTHER_APPS = setOf(OtherApps.ALJAZEERA, OtherApps.SPORTZX, OtherApps.YOUTUBE_TV)

        val COMMON_PHRASES = listOf(
            "Putting on Al Jazeera.",
            "Okay, trying another source.", "Next episode.", "Sorry, I didn't catch that.",
            "Sorry, I couldn't find a better source.", "Nothing is playing.", "Sorry, that didn't work.",
            "Sorry, I couldn't start the next episode.",
        )
    }
}
