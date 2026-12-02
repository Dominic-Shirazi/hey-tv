// Talk-back through Voicebox on Head-PC (POST /generate/stream returns a finished WAV; the "Coach"
// chatterbox_turbo voice takes ~1.7-2.7 s for a short phrase). Clips are cached on disk by text, so
// fixed phrases ("Okay, trying another source.") are instant after the first time. Playback asks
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
                val wav = fetch(text)
                play(wav)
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

    private fun play(wavBytes: ByteArray) {
        val wav = WavCodec.decodePcm16MonoWav(wavBytes)
        if (wav.samples.isEmpty()) return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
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
    }
}
