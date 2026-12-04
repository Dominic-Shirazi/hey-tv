// TMDB (themoviedb.org) title lookup: turns what Bonsai2 understood into a real title with its
// year and whether it's a movie or a show, including things newer than Bonsai2 knows about.
// Needs a free TMDB key (Prefs.tmdbKey): either the long "API Read Access Token" (sent as a
// Bearer token) or the short v3 "API Key". Without one, this does nothing.

package dev.shirazi.heytv.memory

import dev.shirazi.heytv.util.HeyLog
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/** [ambiguous]: several titles share this name (Iron Man 2008 / 1951), so the year matters. */
data class TitleHit(val title: String, val year: Int?, val kind: String, val popularity: Double, val ambiguous: Boolean = false)

class Tmdb(private val key: String) {
    val enabled get() = key.isNotBlank()

    fun search(query: String): List<TitleHit> {
        if (!enabled || query.isBlank()) return emptyList()
        val q = URLEncoder.encode(query, "UTF-8")
        val bearer = key.length > 40
        val url = "https://api.themoviedb.org/3/search/multi?query=$q&include_adult=false&language=en-US&page=1" +
            if (bearer) "" else "&api_key=$key"
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 3000; conn.readTimeout = 5000
            if (bearer) conn.setRequestProperty("Authorization", "Bearer $key")
            conn.setRequestProperty("Accept", "application/json")
            if (conn.responseCode !in 200..299) { HeyLog.w("tmdb: HTTP ${conn.responseCode}"); return emptyList() }
            val arr = JSONObject(conn.inputStream.bufferedReader().readText()).optJSONArray("results") ?: return emptyList()
            (0 until arr.length()).map { arr.getJSONObject(it) }.mapNotNull { o ->
                when (o.optString("media_type")) {
                    "movie" -> TitleHit(o.optString("title"), o.optString("release_date").take(4).toIntOrNull(), "movie", o.optDouble("popularity", 0.0))
                    "tv" -> TitleHit(o.optString("name"), o.optString("first_air_date").take(4).toIntOrNull(), "tv", o.optDouble("popularity", 0.0))
                    else -> null
                }
            }
        } catch (e: Exception) {
            HeyLog.w("tmdb: lookup failed", e); emptyList()
        } finally { conn.disconnect() }
    }

    /**
     * The best hit for [title]: same name first (then most popular among those), honouring a
     * [year] the person asked for. Null when nothing is close enough to trust.
     */
    fun resolve(title: String, year: Int?, kind: String?): TitleHit? {
        val hits = search(title).filter { kind == null || it.kind == kind }
        if (hits.isEmpty()) return null
        val n = norm(title)
        val same = hits.filter { norm(it.title) == n }
        // A partial match only counts when it covers most of the title ("oh" is not "Oh Yeah! Cartoons").
        fun close(a: String, b: String) = (a.startsWith(b) || b.startsWith(a)) && minOf(a.length, b.length) >= 4 &&
            minOf(a.length, b.length).toDouble() / maxOf(a.length, b.length) >= 0.6
        val pool = same.ifEmpty { hits.filter { close(norm(it.title), n) } }
        if (pool.isEmpty()) return null
        val pick = if (year != null) pool.minByOrNull { kotlin.math.abs((it.year ?: 0) - year) } else pool.maxByOrNull { it.popularity }
        HeyLog.i("tmdb: \"$title\"${year?.let { " ($it)" } ?: ""} -> ${pick?.title} (${pick?.year}, ${pick?.kind}) of ${hits.size} hits")
        return pick?.copy(ambiguous = pool.size > 1)
    }

    private fun norm(s: String) = s.lowercase(Locale.US).replace("&", "and").replace(Regex("[^a-z0-9 ]"), "").replace(Regex("\\s+"), " ").trim()
        .removePrefix("the ")
}
