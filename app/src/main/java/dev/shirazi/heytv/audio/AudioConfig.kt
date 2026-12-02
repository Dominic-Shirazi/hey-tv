// Copied from GymCoach (dev.shirazi.gymcoach.audio) for the HeyTV voice pipeline.
// This file is used by VoiceAudioRecorder, PcmRingBuffer, WavCodec, SherpaOnnxWakeWordEngine,
// SherpaSileroVadEstimator, and VoiceSessionService. It takes raw ShortArray PCM frames from the
// microphone and outputs normalized FloatArray frames, RMS dBFS telemetry, and shared 16 kHz / 32 ms
// framing constants aligned with Silero VAD's 512-sample window.

package dev.shirazi.heytv.audio

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

object AudioConfig {
    const val SAMPLE_RATE_HZ: Int = 16_000
    const val CHUNK_SAMPLES: Int = 512 // 32 ms at 16 kHz, matching Silero VAD windowSize
    const val CHUNK_DURATION_MS: Long = (CHUNK_SAMPLES * 1000L) / SAMPLE_RATE_HZ // 32 ms
    const val PRE_ROLL_DURATION_MS: Long = 1_500L
    const val PRE_ROLL_SAMPLES: Int = ((SAMPLE_RATE_HZ * PRE_ROLL_DURATION_MS) / 1000L).toInt() // 24,000 samples

    // Tail kept from the circular buffer when "Hey Coach" triggers so one-breath utterances
    // ("Hey Coach eight at forty") never lose the first consonant after Zipformer lookahead.
    const val POST_WAKE_TAIL_MS: Long = 224L
    const val POST_WAKE_TAIL_SAMPLES: Int = ((SAMPLE_RATE_HZ * POST_WAKE_TAIL_MS) / 1000L).toInt()

    const val MIN_DBFS: Float = -90.0f

    fun pcmShortToFloat(src: ShortArray, count: Int = src.size): FloatArray {
        val out = FloatArray(count)
        for (i in 0 until count) {
            out[i] = src[i] / 32768.0f
        }
        return out
    }

    fun computeRmsDbfs(src: ShortArray, count: Int = src.size): Float {
        if (count <= 0) return MIN_DBFS
        var sumSq = 0.0
        for (i in 0 until count) {
            val norm = src[i] / 32768.0
            sumSq += norm * norm
        }
        val rms = sqrt(sumSq / count)
        if (rms <= 1e-9) return MIN_DBFS
        val db = (20.0 * log10(rms)).toFloat()
        return max(MIN_DBFS, db)
    }
}

data class AudioChunk(
    val samplesShort: ShortArray,
    val samplesFloat: FloatArray,
    val rmsDbfs: Float,
    val capturedAtElapsedMs: Long,
    val sequenceNumber: Long,
)
