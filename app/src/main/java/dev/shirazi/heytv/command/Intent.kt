// The structured command every input path (voice, Fold remote, MCP, typed) is reduced to, plus the
// fast regex parser that handles the common phrasings without an LLM round-trip.

package dev.shirazi.heytv.command

import dev.shirazi.heytv.driver.Kind
import org.json.JSONObject

enum class Action { PLAY, PAUSE, RESUME, NEXT_SOURCE, STOP, BACK, UNKNOWN }

data class TvIntent(
    val action: Action,
    val title: String? = null,
    val year: Int? = null,
    val kind: Kind? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val reason: String? = null,
    val source: String = "regex",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("action", action.name.lowercase())
        title?.let { put("title", it) }
        year?.let { put("year", it) }
        kind?.let { put("kind", it.name.lowercase()) }
        season?.let { put("season", it) }
        episode?.let { put("episode", it) }
        reason?.let { put("reason", it) }
        put("parser", source)
    }

    companion object {
        fun fromJson(o: JSONObject, source: String): TvIntent {
            val action = runCatching { Action.valueOf(o.optString("action", "unknown").uppercase()) }
                .getOrDefault(Action.UNKNOWN)
            fun optInt(k: String) = if (o.has(k) && !o.isNull(k)) o.optInt(k).takeIf { it > 0 } else null
            val kind = when (o.optString("kind", "").lowercase()) {
                "movie" -> Kind.MOVIE
                "tv", "show", "series" -> Kind.TV
                else -> null
            }
            return TvIntent(
                action = action,
                title = o.optString("title", "").takeIf { it.isNotBlank() && it != "null" },
                year = optInt("year"),
                kind = kind,
                season = optInt("season"),
                episode = optInt("episode"),
                reason = o.optString("reason", "").takeIf { it.isNotBlank() && it != "null" },
                source = source,
            )
        }
    }
}

object RegexParser {
    private val NEXT = Regex("(?i)\\b(new|next|another|different|other|switch|change)\\s+(source|link|stream|server)\\b|buffer|freez|stutter|lag+ing|keeps? (stopping|loading|pausing)|not (working|loading|playing)|won'?t (play|load)|spinning")
    private val PAUSE = Regex("(?i)^(pause|hold on|wait|stop for a (sec|second|minute))\\b")
    private val RESUME = Regex("(?i)^(resume|play|unpause|continue|keep (going|playing)|go)$")
    private val STOP = Regex("(?i)^(stop|stop (it|playing|playback)|close (it|the movie)|exit)$")
    private val BACK = Regex("(?i)^(go )?back$")
    private val PLAY = Regex("(?i)^(?:play|watch|put on|start)\\s+(?:the )?(?:(movie|film|show|series|tv show)\\s+)?(.+?)(?:\\s+\\(?((?:19|20)\\d{2})\\)?)?(?:\\s+(movie|film|show|series))?$")
    private val SE = Regex("(?i)\\bseason\\s+(\\d+)\\s*(?:,?\\s*episode\\s+(\\d+))?|\\bs(\\d+)\\s*e(\\d+)\\b")

    /** Returns null when the text needs the LLM (anything that isn't a clear, simple command). */
    fun parse(raw: String): TvIntent? {
        val t = raw.trim().trimEnd('.', '!', '?').replace(Regex("(?i)^(hey tv|ok|okay|please)[,\\s]+"), "").trim()
        if (t.isEmpty()) return null
        if (NEXT.containsMatchIn(t)) return TvIntent(Action.NEXT_SOURCE, reason = t)
        if (PAUSE.containsMatchIn(t)) return TvIntent(Action.PAUSE)
        if (RESUME.matches(t)) return TvIntent(Action.RESUME)
        if (STOP.matches(t)) return TvIntent(Action.STOP)
        if (BACK.matches(t)) return TvIntent(Action.BACK)
        val m = PLAY.matchEntire(t) ?: return null
        var title = m.groupValues[2].trim()
        var season: Int? = null
        var episode: Int? = null
        SE.find(title)?.let { se ->
            season = (se.groupValues[1].ifEmpty { se.groupValues[3] }).toIntOrNull()
            episode = (se.groupValues[2].ifEmpty { se.groupValues[4] }).toIntOrNull()
            title = title.removeRange(se.range).trim().trimEnd(',')
        }
        val kindWord = (m.groupValues[1] + " " + m.groupValues[4]).lowercase()
        val kind = when {
            season != null -> Kind.TV
            kindWord.contains("movie") || kindWord.contains("film") -> Kind.MOVIE
            kindWord.contains("show") || kindWord.contains("series") -> Kind.TV
            else -> null
        }
        // Vague requests ("play something funny", "the new spider-man one") go to the LLM.
        if (title.split(' ').any { it.lowercase() in VAGUE }) return null
        return TvIntent(Action.PLAY, title = title, year = m.groupValues[3].toIntOrNull(), kind = kind,
            season = season, episode = episode)
    }

    private val VAGUE = setOf("something", "anything", "new", "latest", "newest", "that", "one", "some")
}
