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
import dev.shirazi.heytv.util.HeyLog
import dev.shirazi.heytv.util.Prefs
import kotlinx.coroutines.Dispatchers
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

class CommandRouter(val driver: CinemaDriver, private val prefs: Prefs) : CommandSink {
    private val llm = LlmParser(prefs)
    private val lock = Mutex()

    suspend fun parse(text: String): TvIntent {
        RegexParser.parse(text)?.let { return it }
        return withContext(Dispatchers.IO) { llm.parse(text) } ?: TvIntent(Action.UNKNOWN, reason = text)
    }

    /** Parse plus filling in the open/last show; what a Remote asks for before speaking its ack. */
    suspend fun prepare(text: String): TvIntent = fillShow(parse(text))

    /** Free text ("play iron man", "it keeps buffering") end to end. [ack] hears the acknowledgement. */
    override suspend fun handleText(text: String, ack: ((String) -> Unit)?): CommandResult {
        HeyLog.i("command: \"$text\"")
        val intent = prepare(text)
        HeyLog.i("intent: ${intent.toJson()}")
        acknowledgement(intent)?.let { a -> ack?.invoke(a) }
        return execute(intent)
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
        else -> null
    }

    suspend fun execute(intent: TvIntent): CommandResult = try {
        executeUnsafe(intent)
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
        Action.PAUSE, Action.RESUME -> "Nothing is playing."
        else -> "Sorry, that didn't work."
    }

    private suspend fun executeUnsafe(intent: TvIntent): CommandResult = locked {
        when (intent.action) {
            Action.PLAY -> {
                val title = intent.title ?: return@locked CommandResult(false, "play needs a title", intent,
                    speech = "Which show?")
                CommandResult(true, driver.play(title, intent.year, intent.kind, intent.season, intent.episode), intent)
            }
            Action.PAUSE -> { driver.pause(); CommandResult(true, "Paused", intent) }
            Action.RESUME -> { driver.resume(); CommandResult(true, "Resumed", intent) }
            Action.NEXT_SOURCE -> {
                val s = driver.nextSource(intent.reason ?: "user asked")
                CommandResult(true, "Switched to ${s.label} ${s.quality}/${s.format}", intent)
            }
            Action.NEXT_EPISODE -> CommandResult(true, driver.nextEpisode(), intent)
            Action.STOP -> { driver.back(); CommandResult(true, "Stopped", intent) }
            Action.BACK -> { driver.back(); CommandResult(true, "Back", intent) }
            Action.UNKNOWN -> CommandResult(false, "Didn't understand: ${intent.reason}", intent,
                speech = "Sorry, I didn't catch that.")
        }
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
        val COMMON_PHRASES = listOf(
            "Okay, trying another source.", "Next episode.", "Sorry, I didn't catch that.",
            "Sorry, I couldn't find a better source.", "Nothing is playing.", "Sorry, that didn't work.",
            "Sorry, I couldn't start the next episode.",
        )
    }
}
