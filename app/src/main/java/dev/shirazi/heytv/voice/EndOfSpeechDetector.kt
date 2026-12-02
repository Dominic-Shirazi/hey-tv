// Copied from GymCoach GymEndOfSpeechDetector (renamed) for the HeyTV voice pipeline.
// This file implements the two-stage gym end-of-speech state machine called by VoiceSessionService
// (and verified in GymEndOfSpeechDetectorTest). It takes 16 kHz ShortArray PCM frames plus frame-level
// Silero speech probabilities and outputs capture lifecycle decisions: seamless speech continuation
// after "Hey Coach", local cancellation on silent false wakes, and breath-tolerant utterance completion
// (so a short pause between "eight at forty" and "last one was a grind" never cuts the clip early).

package dev.shirazi.heytv.voice

import dev.shirazi.heytv.audio.AudioConfig
import dev.shirazi.heytv.audio.PcmRingBuffer
import kotlin.math.max

class EndOfSpeechDetector(
    var speechThreshold: Float = 0.50f,
    var speechOnsetTimeoutMs: Long = 4_000L,
    var trailingSilenceMs: Long = 1_100L,
    var maxClipDurationMs: Long = 15_000L,
    private val minSpeechOnsetFrames: Int = 2, // 64 ms sustained speech avoids single-frame weight clanks
    onsetPreBufferMs: Long = 256L,
) {
    enum class Phase {
        IDLE,
        AWAITING_SPEECH,
        IN_SPEECH,
    }

    data class StartDecision(
        val phase: Phase,
        val shouldPlayStartEarcon: Boolean,
    )

    sealed interface StepOutcome {
        data class Listening(
            val phase: Phase,
            val elapsedCaptureMs: Long,
            val trailingSilenceAccumulatedMs: Long,
        ) : StepOutcome

        data class Completed(
            val pcmSamples: ShortArray,
            val clipDurationMs: Long,
            val speechOnsetDelayMs: Long,
            val peakVadProbability: Float,
            val hitMaxDuration: Boolean,
        ) : StepOutcome

        data class CancelledNoSpeech(
            val waitedMs: Long,
            val peakVadProbability: Float,
        ) : StepOutcome
    }

    var phase: Phase = Phase.IDLE
        private set

    private val onsetPreBuffer = PcmRingBuffer(
        capacitySamples = ((AudioConfig.SAMPLE_RATE_HZ * onsetPreBufferMs) / 1000L).toInt().coerceAtLeast(512)
    )
    private var capturedSamples = ShortArray(AudioConfig.SAMPLE_RATE_HZ * 16)
    private var capturedCount: Int = 0

    private var elapsedSinceWakeMs: Long = 0L
    private var speechOnsetDelayMs: Long = 0L
    private var consecutiveSpeechFrames: Int = 0
    private var trailingSilenceAccumulatedMs: Long = 0L
    private var peakVadProb: Float = 0.0f

    /**
     * Begins an utterance capture after either "Hey Coach" or Tap-to-Talk.
     * When [immediateSpeechInTail] is true, the lifter continued speaking immediately after the wake
     * word ("Hey Coach eight at forty"), so we enter IN_SPEECH immediately with [postWakeTailSamples]
     * and suppress the start earcon so we do not beep over their words.
     */
    fun beginCapture(
        postWakeTailSamples: ShortArray = ShortArray(0),
        immediateSpeechInTail: Boolean = false,
    ): StartDecision {
        reset()
        return if (immediateSpeechInTail && postWakeTailSamples.isNotEmpty()) {
            appendSamples(postWakeTailSamples)
            phase = Phase.IN_SPEECH
            speechOnsetDelayMs = 0L
            StartDecision(phase = phase, shouldPlayStartEarcon = false)
        } else {
            if (postWakeTailSamples.isNotEmpty()) {
                onsetPreBuffer.write(postWakeTailSamples)
            }
            phase = Phase.AWAITING_SPEECH
            StartDecision(phase = phase, shouldPlayStartEarcon = true)
        }
    }

    fun processChunk(
        samplesShort: ShortArray,
        speechProbability: Float,
        chunkDurationMs: Long = AudioConfig.CHUNK_DURATION_MS,
    ): StepOutcome {
        if (phase == Phase.IDLE) {
            return StepOutcome.Listening(Phase.IDLE, 0L, 0L)
        }

        elapsedSinceWakeMs += chunkDurationMs
        peakVadProb = max(peakVadProb, speechProbability)
        val isSpeech = speechProbability >= speechThreshold

        when (phase) {
            Phase.AWAITING_SPEECH -> {
                onsetPreBuffer.write(samplesShort)
                if (isSpeech) {
                    consecutiveSpeechFrames++
                    if (consecutiveSpeechFrames >= minSpeechOnsetFrames) {
                        phase = Phase.IN_SPEECH
                        speechOnsetDelayMs = (elapsedSinceWakeMs - (consecutiveSpeechFrames * chunkDurationMs))
                            .coerceAtLeast(0L)
                        trailingSilenceAccumulatedMs = 0L
                        val preRoll = onsetPreBuffer.readLast(onsetPreBuffer.capacitySamples)
                        appendSamples(preRoll)
                        onsetPreBuffer.clear()
                    }
                } else {
                    consecutiveSpeechFrames = 0
                    if (elapsedSinceWakeMs >= speechOnsetTimeoutMs) {
                        val waited = elapsedSinceWakeMs
                        val peak = peakVadProb
                        reset()
                        return StepOutcome.CancelledNoSpeech(
                            waitedMs = waited,
                            peakVadProbability = peak,
                        )
                    }
                }
            }

            Phase.IN_SPEECH -> {
                appendSamples(samplesShort)
                if (isSpeech) {
                    trailingSilenceAccumulatedMs = 0L
                } else {
                    trailingSilenceAccumulatedMs += chunkDurationMs
                }

                val capturedDurationMs = (capturedCount * 1000L) / AudioConfig.SAMPLE_RATE_HZ
                val silenceDone = trailingSilenceAccumulatedMs >= trailingSilenceMs
                val maxHit = capturedDurationMs >= maxClipDurationMs

                if (silenceDone || maxHit) {
                    val finalPcm = capturedSamples.copyOf(capturedCount)
                    val onset = speechOnsetDelayMs
                    val peak = peakVadProb
                    reset()
                    return StepOutcome.Completed(
                        pcmSamples = finalPcm,
                        clipDurationMs = capturedDurationMs,
                        speechOnsetDelayMs = onset,
                        peakVadProbability = peak,
                        hitMaxDuration = maxHit && !silenceDone,
                    )
                }
            }

            Phase.IDLE -> Unit
        }

        return StepOutcome.Listening(
            phase = phase,
            elapsedCaptureMs = elapsedSinceWakeMs,
            trailingSilenceAccumulatedMs = trailingSilenceAccumulatedMs,
        )
    }

    /**
     * Forces immediate completion if enough speech was already captured (e.g., user taps "Done/Send"
     * manually), or cancels if still awaiting speech.
     */
    fun finishEarlyOrCancel(): StepOutcome {
        return if (phase == Phase.IN_SPEECH && capturedCount > 0) {
            val finalPcm = capturedSamples.copyOf(capturedCount)
            val durMs = (capturedCount * 1000L) / AudioConfig.SAMPLE_RATE_HZ
            val onset = speechOnsetDelayMs
            val peak = peakVadProb
            reset()
            StepOutcome.Completed(
                pcmSamples = finalPcm,
                clipDurationMs = durMs,
                speechOnsetDelayMs = onset,
                peakVadProbability = peak,
                hitMaxDuration = false,
            )
        } else {
            val waited = elapsedSinceWakeMs
            val peak = peakVadProb
            reset()
            StepOutcome.CancelledNoSpeech(waitedMs = waited, peakVadProbability = peak)
        }
    }

    fun reset() {
        phase = Phase.IDLE
        onsetPreBuffer.clear()
        capturedCount = 0
        elapsedSinceWakeMs = 0L
        speechOnsetDelayMs = 0L
        consecutiveSpeechFrames = 0
        trailingSilenceAccumulatedMs = 0L
        peakVadProb = 0.0f
    }

    private fun appendSamples(src: ShortArray) {
        if (src.isEmpty()) return
        val needed = capturedCount + src.size
        if (needed > capturedSamples.size) {
            var newSize = capturedSamples.size * 2
            while (newSize < needed) newSize *= 2
            capturedSamples = capturedSamples.copyOf(newSize)
        }
        System.arraycopy(src, 0, capturedSamples, capturedCount, src.size)
        capturedCount += src.size
    }
}
