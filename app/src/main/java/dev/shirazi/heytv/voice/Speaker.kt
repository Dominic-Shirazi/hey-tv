// Talk-back through Voicebox on Head-PC. New phrases stream from POST /generate/live (audio starts
// ~0.5 s after the request, while the rest is still being generated). Fixed phrases ("Okay, trying
// another source.") are fetched whole from /generate/stream at startup and cached on disk, keyed by
// voice profile + text, so they play instantly. Playback asks
// for transient audio focus with ducking, so a playing movie dips under the voice instead of
// fighting it. If Voicebox can't be reached, the caller gets false and falls back to a beep.

package dev.shirazi.heytv.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import dev.shirazi.heytv.audio.WavCodec
import dev.shirazi.heytv.util.HeyLog
import dev.shirazi.heytv.util.Prefs
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

class Speaker(context: Context, private val prefs: Prefs) {
    private val app = context.applicationContext
    private val audio = app.getSystemService(AudioManager::class.java)
    private val exec = Executors.newSingleThreadExecutor()
    private val warmer = Executors.newSingleThreadExecutor()
    private val cacheDir = File(app.cacheDir, "tts").apply { mkdirs() }

    /**
     * Queues [text]. [done] runs on the speaker thread after playback (true) or failure (false).
     * Phrases queue in order, so an acknowledgement always finishes before the result is spoken.
     */
    fun say(text: String, done: ((Boolean) -> Unit)? = null) {
        if (!prefs.talkBack || text.isBlank()) { done?.invoke(false); return }
        speaking = true
        pending.incrementAndGet()
        exec.execute {
            speaking = true
            val ok = try {
                val f = cacheFile(text)
                // Cached: play the stored clip. Otherwise stream it from /generate/live (first audio
                // in ~0.5 s); fall back to the whole-clip endpoint only if nothing was played yet.
                if (f.isFile && f.length() > 44) play(f.readBytes())
                else if (!streamLive(text)) play(fetch(text))
                lastSpoken = text
                true
            } catch (e: Exception) {
                HeyLog.w("talk-back failed for \"$text\"", e)
                false
            } finally {
                if (pending.decrementAndGet() == 0) speaking = false
            }
            runCatching { done?.invoke(ok) }.onFailure { HeyLog.w("talk-back callback failed", it) }
        }
    }

    /** Fetch (and cache) phrases ahead of time so the first use is instant. */
    fun warm(texts: List<String>) {
        if (!prefs.talkBack) return
        // Separate thread: a first-run warm-up must not delay a real phrase in the speaking queue.
        warmer.execute { texts.forEach { t -> runCatching { fetch(t) }.onFailure { HeyLog.w("talk-back warm-up failed", it); return@execute } } }
    }

    fun release() = exec.shutdownNow()

    private fun cacheFile(text: String): File {
        val key = "${prefs.ttsProfileId}|${text.trim()}"
        val hex = MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(cacheDir, "$hex.wav")
    }

    private fun fetch(text: String): ByteArray {
        val f = cacheFile(text)
        if (f.isFile && f.length() > 44) return f.readBytes()
        val t0 = System.currentTimeMillis()
        val body = JSONObject().put("profile_id", prefs.ttsProfileId).put("text", text).toString().toByteArray()
        val conn = URL(prefs.ttsBaseUrl + "/generate/stream").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 3000
            conn.readTimeout = 15000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.readText().orEmpty()
                error("Voicebox HTTP $code: ${err.take(200)}")
            }
            val wav = conn.inputStream.use { it.readBytes() }
            HeyLog.i("talk-back: generated \"$text\" in ${System.currentTimeMillis() - t0} ms")
            // Keep the cache small: drop the oldest clips past 200.
            runCatching {
                f.writeBytes(wav)
                cacheDir.listFiles()?.sortedBy { it.lastModified() }?.dropLast(200)?.forEach { it.delete() }
            }
            return wav
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Plays [text] while Voicebox generates it (POST /generate/live: a 44-byte PCM WAV header with
     * unknown sizes, then s16le PCM as it is made). Returns false — having played nothing — when the
     * endpoint isn't there or fails before audio starts, so the caller can use /generate/stream.
     * Live renders are not cached: a dropped connection looks like a normal end of stream.
     */
    private fun streamLive(text: String): Boolean {
        if (liveUnsupported) return false
        val t0 = System.currentTimeMillis()
        val body = JSONObject().put("profile_id", prefs.ttsProfileId).put("text", text)
            .put("engine", "chatterbox_turbo").toString().toByteArray()
        val conn = URL(prefs.ttsBaseUrl + "/generate/live").openConnection() as HttpURLConnection
        var track: AudioTrack? = null
        var focus: AudioFocusRequest? = null
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 3000
            conn.readTimeout = 15000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            if (code == 404 || code == 405) { liveUnsupported = true; HeyLog.i("talk-back: no /generate/live, using /generate/stream"); return false }
            if (code !in 200..299) { HeyLog.w("talk-back: /generate/live HTTP $code"); return false }
            val input = java.io.BufferedInputStream(conn.inputStream, 16384)
            val fmt = WavStreamHeader.read(input)
            require(fmt.bits == 16 && fmt.channels == 1) { "live stream is ${fmt.channels} ch ${fmt.bits}-bit" }
            val attrs = speechAttrs()
            focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attrs).build()
            val minBuf = AudioTrack.getMinBufferSize(fmt.sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val t = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(fmt.sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(minBuf, fmt.sampleRate)) // 0.5 s of 16-bit mono
                .build()
            track = t
            val prebuffer = fmt.sampleRate / 10 * 2 // 0.1 s, in bytes
            val buf = ByteArray(8192)
            var carry = -1
            var written = 0L
            var started = false
            while (true) {
                var off = 0
                if (carry >= 0) { buf[0] = carry.toByte(); off = 1; carry = -1 }
                val n = input.read(buf, off, buf.size - off)
                if (n < 0) break
                var len = off + n
                if (len % 2 == 1) { carry = buf[len - 1].toInt() and 0xff; len-- }
                if (len == 0) continue
                if (!started && written == 0L) HeyLog.i("talk-back: first audio for \"$text\" after ${System.currentTimeMillis() - t0} ms")
                var w = 0
                while (w < len) { val r = t.write(buf, w, len - w); if (r < 0) error("AudioTrack.write=$r"); w += r }
                written += len
                if (!started && written >= prebuffer) { audio.requestAudioFocus(focus); t.play(); started = true }
            }
            if (written == 0L) return false
            if (!started) { audio.requestAudioFocus(focus); t.play() }
            val frames = (written / 2).toInt()
            val end = System.currentTimeMillis() + frames * 1000L / fmt.sampleRate + 1500
            while (t.playbackHeadPosition < frames && System.currentTimeMillis() < end) Thread.sleep(40)
            Thread.sleep(80)
            HeyLog.i("talk-back: streamed \"$text\" (${frames * 1000L / fmt.sampleRate} ms audio) in ${System.currentTimeMillis() - t0} ms")
            return true
        } catch (e: Exception) {
            // Already speaking: don't start the phrase over from the other endpoint.
            if (track?.playState == AudioTrack.PLAYSTATE_PLAYING) { HeyLog.w("talk-back: live stream broke off", e); return true }
            HeyLog.w("talk-back: /generate/live failed, falling back", e)
            return false
        } finally {
            track?.let { runCatching { it.stop() }; it.release() }
            focus?.let { audio.abandonAudioFocusRequest(it) }
            conn.disconnect()
        }
    }

    private fun speechAttrs() = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private fun play(wavBytes: ByteArray) {
        val wav = WavCodec.decodePcm16MonoWav(wavBytes)
        if (wav.samples.isEmpty()) return
        val attrs = speechAttrs()
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .build()
        audio.requestAudioFocus(focus)
        val track = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(wav.sampleRateHz)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(wav.samples.size * 2)
            .build()
        try {
            track.write(wav.samples, 0, wav.samples.size)
            track.play()
            val ms = wav.samples.size * 1000L / wav.sampleRateHz
            val end = System.currentTimeMillis() + ms + 1500
            // Wait for the playhead to reach the end (sleep-only waits cut off slow-starting sinks).
            while (track.playbackHeadPosition < wav.samples.size && System.currentTimeMillis() < end) Thread.sleep(40)
            Thread.sleep(80)
        } finally {
            runCatching { track.stop() }
            track.release()
            audio.abandonAudioFocusRequest(focus)
        }
    }

    companion object {
        @Volatile private var shared: Speaker? = null

        /** One speaker for the whole app (voice service and the control server share the queue). */
        fun get(ctx: Context): Speaker = shared ?: synchronized(this) {
            shared ?: Speaker(ctx, Prefs(ctx)).also { shared = it }
        }

        /** True while a phrase is queued or playing; the wake-word loop ignores the mic meanwhile. */
        @Volatile var speaking = false
            private set
        @Volatile var lastSpoken = ""
            private set
        private val pending = java.util.concurrent.atomic.AtomicInteger()
        /** Set once the server answers 404 for /generate/live (older Voicebox). */
        @Volatile private var liveUnsupported = false
    }
}

/** Reads a WAV header off a stream up to the start of the "data" chunk (sizes may be 0xFFFFFFFF). */
internal object WavStreamHeader {
    data class Format(val sampleRate: Int, val channels: Int, val bits: Int)

    fun read(input: java.io.InputStream): Format {
        val riff = readN(input, 12)
        require(String(riff, 0, 4, Charsets.US_ASCII) == "RIFF" && String(riff, 8, 4, Charsets.US_ASCII) == "WAVE") { "not a WAV stream" }
        var fmt: Format? = null
        while (true) {
            val h = readN(input, 8)
            val id = String(h, 0, 4, Charsets.US_ASCII)
            val size = le32(h, 4)
            when (id) {
                "fmt " -> {
                    val f = readN(input, size.toInt())
                    require(le16(f, 0) == 1) { "WAV is not PCM" }
                    fmt = Format(sampleRate = le32(f, 4).toInt(), channels = le16(f, 2), bits = le16(f, 14))
                    if (size % 2 == 1L) readN(input, 1)
                }
                "data" -> return fmt ?: error("WAV data before fmt")
                else -> { readN(input, (size + size % 2).toInt()) } // LIST etc.
            }
        }
    }

    private fun readN(input: java.io.InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) { val r = input.read(b, off, n - off); if (r < 0) error("WAV header cut short"); off += r }
        return b
    }

    private fun le16(b: ByteArray, o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
    private fun le32(b: ByteArray, o: Int) = (le16(b, o).toLong()) or (le16(b, o + 2).toLong() shl 16)
}
