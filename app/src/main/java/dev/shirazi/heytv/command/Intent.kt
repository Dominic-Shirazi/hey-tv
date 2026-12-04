// The structured command every input path (voice, Fold remote, MCP, typed) is reduced to, plus the
// fast regex parser that handles the common phrasings without an LLM round-trip.

package dev.shirazi.heytv.command

import dev.shirazi.heytv.driver.Kind
import org.json.JSONObject

enum class Action {
    PLAY, PAUSE, RESUME, NEXT_SOURCE, NEXT_EPISODE, STOP, BACK,
    /** A live channel app (title = channel, e.g. "Al Jazeera"). */
    CHANNEL,
    /** Put a team's game on (title = team as said). Checks the schedule first. */
    GAME,
    /** Only asks when a team plays (title = team). */
    SCHEDULE,
    /** YouTube: title = what to search for; reason "play" plays the top result, else just shows results. */
    YOUTUBE,
    /** Music through YouTube: title = artist / song / genre. reason "song" = one specific song. */
    MUSIC,
    /** "cancel" / "never mind": do nothing. */
    CANCEL,
    /** "remember that ..." (reason = the fact) — household memory. */
    REMEMBER,
    /** "forget ..." (reason = what). */
    FORGET,
    UNKNOWN,
}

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
    private val STOP = Regex("(?i)^(stop|stop (it|this|that|playing|playback|the movie|the show)|close (it|this|that|the movie|the show|the app)|exit|turn (it|this) off|shut (it|this) off)$")
    private val CANCEL = Regex("(?i)^(cancel|never ?mind|forget it|nothing|no thanks|nope)$")
    private val BACK = Regex("(?i)^(go )?back$")
    private val PLAY = Regex("(?i)^(?:play|watch|put on|start)\\s+(?:the )?(?:(movie|film|show|series|tv show)\\s+)?(.+?)(?:\\s+\\(?((?:19|20)\\d{2})\\)?)?(?:\\s+(movie|film|show|series))?$")
    private val SE = Regex("(?i),?\\s*\\bseason\\s+(\\d+)\\s*(?:,?\\s*(?:and\\s+)?episode\\s+(\\d+))?|\\bs(\\d+)\\s*e(\\d+)\\b")
    private val NEXT_EP = Regex("(?i)^(play |put on |go to |skip to |start )?(the )?next episode( please)?$")
    // A bare follow-up to "which season and episode?": "season 2 episode 3", "season 2", "S2E3", "episode 4".
    private val SE_ONLY = Regex("(?i)^(?:play |put on |watch )?(?:season\\s+(\\d+)(?:\\s*,?\\s*(?:and\\s+)?episode\\s+(\\d+))?|s(\\d+)\\s*e(\\d+)|episode\\s+(\\d+))$")
    // "al jazeera", "put on aljazeera", "play al jazira live" (Whisper spells it several ways).
    private val CHANNEL_AJ = Regex("(?i)^(?:(?:put|turn|switch) (?:on|to) |play |watch |go to |open )?(?:the )?al[\\s-]?ja[sz]ee?i?ra(?: english)?(?: live| news| channel)?$")
    // "put on the ducks game", "the blazers game", "is the ducks game on", "find the seahawks match"
    private val GAME = Regex("(?i)^(?:(?:can you )?(?:put|turn)(?: on)? |play |watch |find |show me |is |where'?s |get )?(?:the )?(.+?) (?:game|match)(?: on| today| tonight)?$")
    // "when do the ducks play", "when's the ducks game", "what time do the blazers play"
    private val WHEN = Regex("(?i)^(?:when|what time)(?:'s| is| does| do| are)? (?:the )?(.+?)(?: game)?(?: play(?:ing)?)?(?: next| today| tonight)?$")
    // "search youtube for cat videos", "youtube cat videos", "look up cat videos on youtube"
    private val YT_SEARCH = Regex("(?i)^(?:(?:search|look up|find)(?: on)? youtube(?: for)?|youtube) (.+)$|^(?:search(?: for)?|look up|find) (.+?) on youtube$")
    // "play cat videos on youtube", "put on lofi beats on youtube"
    private val YT_PLAY = Regex("(?i)^(?:play|put on|watch|show me) (.+?) (?:on|from) youtube$")
    // "play some jazz music", "put on music", "play music by fleetwood mac", "play some fleetwood mac songs"
    private val MUSIC1 = Regex("(?i)^(?:play|put on) (?:me )?(?:some )?(?:(.+?) )?(?:music|songs|tunes)(?: by (.+))?$")
    // "play the song dreams by fleetwood mac", "play dreams by fleetwood mac"
    private val SONG = Regex("(?i)^(?:play|put on) (?:the )?(?:song )?(.+?) by (.+)$")
    private val REMEMBER_RE = Regex("(?i)^(?:please )?(?:remember|note|keep in mind)(?: that)?[,:]? (.+)$")
    private val FORGET_RE = Regex("(?i)^(?:please )?forget(?: about| that)? (.+)$")
    private val NUMS = listOf("one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve",
        "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen", "twenty")
    private val NUM_WORD = Regex("(?i)\\b(season|episode)\\s+(" + NUMS.joinToString("|") + ")\\b")

    /** Returns null when the text needs the LLM (anything that isn't a clear, simple command). */
    fun parse(raw: String): TvIntent? {
        val t = raw.trim().trimEnd('.', '!', '?').replace(Regex("(?i)^(hey tv|ok|okay|please)[,\\s]+"), "").trim()
            // Whisper sometimes spells numbers out: "season two, episode three".
            .replace(NUM_WORD) { m -> m.groupValues[1] + " " + (NUMS.indexOf(m.groupValues[2].lowercase()) + 1) }
        if (t.isEmpty()) return null
        if (NEXT_EP.matches(t)) return TvIntent(Action.NEXT_EPISODE)
        REMEMBER_RE.matchEntire(t)?.let { return TvIntent(Action.REMEMBER, reason = it.groupValues[1].trim()) }
        FORGET_RE.matchEntire(t)?.let { return TvIntent(Action.FORGET, reason = it.groupValues[1].trim()) }
        if (CHANNEL_AJ.matches(t)) return TvIntent(Action.CHANNEL, title = "Al Jazeera")
        YT_PLAY.matchEntire(t)?.let { return TvIntent(Action.YOUTUBE, title = it.groupValues[1].trim(), reason = "play") }
        YT_SEARCH.matchEntire(t)?.let { m -> return TvIntent(Action.YOUTUBE, title = m.groupValues[1].ifEmpty { m.groupValues[2] }.trim(), reason = "search") }
        MUSIC1.matchEntire(t)?.let { m ->
            val q = listOf(m.groupValues[1], m.groupValues[2]).map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
            return TvIntent(Action.MUSIC, title = q.ifEmpty { "music" })
        }
        SONG.matchEntire(t)?.let { m -> return TvIntent(Action.MUSIC, title = "${m.groupValues[1].trim()} by ${m.groupValues[2].trim()}", reason = "song") }
        if (t.startsWith("when", true) || t.startsWith("what time", true)) WHEN.matchEntire(t)?.let { return TvIntent(Action.SCHEDULE, title = it.groupValues[1].trim()) }
        GAME.matchEntire(t)?.let { m -> m.groupValues[1].trim().takeIf { it.isNotBlank() && !it.contains(Regex("(?i)\\b(next|another|new)\\b")) }?.let { return TvIntent(Action.GAME, title = it) } }
        SE_ONLY.matchEntire(t)?.let { m ->
            val g = m.groupValues
            // No title: the router fills in the show that's open / was last played.
            return TvIntent(Action.PLAY, kind = Kind.TV,
                season = g[1].ifEmpty { g[3] }.toIntOrNull(),
                episode = g[2].ifEmpty { g[4] }.ifEmpty { g[5] }.toIntOrNull())
        }
        if (NEXT.containsMatchIn(t)) return TvIntent(Action.NEXT_SOURCE, reason = t)
        if (PAUSE.containsMatchIn(t)) return TvIntent(Action.PAUSE)
        if (RESUME.matches(t)) return TvIntent(Action.RESUME)
        if (STOP.matches(t)) return TvIntent(Action.STOP)
        if (CANCEL.matches(t)) return TvIntent(Action.CANCEL)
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
