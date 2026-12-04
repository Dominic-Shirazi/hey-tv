// "Is the game actually on?" before hunting for a stream. Uses ESPN's public site API (no key):
//   teams:    site.api.espn.com/apis/site/v2/sports/{sport}/{league}/teams?limit=1000
//   schedule: site.api.espn.com/apis/site/v2/sports/{sport}/{league}/teams/{id}/schedule
// A spoken team ("the ducks") can match several teams (Oregon Ducks in college football and
// basketball, Anaheim Ducks in the NHL). The one with a game on now wins, then today, then the
// family favourites (Prefs.favoriteTeams, default Oregon Ducks). Times are in the home time zone
// (Pacific by default), which is what "is it today?" means to the people asking.

package dev.shirazi.heytv.sports

import dev.shirazi.heytv.util.HeyLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

data class League(val path: String, val name: String)

data class Team(val league: League, val id: String, val displayName: String, val location: String, val nickname: String, val abbrev: String) {
    /** What people call them out loud: "the Ducks". */
    val spoken get() = nickname.ifBlank { displayName }
}

data class Game(
    val league: League,
    val start: Instant,
    /** ESPN state: "pre", "in", "post". */
    val state: String,
    val detail: String,
    val team: Team,
    val opponent: String,
    val opponentShort: String,
    val home: Boolean,
    val myScore: String?,
    val theirScore: String?,
    val won: Boolean?,
)

sealed class Verdict {
    abstract val team: Team?
    /** On now, or starting within [SOON_MIN] minutes: go find the stream. */
    data class On(val game: Game, override val team: Team) : Verdict()
    /** Later today. */
    data class Later(val game: Game, override val team: Team) : Verdict()
    /** No game today: what happened last and what's next. */
    data class NotToday(override val team: Team, val last: Game?, val next: Game?, val leagues: Int = 1) : Verdict()
    data class NoTeam(val query: String) : Verdict() { override val team: Team? = null }
}

const val SOON_MIN = 30L

class Schedule(private val cacheDir: File, private val zone: ZoneId, private val favorites: List<String>) {

    fun check(query: String): Verdict {
        val teams = findTeams(query)
        HeyLog.i("sports: \"$query\" -> ${teams.joinToString { "${it.displayName} (${it.league.name})" }}")
        if (teams.isEmpty()) return Verdict.NoTeam(query)
        val now = Instant.now()
        val today = LocalDate.now(zone)
        val withGames = teams.map { t -> t to runCatching { games(t) }.onFailure { HeyLog.w("sports: schedule for ${t.displayName} failed", it) }.getOrDefault(emptyList()) }

        fun fav(t: Team) = favorites.any { it.equals(t.displayName, true) }
        // Ties: favourites, then pro leagues (Seattle Seahawks over UNC Wilmington's), then soonest.
        fun pro(t: Team) = t.league.path in PRO
        val order = compareByDescending<Pair<Team, Game>> { fav(it.first) }.thenByDescending { pro(it.first) }

        // On now (or about to start).
        withGames.flatMap { (t, gs) -> gs.filter { g -> g.state == "in" || (g.state == "pre" && Duration.between(now, g.start).toMinutes() in -180..SOON_MIN) }.map { t to it } }
            .sortedWith(order.thenBy { it.second.start }).firstOrNull()?.let { return Verdict.On(it.second, it.first) }
        // Later today.
        withGames.flatMap { (t, gs) -> gs.filter { g -> g.state == "pre" && g.start.atZone(zone).toLocalDate() == today }.map { t to it } }
            .sortedWith(order.thenBy { it.second.start }).firstOrNull()?.let { return Verdict.Later(it.second, it.first) }
        // Not today: favourite first, else whichever team plays soonest.
        val pick = withGames.sortedWith(compareByDescending<Pair<Team, List<Game>>> { fav(it.first) }
            .thenByDescending { pro(it.first) }
            .thenBy { (_, gs) -> gs.filter { it.state == "pre" && it.start.isAfter(now) }.minOfOrNull { it.start } ?: Instant.MAX }).first()
        val last = pick.second.filter { it.state == "post" }.maxByOrNull { it.start }
        val next = pick.second.filter { it.state == "pre" && it.start.isAfter(now) }.minByOrNull { it.start }
        return Verdict.NotToday(pick.first, last, next, teams.map { it.league }.distinct().size)
    }

    // ------------------------------------------------------------------ wording

    fun say(v: Verdict): String = when (v) {
        is Verdict.On -> if (v.game.state == "in") "The ${v.team.spoken} are playing ${opp(v.game)} right now. Putting it on."
            else "The ${v.team.spoken} play ${opp(v.game)} at ${time(v.game.start)}. Putting it on."
        is Verdict.Later -> {
            val mins = Duration.between(Instant.now(), v.game.start).toMinutes()
            val inWords = if (mins >= 90) "about ${(mins + 30) / 60} hours from now" else "in about $mins minutes"
            "The ${v.team.spoken} play ${opp(v.game)} today at ${time(v.game.start)}, $inWords."
        }
        is Verdict.NotToday -> buildString {
            val endedToday = v.last?.let { it.start.atZone(zone).toLocalDate() == LocalDate.now(zone) } == true
            append(if (endedToday) "Today's ${v.team.spoken} game is over." else "No ${v.team.spoken} game today.")
            v.last?.takeIf { Duration.between(it.start, Instant.now()).toDays() <= 7 }?.let { g ->
                val tie = g.myScore != null && g.myScore == g.theirScore
                val res = when { tie -> "tied"; g.won == true -> "beat"; g.won == false -> "lost to"; else -> "played" }
                val score = if (g.myScore != null && g.theirScore != null && (g.won != null || tie)) {
                    // Winner's score first: "beat UCLA 78 to 70", "lost to UCLA 78 to 70".
                    val (a, b) = if (g.won != false) g.myScore to g.theirScore else g.theirScore to g.myScore
                    " $a to $b"
                } else ""
                append(" They $res ${opp(g)}$score${if (endedToday && g == v.last) "" else " " + day(g.start)}.")
            }
            val lg = if (v.leagues > 1) " in ${v.team.league.name}" else ""
            v.next?.let { g -> append(" Next is ${opp(g)}$lg, ${day(g.start)} at ${time(g.start)}.") }
                ?: append(" I don't see another game on their schedule yet.")
        }
        is Verdict.NoTeam -> "I couldn't find a team called ${v.query}."
    }

    /** "the Jazz" for pro teams, "UCLA" for colleges. */
    private fun opp(g: Game): String = if (g.league.path in PRO) "the ${g.opponentShort}" else g.opponentShort

    private fun time(i: Instant): String {
        val t = i.atZone(zone)
        return if (t.minute == 0) DateTimeFormatter.ofPattern("h a", Locale.US).format(t)
        else DateTimeFormatter.ofPattern("h:mm a", Locale.US).format(t)
    }

    private fun day(i: Instant): String {
        val d = i.atZone(zone).toLocalDate()
        val today = LocalDate.now(zone)
        val diff = ChronoUnit.DAYS.between(today, d)
        return when {
            diff == 0L -> "today"
            diff == 1L -> "tomorrow"
            diff == -1L -> "yesterday"
            diff in 2..6 -> d.dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, Locale.US)
            diff in -6..-2 -> "on " + d.dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, Locale.US)
            else -> "on " + DateTimeFormatter.ofPattern("MMMM d", Locale.US).format(d)
        }
    }

    // ------------------------------------------------------------------ ESPN

    fun findTeams(query: String): List<Team> {
        val q = norm(query)
        if (q.isBlank()) return emptyList()
        val scored = LEAGUES.flatMap { lg -> runCatching { teams(lg) }.onFailure { HeyLog.w("sports: teams for ${lg.name} failed", it) }.getOrDefault(emptyList()) }
            .mapNotNull { t ->
                val names = listOf(t.displayName, "${t.location} ${t.nickname}", t.nickname, t.location, t.abbrev).map { norm(it) }
                val s = when {
                    q == names[0] || q == names[1] -> 4
                    q == names[2] || (names[2] != names[3] && names[2].endsWith(" $q")) -> 3   // "ducks", "blazers" (Trail Blazers)
                    q == names[3] || q == names[4] -> 2     // "oregon", "ore"
                    names[0].split(' ').containsAll(q.split(' ')) -> 1
                    else -> 0
                }
                if (s > 0) t to s else null
            }
        val best = scored.maxOfOrNull { it.second } ?: return emptyList()
        return scored.filter { it.second == best }.map { it.first }
    }

    private fun teams(lg: League): List<Team> {
        val f = File(cacheDir, "espn_teams_${lg.path.replace('/', '_')}.json")
        val text = if (f.isFile && System.currentTimeMillis() - f.lastModified() < 7 * 86_400_000L) f.readText()
            else get("$BASE/${lg.path}/teams?limit=1000").also { runCatching { f.writeText(it) } }
        val arr = JSONObject(text).getJSONArray("sports").getJSONObject(0).getJSONArray("leagues").getJSONObject(0).getJSONArray("teams")
        return (0 until arr.length()).map { arr.getJSONObject(it).getJSONObject("team") }.map { t ->
            Team(lg, t.getString("id"), t.optString("displayName"), t.optString("location"), t.optString("name"), t.optString("abbreviation"))
        }
    }

    private fun games(t: Team): List<Game> {
        val urls = mutableListOf("$BASE/${t.league.path}/teams/${t.id}/schedule")
        if (t.league.path.startsWith("football/")) urls += "${urls[0]}?seasontype=3" // bowls / playoffs
        return urls.flatMap { u -> runCatching { parseEvents(t, JSONObject(get(u)).optJSONArray("events") ?: JSONArray()) }.getOrDefault(emptyList()) }
            .distinctBy { it.start to it.opponent }
    }

    private fun parseEvents(t: Team, ev: JSONArray): List<Game> = (0 until ev.length()).mapNotNull { i ->
        val e = ev.getJSONObject(i)
        val c = e.getJSONArray("competitions").getJSONObject(0)
        val st = c.optJSONObject("status")?.optJSONObject("type") ?: JSONObject()
        val comps = c.getJSONArray("competitors")
        val me = (0 until comps.length()).map { comps.getJSONObject(it) }.firstOrNull { it.optJSONObject("team")?.optString("id") == t.id } ?: return@mapNotNull null
        val them = (0 until comps.length()).map { comps.getJSONObject(it) }.firstOrNull { it !== me } ?: return@mapNotNull null
        fun score(o: JSONObject): String? = when (val s = o.opt("score")) {
            is JSONObject -> s.optString("displayValue").ifBlank { null }
            is String -> s.ifBlank { null }
            else -> null
        }
        val tt = them.optJSONObject("team") ?: JSONObject()
        Game(
            league = t.league,
            start = Instant.parse(e.getString("date").let { if (it.length == 17) it.replace("Z", ":00Z") else it }),
            state = st.optString("state"),
            detail = st.optString("shortDetail"),
            team = t,
            opponent = tt.optString("displayName"),
            opponentShort = tt.optString("shortDisplayName").ifBlank { tt.optString("displayName") },
            home = me.optString("homeAway") == "home",
            myScore = score(me), theirScore = score(them),
            won = if (me.has("winner")) me.optBoolean("winner") else null,
        )
    }

    private fun get(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 4000
            conn.readTimeout = 8000
            conn.setRequestProperty("User-Agent", "HeyTV/1.0")
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode} for $url")
            return conn.inputStream.bufferedReader().readText()
        } finally {
            conn.disconnect()
        }
    }

    private fun norm(s: String) = s.lowercase(Locale.US).replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\b(the|game|match)\\b"), " ")
        .replace(Regex("\\s+"), " ").trim()

    companion object {
        private val PRO = setOf("football/nfl", "basketball/nba", "basketball/wnba", "hockey/nhl", "baseball/mlb", "soccer/usa.1", "soccer/eng.1")
        private const val BASE = "https://site.api.espn.com/apis/site/v2/sports"
        val LEAGUES = listOf(
            League("football/nfl", "NFL"),
            League("football/college-football", "college football"),
            League("basketball/nba", "NBA"),
            League("basketball/wnba", "WNBA"),
            League("basketball/mens-college-basketball", "men's college basketball"),
            League("basketball/womens-college-basketball", "women's college basketball"),
            League("hockey/nhl", "NHL"),
            League("baseball/mlb", "MLB"),
            League("soccer/usa.1", "MLS"),
            League("soccer/eng.1", "Premier League"),
        )
    }
}
