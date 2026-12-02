// Copied from GymCoach (dev.shirazi.gymcoach.audio) for the HeyTV voice pipeline.
// This file is called by VoiceSessionService (and tested by PcmRingBufferTest) to continuously store
// incoming ShortArray microphone frames (inputs: samples, count) in a fixed-size circular buffer and
// output a contiguous chronological ShortArray slice (readLast) when a wake word triggers.

package dev.shirazi.heytv.audio

import kotlin.math.min

class PcmRingBuffer(
    val capacitySamples: Int = AudioConfig.PRE_ROLL_SAMPLES,
) {
    init {
        require(capacitySamples > 0) { "capacitySamples must be positive" }
    }

    private val ring = ShortArray(capacitySamples)
    private var writePos: Int = 0
    private var storedCount: Int = 0

    @Synchronized
    fun write(samples: ShortArray, count: Int = samples.size) {
        require(count in 0..samples.size) { "Invalid sample count: $count" }
        if (count == 0) return

        // If incoming chunk exceeds ring capacity, only keep the newest capacitySamples.
        val startOffset = if (count > capacitySamples) count - capacitySamples else 0
        val toWrite = count - startOffset

        var srcIdx = startOffset
        var remaining = toWrite
        while (remaining > 0) {
            val spaceToEnd = capacitySamples - writePos
            val chunk = min(remaining, spaceToEnd)
            System.arraycopy(samples, srcIdx, ring, writePos, chunk)
            writePos = (writePos + chunk) % capacitySamples
            srcIdx += chunk
            remaining -= chunk
        }
        storedCount = min(capacitySamples, storedCount + toWrite)
    }

    @Synchronized
    fun readLast(requestedSamples: Int): ShortArray {
        if (requestedSamples <= 0 || storedCount == 0) return ShortArray(0)
        val take = min(requestedSamples, storedCount)
        val out = ShortArray(take)
        val startIdx = (writePos - take + capacitySamples) % capacitySamples
        val firstPart = min(take, capacitySamples - startIdx)
        System.arraycopy(ring, startIdx, out, 0, firstPart)
        if (firstPart < take) {
            System.arraycopy(ring, 0, out, firstPart, take - firstPart)
        }
        return out
    }

    @Synchronized
    fun size(): Int = storedCount

    @Synchronized
    fun clear() {
        writePos = 0
        storedCount = 0
    }
}
