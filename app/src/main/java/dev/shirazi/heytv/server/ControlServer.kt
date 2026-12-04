// LAN control server (NanoHTTPD) exposing the CinemaHQ driver two ways:
//   * MCP (Streamable HTTP, JSON responses, no SSE) at POST /mcp: initialize / tools/list / tools/call
//     -> claude mcp add --transport http heytv http://<phone>:8765/mcp --header "Authorization: Bearer <token>"
//   * Plain REST for scripts and the Fold remote: POST /command {"text": "..."}, GET /screen,
//     GET /status, GET /log, POST /config.
//   * GET/POST /memory (household notes, aliases, watched), GET /hints, GET /turns?n=50.
//   * POST /key {"key": up|down|left|right|select|back|home}: a remote's D-pad.
//   * Pairing (no token): POST /pair/request shows a 4-digit code on this screen, POST /pair/confirm
//     {"code"} returns the token. GET /health also says this device's name and role.
//   * Voice: POST /voice/start | /voice/stop | /voice/talk (capture without the wake word),
//     POST /voice/inject (16 kHz mono 16-bit WAV body, played through the live wake/VAD/STT path).
// Every route except GET /health needs "Authorization: Bearer <token>" (token shown in the app).

package dev.shirazi.heytv.server

import android.content.Context
import android.content.Intent
import dev.shirazi.heytv.audio.AudioConfig
import dev.shirazi.heytv.audio.WavCodec
import dev.shirazi.heytv.voice.Speaker
import dev.shirazi.heytv.voice.VoiceService
import dev.shirazi.heytv.voice.WakeTuning
import dev.shirazi.heytv.voice.WakeWordEngine
import dev.shirazi.heytv.BuildConfig
import dev.shirazi.heytv.command.CommandRouter
import dev.shirazi.heytv.command.TvIntent
import dev.shirazi.heytv.memory.Memory
import dev.shirazi.heytv.memory.TurnLog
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
        if (path == "/health") return json(Response.Status.OK, JSONObject().put("ok", true).put("version", BuildConfig.VERSION_NAME)
            .put("name", prefs.displayName).put("role", prefs.role.ifBlank { Prefs.ROLE_PLAYER }))
        // Pairing needs no token: the code shown on this device's screen is the proof.
        if (path == "/pair/request" && s.method == Method.POST) {
            val from = JSONObject(readBody(s)).optString("from").ifBlank { "a remote" }.take(40)
            val code = Pairing.newCode()
            HeyLog.i("pairing requested by $from")
            dev.shirazi.heytv.driver.CinemaAccessibilityService.instance?.showPairingCode(code, from)
                ?: HeyLog.w("pairing: accessibility service is off, code only in the log: $code")
            return json(Response.Status.OK, JSONObject().put("ok", true).put("name", prefs.displayName))
        }
        if (path == "/pair/confirm" && s.method == Method.POST) {
            val code = JSONObject(readBody(s)).optString("code")
            return when (Pairing.check(code)) {
                Pairing.Result.OK -> {
                    dev.shirazi.heytv.driver.CinemaAccessibilityService.instance?.hidePairingCode()
                    HeyLog.i("pairing: a remote paired")
                    json(Response.Status.OK, JSONObject().put("token", prefs.serverToken).put("name", prefs.displayName))
                }
                Pairing.Result.WRONG -> json(Response.Status.FORBIDDEN, JSONObject().put("error", "wrong code"))
                Pairing.Result.EXPIRED -> json(Response.Status.FORBIDDEN, JSONObject().put("error", "code expired or too many tries; ask for a new one"))
            }
        }
        val auth = s.headers["authorization"].orEmpty()
        if (auth != "Bearer ${prefs.serverToken}") {
            return json(Response.Status.UNAUTHORIZED, JSONObject().put("error", "missing or wrong bearer token"))
        }
        return when {
            path == "/mcp" && s.method == Method.POST -> mcp(readBody(s))
            path == "/mcp" -> json(Response.Status.METHOD_NOT_ALLOWED, JSONObject().put("error", "POST only (no SSE stream)"))
            path == "/command" && s.method == Method.POST -> {
                val o = JSONObject(readBody(s))
                // Typed/scripted commands get talk-back here unless "speak": false (a paired Remote
                // asks for that: it does the talking itself).
                val speaker = if (o.optBoolean("speak", true)) Speaker.get(context) else null
                val r = runBlocking {
                    o.optJSONObject("intent")?.let { i ->
                        val intent = TvIntent.fromJson(i, "remote")
                        val t0 = System.currentTimeMillis()
                        router.execute(intent).also { res ->
                            router.logTurn(o.optString("heard").ifBlank { null }, intent, null, res, System.currentTimeMillis() - t0)
                        }
                    } ?: router.handleText(o.optString("text")) { ack -> speaker?.say(ack) }
                }
                r.speech?.let { sp -> speaker?.say(sp) { if (r.expectReply && o.optBoolean("listen_reply", false)) VoiceService.talk(context) } }
                json(Response.Status.OK, JSONObject().put("ok", r.ok).put("message", r.message)
                    .put("speech", r.speech).put("expect_reply", r.expectReply)
                    .put("intent", r.intent?.toJson()))
            }
            // A remote tapped the mic again / said "cancel": stop the command in progress.
            path == "/cancel" && s.method == Method.POST -> json(Response.Status.OK, JSONObject().put("cancelled", router.cancel()))
            // Setup: makes the first own-ADB connection, so the TV's "Allow USB debugging?" prompt
            // shows up now (accept with "Always allow") instead of in the middle of a command.
            path == "/selfadb" -> json(Response.Status.OK, JSONObject().put("ok", dev.shirazi.heytv.util.SelfAdb.shell(context, "echo ok")?.trim() == "ok"))
            // Debug/recovery: a tap at x,y on the display apps are shown on (DeX desktop or default).
            path == "/tap" && s.method == Method.POST -> {
                val o = JSONObject(readBody(s))
                if (o.has("display")) dev.shirazi.heytv.util.Displays.gestureOverride = o.getInt("display")
                val ok = try { runBlocking { driver.tap(o.getDouble("x").toFloat(), o.getDouble("y").toFloat()) } }
                    finally { dev.shirazi.heytv.util.Displays.gestureOverride = null }
                json(Response.Status.OK, JSONObject().put("ok", ok))
            }
            path == "/key" && s.method == Method.POST -> {
                // Remote D-pad: up/down/left/right/select/back/home. Not queued behind commands.
                val key = JSONObject(readBody(s)).optString("key")
                val ok = dev.shirazi.heytv.driver.CinemaAccessibilityService.instance?.navKey(key) ?: false
                json(Response.Status.OK, JSONObject().put("ok", ok))
            }
            path == "/parse" && s.method == Method.POST -> {
                // The parsed intent (open/last show filled in) plus what to say while it runs.
                // A Remote calls this first, speaks "ack", then sends the intent to /command.
                val o = JSONObject(readBody(s))
                val intent = o.optJSONObject("intent")?.let { TvIntent.fromJson(it, "remote") }
                    ?: runBlocking { router.prepare(o.optString("text")) }
                json(Response.Status.OK, intent.toJson().put("intent", intent.toJson())
                    .put("ack", runBlocking { router.ack(intent) } ?: JSONObject.NULL))
            }
            path == "/voice/inject" && s.method == Method.POST -> {
                val wav = WavCodec.decodePcm16MonoWav(readBytes(s))
                require(wav.sampleRateHz == AudioConfig.SAMPLE_RATE_HZ) { "need 16 kHz WAV, got ${wav.sampleRateHz}" }
                if (VoiceService.instance == null) error("voice service is not running")
                VoiceService.inject(wav.samples)
                json(Response.Status.OK, JSONObject().put("ok", true).put("ms", wav.samples.size / 16))
            }
            path == "/voice/kwstest" && s.method == Method.POST -> {
                // Debug: run a fresh spotter over the clip (no live loop), playback/idle tuning.
                val wav = WavCodec.decodePcm16MonoWav(readBytes(s))
                val playback = s.parameters["playback"]?.firstOrNull() == "1"
                val eng = WakeWordEngine(context.assets, WakeTuning(prefs.wakeBoost, prefs.wakeThreshold, prefs.wakePlaybackBoost, prefs.wakeSoftThreshold))
                val hits = JSONArray()
                try {
                    var i = 0; var t = 0L
                    val pcm = wav.samples + ShortArray(8000)
                    while (i < pcm.size) {
                        val n = minOf(AudioConfig.CHUNK_SAMPLES, pcm.size - i)
                        val f = AudioConfig.pcmShortToFloat(pcm.copyOfRange(i, i + n))
                        eng.process(f, playback, t)?.let { hits.put("${it.keyword}@${t}ms") }
                        i += n; t += 32
                    }
                } finally { eng.release() }
                json(Response.Status.OK, JSONObject().put("hits", hits))
            }
            path == "/voice/lastinject" -> WavCodec.encodePcm16MonoWav(VoiceService.lastInjectPcm()).let {
                newFixedLengthResponse(Response.Status.OK, "audio/wav", java.io.ByteArrayInputStream(it), it.size.toLong())
            }
            path == "/voice/talk" && s.method == Method.POST -> { VoiceService.talk(context); json(Response.Status.OK, JSONObject().put("ok", true)) }
            path == "/voice/start" && s.method == Method.POST -> {
                context.startForegroundService(Intent(context, VoiceService::class.java).setAction(VoiceService.ACTION_START))
                json(Response.Status.OK, JSONObject().put("ok", true))
            }
            path == "/voice/stop" && s.method == Method.POST -> {
                context.stopService(Intent(context, VoiceService::class.java))
                json(Response.Status.OK, JSONObject().put("ok", true))
            }
            // Household memory: GET it; POST {"note"} / {"alias": {"said","meant"}} / {"forget"}.
            path == "/memory" && s.method == Method.GET -> json(Response.Status.OK, Memory.get(context).toJson())
            path == "/memory" && s.method == Method.POST -> {
                val o = JSONObject(readBody(s)); val m = Memory.get(context)
                o.optString("note").takeIf { it.isNotBlank() }?.let { m.addNote(it) }
                o.optJSONObject("alias")?.let { a -> m.addAlias(a.getString("said"), a.getString("meant")) }
                val forgot = o.optString("forget").takeIf { it.isNotBlank() }?.let { m.forget(it) } ?: 0
                json(Response.Status.OK, m.toJson().put("forgot", forgot))
            }
            // Words a Remote primes Whisper with (titles this house watches, alias targets).
            path == "/hints" -> json(Response.Status.OK, JSONObject().put("hints", JSONArray(Memory.get(context).hints())))
            path == "/turns" -> text(TurnLog.tail(context, s.parameters["n"]?.firstOrNull()?.toIntOrNull() ?: 50).joinToString(separator = "\n"))
            path == "/screen" -> text(driver.screenSummary())
            path == "/status" -> json(Response.Status.OK, status())
            path == "/log" -> text(HeyLog.tail(200).joinToString("\n"))
            path == "/config" && s.method == Method.POST -> {
                val o = JSONObject(readBody(s))
                if (o.has("llm_api_key")) prefs.llmApiKey = o.getString("llm_api_key")
                if (o.has("llm_base_url")) prefs.llmBaseUrl = o.getString("llm_base_url")
                if (o.has("llm_model")) prefs.llmModel = o.getString("llm_model")
                if (o.has("profile_name")) prefs.profileName = o.getString("profile_name")
                if (o.has("stt_base_url")) prefs.sttBaseUrl = o.getString("stt_base_url")
                if (o.has("stt_api_key")) prefs.sttApiKey = o.getString("stt_api_key")
                if (o.has("wake_threshold")) prefs.wakeThreshold = o.getDouble("wake_threshold").toFloat()
                if (o.has("wake_soft_threshold")) prefs.wakeSoftThreshold = o.getDouble("wake_soft_threshold").toFloat()
                if (o.has("wake_boost")) prefs.wakeBoost = o.getDouble("wake_boost").toFloat()
                if (o.has("wake_playback_boost")) prefs.wakePlaybackBoost = o.getDouble("wake_playback_boost").toFloat()
                if (o.has("duck_percent")) prefs.duckPercent = o.getInt("duck_percent")
                if (o.has("tts_base_url")) prefs.ttsBaseUrl = o.getString("tts_base_url")
                if (o.has("tts_profile_id")) prefs.ttsProfileId = o.getString("tts_profile_id")
                if (o.has("talk_back")) prefs.talkBack = o.getBoolean("talk_back")
                if (o.has("tmdb_key")) prefs.tmdbKey = o.getString("tmdb_key")
                if (o.has("favorite_teams")) prefs.favoriteTeams = o.getString("favorite_teams").split(',')
                HeyLog.i("config updated: ${o.keys().asSequence().toList()}")
                json(Response.Status.OK, JSONObject().put("ok", true))
            }
            else -> json(Response.Status.NOT_FOUND, JSONObject().put("error", "no route ${s.method} $path"))
        }
    }

    private fun status() = JSONObject().apply {
        put("name", prefs.displayName)
        put("screen", driver.detectScreen().name)
        put("current_show", driver.currentShow)
        put("current_season", driver.currentSeason)
        put("current_episode", driver.currentEpisode)
        put("current_title", driver.currentTitle)
        put("current_source", driver.currentSource?.let { JSONObject().put("label", it.label).put("quality", it.quality).put("format", it.format) })
        put("provider_scores", JSONObject(prefs.providerScores() as Map<*, *>))
        put("llm_configured", prefs.llmApiKey.isNotBlank())
        put("tmdb_configured", prefs.tmdbKey.isNotBlank())
        put("voice", JSONObject().put("state", VoiceService.state).put("last_heard", VoiceService.lastHeard)
            .put("last_result", VoiceService.lastResult).put("stt", prefs.sttBaseUrl)
            .put("wake_threshold", prefs.wakeThreshold.toDouble()).put("wake_playback_boost", prefs.wakePlaybackBoost.toDouble())
            .put("wake_boost", prefs.wakeBoost.toDouble()).put("wake_soft_threshold", prefs.wakeSoftThreshold.toDouble())
            .put("duck_percent", prefs.duckPercent)
            .put("talk_back", prefs.talkBack).put("tts", prefs.ttsBaseUrl).put("speaking", Speaker.speaking)
            .put("last_spoken", Speaker.lastSpoken)
            .put("frames", VoiceService.frames).put("playback_flips", VoiceService.playbackFlips).put("peak_vad", VoiceService.takePeakVad().toDouble())
            .put("inject_pending", VoiceService.injectPending()))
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
                        season = a.optInt("season").takeIf { it > 0 },
                        episode = a.optInt("episode").takeIf { it > 0 },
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
                    "next_episode" -> router.execute(TvIntent(dev.shirazi.heytv.command.Action.NEXT_EPISODE, source = "mcp"))
                        .let { it.ok to it.message }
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

    private fun readBytes(s: IHTTPSession): ByteArray {
        val len = s.headers["content-length"]?.toIntOrNull() ?: 0
        val buf = ByteArray(len.coerceAtLeast(0))
        var read = 0
        while (read < len) {
            val n = s.inputStream.read(buf, read, len - read)
            if (n < 0) break
            read += n
        }
        return buf.copyOf(read)
    }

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
