// Copied from GymCoach (dev.shirazi.gymcoach.audio) for the HeyTV voice pipeline.
// This file is called by VoiceSessionService, DiagnosticsStore, and WavCodecTest. It takes raw
// 16-bit mono ShortArray PCM samples and sampleRateHz as inputs and outputs standard little-endian
// RIFF WAVE bytes (Content-Type: audio/wav) for local diagnostic replay and Worker3 POST /v1/turn.

package dev.shirazi.heytv.audio

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

object WavCodec {
    private const val HEADER_BYTES = 44
    private const val CHANNELS_MONO: Short = 1
    private const val BITS_PER_SAMPLE_16: Short = 16
    private const val PCM_FORMAT: Short = 1

    fun encodePcm16MonoWav(
        samples: ShortArray,
        sampleRateHz: Int = AudioConfig.SAMPLE_RATE_HZ,
    ): ByteArray {
        val dataSizeBytes = samples.size * 2
        val totalSizeMinus8 = 36 + dataSizeBytes
        val byteRate = sampleRateHz * CHANNELS_MONO * (BITS_PER_SAMPLE_16 / 8)
        val blockAlign: Short = (CHANNELS_MONO * (BITS_PER_SAMPLE_16 / 8)).toShort()

        val buffer = ByteBuffer.allocate(HEADER_BYTES + dataSizeBytes)
            .order(ByteOrder.LITTLE_ENDIAN)

        buffer.put('R'.code.toByte())
        buffer.put('I'.code.toByte())
        buffer.put('F'.code.toByte())
        buffer.put('F'.code.toByte())
        buffer.putInt(totalSizeMinus8)
        buffer.put('W'.code.toByte())
        buffer.put('A'.code.toByte())
        buffer.put('V'.code.toByte())
        buffer.put('E'.code.toByte())

        buffer.put('f'.code.toByte())
        buffer.put('m'.code.toByte())
        buffer.put('t'.code.toByte())
        buffer.put(' '.code.toByte())
        buffer.putInt(16) // PCM fmt chunk size
        buffer.putShort(PCM_FORMAT)
        buffer.putShort(CHANNELS_MONO)
        buffer.putInt(sampleRateHz)
        buffer.putInt(byteRate)
        buffer.putShort(blockAlign)
        buffer.putShort(BITS_PER_SAMPLE_16)

        buffer.put('d'.code.toByte())
        buffer.put('a'.code.toByte())
        buffer.put('t'.code.toByte())
        buffer.put('a'.code.toByte())
        buffer.putInt(dataSizeBytes)

        for (s in samples) {
            buffer.putShort(s)
        }
        return buffer.array()
    }

    fun writePcm16MonoWavFile(
        file: File,
        samples: ShortArray,
        sampleRateHz: Int = AudioConfig.SAMPLE_RATE_HZ,
    ) {
        file.parentFile?.mkdirs()
        file.writeBytes(encodePcm16MonoWav(samples, sampleRateHz))
    }

    data class DecodedWav(
        val sampleRateHz: Int,
        val samples: ShortArray,
    )

    fun decodePcm16MonoWav(wavBytes: ByteArray): DecodedWav {
        require(wavBytes.size >= HEADER_BYTES) { "WAV too short: ${wavBytes.size} bytes" }
        val buf = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN)
        val riff = ByteArray(4).also { buf.get(it) }.decodeToString()
        buf.int // chunk size
        val wave = ByteArray(4).also { buf.get(it) }.decodeToString()
        require(riff == "RIFF" && wave == "WAVE") { "Not a valid RIFF WAVE header" }

        var sampleRate = AudioConfig.SAMPLE_RATE_HZ
        var channels = 1
        var bitsPerSample = 16
        while (buf.remaining() >= 8) {
            val subChunkId = ByteArray(4).also { buf.get(it) }.decodeToString()
            val subChunkSize = buf.int
            require(subChunkSize >= 0 && subChunkSize <= buf.remaining()) {
                "Malformed WAV chunk $subChunkId size $subChunkSize"
            }
            if (subChunkId == "fmt ") {
                val audioFormat = buf.short.toInt()
                channels = buf.short.toInt()
                sampleRate = buf.int
                buf.int // byteRate
                buf.short // blockAlign
                bitsPerSample = buf.short.toInt()
                require(audioFormat == 1 && channels == 1 && bitsPerSample == 16) {
                    "Expected 16-bit mono PCM WAV, got format=$audioFormat ch=$channels bits=$bitsPerSample"
                }
                if (subChunkSize > 16) {
                    buf.position(buf.position() + (subChunkSize - 16))
                }
            } else if (subChunkId == "data") {
                val sampleCount = subChunkSize / 2
                val samples = ShortArray(sampleCount)
                for (i in 0 until sampleCount) {
                    samples[i] = buf.short
                }
                return DecodedWav(sampleRateHz = sampleRate, samples = samples)
            } else {
                buf.position(buf.position() + subChunkSize)
            }
        }
        error("WAV missing data chunk")
    }
}
