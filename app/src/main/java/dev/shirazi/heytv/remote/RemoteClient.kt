// A Remote's link to one Player: pairing (the Player shows a 4-digit code on its screen, the user
// types it here, the Player hands back its control token) and commands. A command is parsed on
// the Player first (POST /parse returns the intent plus the acknowledgement to say), so the
// Remote can speak "Finding Iron Man." right away, then runs it (POST /command with the intent).
// The Remote does the talking: the Player is asked to stay quiet.

package dev.shirazi.heytv.remote

import dev.shirazi.heytv.command.CommandResult
import dev.shirazi.heytv.command.CommandSink
import dev.shirazi.heytv.command.TvIntent
import dev.shirazi.heytv.util.HeyLog
import dev.shirazi.heytv.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class Target(val name: String, val host: String, val port: Int, val token: String) {
    val key get() = "$host:$port"
    val base get() = "http://${if (host.contains(':')) "[$host]" else host}:$port"

    fun toJson(): JSONObject = JSONObject().put("name", name).put("host", host).put("port", port).put("token", token)

    companion object {
        fun fromJson(o: JSONObject) = Target(o.getString("name"), o.getString("host"), o.optInt("port", 8765), o.getString("token"))
    }
}

/** The paired Players a Remote knows about, and which one it controls. */
object Targets {
    fun all(prefs: Prefs): List<Target> = runCatching {
        val a = JSONArray(prefs.targetsJson)
        (0 until a.length()).map { Target.fromJson(a.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    fun save(prefs: Prefs, list: List<Target>) {
        prefs.targetsJson = JSONArray(list.map { it.toJson() }).toString()
    }

    /** Adds or replaces (same host:port, or same name on a new address) and selects it. */
    fun upsert(prefs: Prefs, t: Target) {
        save(prefs, all(prefs).filterNot { it.key == t.key || it.name == t.name } + t)
        prefs.selectedTarget = t.key
    }

    fun remove(prefs: Prefs, key: String) {
        save(prefs, all(prefs).filterNot { it.key == key })
        if (prefs.selectedTarget == key) prefs.selectedTarget = all(prefs).firstOrNull()?.key.orEmpty()
    }

    fun selected(prefs: Prefs): Target? = all(prefs).let { l -> l.firstOrNull { it.key == prefs.selectedTarget } ?: l.firstOrNull() }
}

class RemoteClient(val target: Target) : CommandSink {

    override suspend fun handleText(text: String, ack: ((String) -> Unit)?): CommandResult = withContext(Dispatchers.IO) {
        HeyLog.i("remote -> ${target.name}: \"$text\"")
        val parsed = runCatching { post(target, "/parse", JSONObject().put("text", text), 25_000) }
            .getOrElse { return@withContext unreachable(it) }
        parsed.optString("ack").takeIf { it.isNotBlank() }?.let { ack?.invoke(it) }
        run(parsed, heard = text)
    }

    /** Runs an intent the Remote built itself (quick buttons, "send to TV"). */
    suspend fun execute(intent: TvIntent, ack: ((String) -> Unit)? = null): CommandResult = withContext(Dispatchers.IO) {
        HeyLog.i("remote -> ${target.name}: ${intent.toJson()}")
        val o = runCatching { post(target, "/parse", JSONObject().put("intent", intent.toJson()), 10_000) }
            .getOrElse { return@withContext unreachable(it) }
        o.optString("ack").takeIf { it.isNotBlank() }?.let { ack?.invoke(it) }
        run(o)
    }

    private fun run(parsed: JSONObject, heard: String? = null): CommandResult {
        val intent = parsed.optJSONObject("intent")
        val r = runCatching {
            post(target, "/command", JSONObject().put("intent", intent).put("speak", false).put("heard", heard), 150_000)
        }.getOrElse { return unreachable(it) }
        return CommandResult(
            ok = r.optBoolean("ok"),
            message = r.optString("message"),
            intent = intent?.let { TvIntent.fromJson(it, "remote") },
            speech = r.optString("speech").takeIf { it.isNotBlank() && it != "null" },
            expectReply = r.optBoolean("expect_reply"),
        )
    }

    fun status(): JSONObject = get(target, "/status", 4000)

    /** Whisper hint words from this Player's household memory. */
    fun hints(): List<String> = runCatching {
        val a = get(target, "/hints", 4000).getJSONArray("hints"); (0 until a.length()).map { a.getString(it) }
    }.getOrDefault(emptyList())

    /** Stops whatever the Player is in the middle of. */
    fun cancel(): Boolean = runCatching { post(target, "/cancel", JSONObject(), 4000).optBoolean("cancelled") }.getOrDefault(false)

    /** D-pad press: up/down/left/right/select/back/home. */
    fun key(k: String): Boolean = runCatching { post(target, "/key", JSONObject().put("key", k), 3000).optBoolean("ok") }
        .onFailure { HeyLog.w("remote: key $k failed", it) }.getOrDefault(false)

    private fun unreachable(e: Throwable): CommandResult {
        HeyLog.w("remote: ${target.name} unreachable", e)
        val auth = e.message?.contains("HTTP 401") == true
        val say = if (auth) "${target.name} doesn't know this remote any more. Pair it again." else "I can't reach ${target.name}."
        return CommandResult(false, e.message ?: "unreachable", speech = say)
    }

    companion object {
        /** GET /health without a token: name and role of whatever answers at host:port. */
        fun health(host: String, port: Int): JSONObject =
            request("GET", baseOf(host, port) + "/health", null, null, 3000)

        /** Asks the Player to show a pairing code. */
        fun requestPairing(host: String, port: Int, from: String): JSONObject =
            request("POST", baseOf(host, port) + "/pair/request", null, JSONObject().put("from", from), 5000)

        /** Trades the code for the Player's token. */
        fun confirmPairing(host: String, port: Int, code: String): Target {
            val o = request("POST", baseOf(host, port) + "/pair/confirm", null, JSONObject().put("code", code.trim()), 5000)
            return Target(o.getString("name"), host, port, o.getString("token"))
        }

        private fun baseOf(host: String, port: Int) = "http://${if (host.contains(':')) "[$host]" else host}:$port"

        private fun post(t: Target, path: String, body: JSONObject, timeoutMs: Int) =
            request("POST", t.base + path, t.token, body, timeoutMs)

        private fun get(t: Target, path: String, timeoutMs: Int) = request("GET", t.base + path, t.token, null, timeoutMs)

        /**
         * One retry on a dropped connection: when a Player restarts its server, Android can keep
         * handing back the dead pooled socket ("unexpected end of stream"). Requests also ask for
         * Connection: close so nothing stale is pooled in the first place.
         */
        private fun request(method: String, url: String, token: String?, body: JSONObject?, timeoutMs: Int): JSONObject =
            try { request1(method, url, token, body, timeoutMs) }
            catch (e: java.io.IOException) {
                HeyLog.w("remote: $method $url failed (${e.message}); retrying once")
                request1(method, url, token, body, timeoutMs)
            }

        private fun request1(method: String, url: String, token: String?, body: JSONObject?, timeoutMs: Int): JSONObject {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.setRequestProperty("Connection", "close")
            try {
                conn.requestMethod = method
                conn.connectTimeout = 3000
                conn.readTimeout = timeoutMs
                token?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
                if (body != null) {
                    val bytes = body.toString().toByteArray()
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    conn.setFixedLengthStreamingMode(bytes.size)
                    conn.outputStream.use { it.write(bytes) }
                }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
                if (code !in 200..299) {
                    val msg = runCatching { JSONObject(text).optString("error") }.getOrNull()?.ifBlank { null } ?: text.take(200)
                    error("HTTP $code: $msg")
                }
                return JSONObject(text.ifBlank { "{}" })
            } finally {
                conn.disconnect()
            }
        }
    }
}
