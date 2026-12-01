// LAN control server (NanoHTTPD) exposing the CinemaHQ driver two ways:
//   * MCP (Streamable HTTP, JSON responses, no SSE) at POST /mcp: initialize / tools/list / tools/call
//     -> claude mcp add --transport http heytv http://<phone>:8765/mcp --header "Authorization: Bearer <token>"
//   * Plain REST for scripts and the Fold remote: POST /command {"text": "..."}, GET /screen,
//     GET /status, GET /log, POST /config.
// Every route except GET /health needs "Authorization: Bearer <token>" (token shown in the app).

package dev.shirazi.heytv.server

import android.content.Context
import dev.shirazi.heytv.BuildConfig
import dev.shirazi.heytv.command.CommandRouter
import dev.shirazi.heytv.command.TvIntent
import dev.shirazi.heytv.util.HeyLog
import dev.shirazi.heytv.util.Prefs
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

class ControlServer(
    private val context: Context,
    private val prefs: Prefs,
    private val router: CommandRouter,
) : NanoHTTPD(prefs.serverPort) {

    private val driver get() = router.driver

    override fun start() {
        super.start(SOCKET_READ_TIMEOUT, true)
    }

    override fun serve(session: IHTTPSession): Response = try {
        route(session)
    } catch (e: Exception) {
        HeyLog.w("server error on ${session.uri}", e)
        json(Response.Status.INTERNAL_ERROR, JSONObject().put("error", e.message ?: e.javaClass.simpleName))
    }

    private fun route(s: IHTTPSession): Response {
        val path = s.uri.trimEnd('/')
        if (path == "/health") return json(Response.Status.OK, JSONObject().put("ok", true).put("version", BuildConfig.VERSION_NAME))
        val auth = s.headers["authorization"].orEmpty()
        if (auth != "Bearer ${prefs.serverToken}") {
            return json(Response.Status.UNAUTHORIZED, JSONObject().put("error", "missing or wrong bearer token"))
        }
        return when {
            path == "/mcp" && s.method == Method.POST -> mcp(readBody(s))
            path == "/mcp" -> json(Response.Status.METHOD_NOT_ALLOWED, JSONObject().put("error", "POST only (no SSE stream)"))
            path == "/command" && s.method == Method.POST -> {
                val text = JSONObject(readBody(s)).optString("text")
                val r = runBlocking { router.handleText(text) }
                json(Response.Status.OK, JSONObject().put("ok", r.ok).put("message", r.message)
                    .put("intent", r.intent?.toJson()))
            }
            path == "/parse" && s.method == Method.POST -> {
                val text = JSONObject(readBody(s)).optString("text")
                json(Response.Status.OK, runBlocking { router.parse(text) }.toJson())
            }
            path == "/screen" -> text(driver.screenSummary())
            path == "/status" -> json(Response.Status.OK, status())
            path == "/log" -> text(HeyLog.tail(200).joinToString("\n"))
            path == "/config" && s.method == Method.POST -> {
                val o = JSONObject(readBody(s))
                if (o.has("llm_api_key")) prefs.llmApiKey = o.getString("llm_api_key")
                if (o.has("llm_base_url")) prefs.llmBaseUrl = o.getString("llm_base_url")
                if (o.has("llm_model")) prefs.llmModel = o.getString("llm_model")
                if (o.has("profile_name")) prefs.profileName = o.getString("profile_name")
                HeyLog.i("config updated: ${o.keys().asSequence().toList()}")
                json(Response.Status.OK, JSONObject().put("ok", true))
            }
            else -> json(Response.Status.NOT_FOUND, JSONObject().put("error", "no route ${s.method} $path"))
        }
    }

    private fun status() = JSONObject().apply {
        put("screen", driver.detectScreen().name)
        put("current_title", driver.currentTitle)
        put("current_source", driver.currentSource?.let { JSONObject().put("label", it.label).put("quality", it.quality).put("format", it.format) })
        put("provider_scores", JSONObject(prefs.providerScores() as Map<*, *>))
        put("llm_configured", prefs.llmApiKey.isNotBlank())
    }

    // ------------------------------------------------------------------ MCP

    private fun mcp(body: String): Response {
        val req = JSONObject(body)
        val id = req.opt("id")
        val method = req.optString("method")
        if (id == null || id == JSONObject.NULL) {
            // Notification (e.g. notifications/initialized): acknowledge without a body.
            return newFixedLengthResponse(Response.Status.ACCEPTED, "application/json", "")
        }
        val result: Any = when (method) {
            "initialize" -> JSONObject()
                .put("protocolVersion", req.optJSONObject("params")?.optString("protocolVersion")?.ifBlank { null } ?: "2025-06-18")
                .put("capabilities", JSONObject().put("tools", JSONObject()))
                .put("serverInfo", JSONObject().put("name", "heytv-cinemahq").put("version", BuildConfig.VERSION_NAME))
                .put("instructions", "Drives the CinemaHQ app on this Android device. For a simple request use play_title " +
                    "(it searches, matches the title/year, opens sources and plays the most reliable one). Use next_source when the user " +
                    "complains about buffering/freezing. Use screen to see what is on screen.")
            "ping" -> JSONObject()
            "tools/list" -> JSONObject().put("tools", Tools.list())
            "tools/call" -> callTool(req.getJSONObject("params"))
            else -> return rpcError(id, -32601, "method not found: $method")
        }
        return json(Response.Status.OK, JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result))
    }

    private fun callTool(params: JSONObject): JSONObject {
        val name = params.getString("name")
        val a = params.optJSONObject("arguments") ?: JSONObject()
        HeyLog.i("tool $name $a")
        val (ok, payload) = runCatching {
            runBlocking {
                when (name) {
                    "command" -> router.handleText(a.getString("text")).let { it.ok to (it.message + "\n" + it.intent?.toJson()) }
                    "play_title" -> router.execute(TvIntent(
                        dev.shirazi.heytv.command.Action.PLAY,
                        title = a.getString("title"),
                        year = a.optInt("year").takeIf { it > 0 },
                        kind = router.kindOf(a.optString("kind")),
                        source = "mcp",
                    )).let { it.ok to it.message }
                    "search" -> router.locked {
                        val cards = driver.search(a.getString("query"), router.kindOf(a.optString("kind")))
                        true to JSONArray(cards.map { JSONObject().put("index", it.index).put("title", it.title).put("type", it.type).put("rating", it.rating) }).toString(2)
                    }
                    "open_result" -> router.locked {
                        val info = driver.openResult(a.getInt("index"))
                        true to "${info.title} — ${info.meta}"
                    }
                    "open_sources" -> router.locked { true to "${driver.openSources()} sources found" }
                    "list_sources" -> router.locked {
                        val rows = driver.listSources()
                        true to JSONArray(rows.map {
                            JSONObject().put("key", it.key).put("label", it.label).put("quality", it.quality)
                                .put("format", it.format).put("score", driver.sourceScore(it).toDouble())
                        }).toString(2)
                    }
                    "play_source" -> router.locked {
                        val key = a.getString("key")
                        val row = driver.listSources().firstOrNull { it.key == key } ?: error("no source with key $key")
                        driver.playSource(row); true to "playing ${row.label}"
                    }
                    "next_source" -> router.execute(TvIntent(dev.shirazi.heytv.command.Action.NEXT_SOURCE,
                        reason = a.optString("reason", "mcp"), source = "mcp")).let { it.ok to it.message }
                    "pause" -> router.locked { driver.pause(); true to "paused" }
                    "resume" -> router.locked { driver.resume(); true to "resumed" }
                    "back" -> router.locked { driver.back(); true to "back" }
                    "ensure_ready" -> router.locked { true to driver.ensureReady().name }
                    "screen" -> true to driver.screenSummary()
                    "detail" -> true to driver.detailInfo().toString()
                    "status" -> true to status().toString(2)
                    else -> false to "unknown tool $name"
                }
            }
        }.getOrElse { false to (it.message ?: it.javaClass.simpleName) }
        return JSONObject()
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", payload)))
            .put("isError", !ok)
    }

    private fun rpcError(id: Any, code: Int, msg: String) = json(Response.Status.OK,
        JSONObject().put("jsonrpc", "2.0").put("id", id).put("error", JSONObject().put("code", code).put("message", msg)))

    // ------------------------------------------------------------------ helpers

    /** Reads the body as UTF-8 (NanoHTTPD's parseBody defaults to ISO-8859-1). */
    private fun readBody(s: IHTTPSession): String {
        val len = s.headers["content-length"]?.toIntOrNull() ?: 0
        if (len <= 0) return "{}"
        val buf = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = s.inputStream.read(buf, read, len - read)
            if (n < 0) break
            read += n
        }
        return String(buf, 0, read, Charsets.UTF_8).ifBlank { "{}" }
    }

    private fun json(status: Response.Status, o: JSONObject): Response =
        newFixedLengthResponse(status, "application/json; charset=utf-8", o.toString())

    private fun text(t: String): Response =
        newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", t)
}
