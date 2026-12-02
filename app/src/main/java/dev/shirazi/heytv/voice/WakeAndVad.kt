// "hey tv" wake word + Silero VAD on sherpa-onnx 2.0.3, adapted from GymCoach's
// SherpaOnnxWakeWordEngine / SherpaSileroVadEstimator. Open-vocabulary KWS: the phrase is typed as
// BPE tokens of the GigaSpeech Zipformer model (no training). Spellings come from the model's
// bpe.model: "HEY TV" -> "▁HE Y ▁T V"; "HE TV" / "HAY TV" cover clipped or flat "hey"s.
// Offline sweep (sherpa-onnx Python, 18 TTS clips, 2026-12-01): the "hey" half is the weak part;
// "TV" alone fires on nearly everything. So there are two tiers:
//   strict  "HEY/HE/HAY TV"  -> wake immediately (boost 1.0 / #0.20: 15/18 hits, 0 false wakes)
//   soft    "TV"             -> (stricter during playback) VoiceService confirms with Whisper
//                               that the last ~1.8 s really said "hey TV" before beeping.
// "A TV" was tried and false-woke on "turn the TV down", "the TV show" etc. (same as GymCoach's "A COACH").

package dev.shirazi.heytv.voice

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import dev.shirazi.heytv.audio.AudioConfig
import java.util.Locale
import kotlin.math.min

data class WakeTuning(
    val scoreBoost: Float = 1.0f,
    val baseThreshold: Float = 0.25f,
    /** Added to the threshold while media is playing (CinemaHQ audio is the big false-wake risk). */
    val playbackBoost: Float = 0.12f,
    /** Threshold for the soft "TV"-only keyword; <= 0 disables it. +playbackBoost during playback. */
    val softThreshold: Float = 0.15f,
)

data class WakeHit(val keyword: String, val soft: Boolean)

class WakeWordEngine(assets: AssetManager, tuning: WakeTuning, private val cooldownMs: Long = 1500L) {
    // The C++ side requires keywords.txt to exist; streams always get an inline spec from spec().
    private var tuning = tuning
    private var streamPlayback = false
    private var lastTriggerMs = -10_000L
    private val spotter: KeywordSpotter
    private var stream: OnlineStream

    init {
        val model = OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(
                encoder = "sherpa/kws/encoder.int8.onnx",
                decoder = "sherpa/kws/decoder.onnx",
                joiner = "sherpa/kws/joiner.int8.onnx",
            ),
            tokens = "sherpa/kws/tokens.txt",
            numThreads = 2,
            debug = false,
            provider = "cpu",
            modelType = "zipformer2",
        )
        spotter = KeywordSpotter(assets, KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = AudioConfig.SAMPLE_RATE_HZ, featureDim = 80),
            modelConfig = model,
            maxActivePaths = 4,
            keywordsFile = "sherpa/kws/keywords.txt",
            keywordsScore = tuning.scoreBoost,
            keywordsThreshold = tuning.baseThreshold,
            numTrailingBlanks = 2,
        ))
        stream = spotter.createStream(spec(false))
    }

    /** Returns the detected keyword, or null. */
    @Synchronized
    fun process(frame: FloatArray, duringPlayback: Boolean, nowMs: Long): WakeHit? {
        if (duringPlayback != streamPlayback) recreate(duringPlayback)
        stream.acceptWaveform(frame, AudioConfig.SAMPLE_RATE_HZ)
        while (spotter.isReady(stream)) {
            spotter.decode(stream)
            val kw = spotter.getResult(stream).keyword
            if (kw.isNotBlank()) {
                spotter.reset(stream)
                if (nowMs - lastTriggerMs < cooldownMs) return null
                lastTriggerMs = nowMs
                val k = kw.replace('▁', ' ').trim()
                return WakeHit(k, soft = k.equals("TV", ignoreCase = true))
            }
        }
        return null
    }

    @Synchronized
    fun retune(t: WakeTuning) {
        if (t == tuning) return
        tuning = t
        recreate(streamPlayback)
    }

    @Synchronized
    fun reset() = spotter.reset(stream)

    @Synchronized
    fun release() {
        runCatching { stream.release() }
        runCatching { spotter.release() }
    }

    fun threshold(duringPlayback: Boolean): Float =
        min(0.85f, (tuning.baseThreshold + if (duringPlayback) tuning.playbackBoost else 0f).coerceAtLeast(0.05f))

    private fun spec(duringPlayback: Boolean): String {
        val strict = SPELLINGS.joinToString("/") {
            String.format(Locale.US, "%s :%.2f #%.2f", it, tuning.scoreBoost, threshold(duringPlayback))
        }
        if (tuning.softThreshold <= 0f) return strict
        // During playback the soft tier is stricter too; every soft hit is Whisper-checked anyway,
        // so a film line containing "TV" costs one STT call and nothing else.
        val soft = tuning.softThreshold + if (duringPlayback) tuning.playbackBoost else 0f
        return strict + String.format(Locale.US, "/%s :1.00 #%.2f", SOFT, min(0.85f, soft))
    }

    @Volatile var recreations = 0
        private set

    private fun recreate(duringPlayback: Boolean) {
        recreations++
        val old = stream
        streamPlayback = duringPlayback
        stream = spotter.createStream(spec(duringPlayback))
        runCatching { old.release() }
    }

    companion object {
        val SPELLINGS = listOf("▁HE Y ▁T V", "▁HE ▁T V", "▁HA Y ▁T V")
        const val SOFT = "▁T V"
    }
}

class SileroVad(assets: AssetManager) {
    private val vad = Vad(assets, VadModelConfig(
        sileroVadModelConfig = SileroVadModelConfig(
            model = "sherpa/vad/silero_vad.onnx",
            threshold = 0.50f,
            minSilenceDuration = 0.50f,
            minSpeechDuration = 0.10f,
            windowSize = AudioConfig.CHUNK_SAMPLES,
            maxSpeechDuration = 20.0f,
        ),
        sampleRate = AudioConfig.SAMPLE_RATE_HZ,
        numThreads = 1,
        provider = "cpu",
        debug = false,
    ))

    @Synchronized
    fun probability(frame512: FloatArray): Float = vad.compute(frame512).coerceIn(0f, 1f)

    @Synchronized
    fun reset() = vad.reset()

    @Synchronized
    fun release() { runCatching { vad.release() } }
}
