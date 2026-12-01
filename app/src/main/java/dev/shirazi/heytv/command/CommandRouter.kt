// Single entry point for every command source: text -> TvIntent (regex fast path, Bonsai2 for the
// rest) -> CinemaDriver. A Mutex makes sure only one UI-driving operation runs at a time.

package dev.shirazi.heytv.command

import dev.shirazi.heytv.driver.CinemaDriver
import dev.shirazi.heytv.driver.Kind
import dev.shirazi.heytv.util.HeyLog
import dev.shirazi.heytv.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class CommandResult(val ok: Boolean, val message: String, val intent: TvIntent? = null)

class CommandRouter(val driver: CinemaDriver, prefs: Prefs) {
    private val llm = LlmParser(prefs)
    private val lock = Mutex()

    suspend fun parse(text: String): TvIntent {
        RegexParser.parse(text)?.let { return it }
        return withContext(Dispatchers.IO) { llm.parse(text) } ?: TvIntent(Action.UNKNOWN, reason = text)
    }

    /** Free text ("play iron man", "it keeps buffering") end to end. */
    suspend fun handleText(text: String): CommandResult {
        HeyLog.i("command: \"$text\"")
        val intent = parse(text)
        HeyLog.i("intent: ${intent.toJson()}")
        return execute(intent)
    }

    suspend fun execute(intent: TvIntent): CommandResult = try {
        executeUnsafe(intent)
    } catch (e: Exception) {
        HeyLog.w("command failed", e)
        CommandResult(false, e.message ?: e.javaClass.simpleName, intent)
    }

    private suspend fun executeUnsafe(intent: TvIntent): CommandResult = locked {
        when (intent.action) {
            Action.PLAY -> {
                val title = intent.title ?: return@locked CommandResult(false, "play needs a title", intent)
                if (intent.season != null) HeyLog.i("season/episode selection not mapped yet; opening the show")
                CommandResult(true, driver.play(title, intent.year, intent.kind), intent)
            }
            Action.PAUSE -> { driver.pause(); CommandResult(true, "Paused", intent) }
            Action.RESUME -> { driver.resume(); CommandResult(true, "Resumed", intent) }
            Action.NEXT_SOURCE -> {
                val s = driver.nextSource(intent.reason ?: "user asked")
                CommandResult(true, "Switched to ${s.label} ${s.quality}/${s.format}", intent)
            }
            Action.STOP -> { driver.back(); CommandResult(true, "Stopped", intent) }
            Action.BACK -> { driver.back(); CommandResult(true, "Back", intent) }
            Action.UNKNOWN -> CommandResult(false, "Didn't understand: ${intent.reason}", intent)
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
}
