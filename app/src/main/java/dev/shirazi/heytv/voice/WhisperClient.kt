// Speech-to-text through Whisper Unchained on Head-PC (OpenAI-compatible /v1/audio/transcriptions).
// The plain /v1 route with no "processing" field is a raw transcription: fast, no cleanup LLM, and
// kept out of the dictation log. A short prompt biases Whisper toward TV-command vocabulary.

package dev.shirazi.heytv.voice

import dev.shirazi.heytv.audio.WavCodec
import dev.shirazi.heytv.util.Prefs
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

class WhisperClient(private val prefs: Prefs) {

    fun transcribe(pcm: ShortArray, prompt: String = PROMPT): String {
        val wav = WavCodec.encodePcm16MonoWav(pcm)
        val boundary = "heytv-" + UUID.randomUUID().toString()
        val body = ByteArrayOutputStream().apply {
            fun field(name: String, value: String) {
                write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
            }
            field("model", "whisper-1")
            field("language", "en")
            field("response_format", "json")
            if (prompt.isNotBlank()) field("prompt", prompt)
            write(("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"cmd.wav\"\r\n" +
                "Content-Type: audio/wav\r\n\r\n").toByteArray())
            write(wav)
            write("\r\n--$boundary--\r\n".toByteArray())
        }.toByteArray()

        val conn = URL(prefs.sttBaseUrl + "/audio/transcriptions").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 4000
            conn.readTimeout = 20000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            if (prefs.sttApiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer ${prefs.sttApiKey}")
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            check(code in 200..299) { "whisper HTTP $code: ${text.take(200)}" }
            return JSONObject(text).optString("text").trim()
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val PROMPT =
            "Play Iron Man. Pause. Resume. Next source, it keeps buffering. Season 2 episode 3."
    }
}
