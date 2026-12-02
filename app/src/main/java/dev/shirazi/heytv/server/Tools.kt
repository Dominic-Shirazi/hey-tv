// MCP tool definitions (names, descriptions, JSON input schemas) served by ControlServer.

package dev.shirazi.heytv.server

import org.json.JSONArray
import org.json.JSONObject

object Tools {
    private fun tool(name: String, description: String, props: JSONObject = JSONObject(), required: List<String> = emptyList()) =
        JSONObject()
            .put("name", name)
            .put("description", description)
            .put("inputSchema", JSONObject().put("type", "object").put("properties", props).put("required", JSONArray(required)))

    private fun str(d: String) = JSONObject().put("type", "string").put("description", d)
    private fun int(d: String) = JSONObject().put("type", "integer").put("description", d)
    private fun kind() = JSONObject().put("type", "string").put("enum", JSONArray(listOf("movie", "tv")))
        .put("description", "Restrict to movies or TV shows")

    fun list(): JSONArray = JSONArray(listOf(
        tool("play_title", "Search CinemaHQ, open the matching title (year-aware), wait for sources and play the most reliable one. One call does the whole flow.",
            JSONObject().put("title", str("Official title, e.g. 'Iron Man'")).put("year", int("Release year to disambiguate, e.g. 2008")).put("kind", kind())
                .put("season", int("TV: season number")).put("episode", int("TV: episode number (default 1)")),
            listOf("title")),
        tool("command", "Run a free-form spoken command exactly as the voice path would (e.g. 'play iron man', 'it keeps buffering', 'pause').",
            JSONObject().put("text", str("The command text")), listOf("text")),
        tool("next_source", "The current stream is bad (buffering/freezing). Penalise its provider, go back to the sources list and play the next best source.",
            JSONObject().put("reason", str("What the user said was wrong"))),
        tool("next_episode", "Play the episode after the one last started (rolls over to the next season)."),
        tool("pause", "Pause playback."),
        tool("resume", "Resume playback."),
        tool("search", "Open CinemaHQ search and list the results (index, title, type, rating).",
            JSONObject().put("query", str("Search text")).put("kind", kind()), listOf("query")),
        tool("open_result", "Open a search result's detail page by index (from search).",
            JSONObject().put("index", int("Result index")), listOf("index")),
        tool("open_sources", "On a detail page: tap Watch and wait for providers to load."),
        tool("list_sources", "List sources on the sources screen with keys, quality, format and reliability score."),
        tool("play_source", "Play a specific source by key (from list_sources).",
            JSONObject().put("key", str("Source key like '0:2'")), listOf("key")),
        tool("back", "Press Back."),
        tool("ensure_ready", "Launch CinemaHQ if needed and clear profile/update/notice popups."),
        tool("screen", "Compact dump of what is on screen right now (texts, descriptions, bounds, flags)."),
        tool("status", "Current screen, title, source, and learned provider reliability scores."),
    ))
}
