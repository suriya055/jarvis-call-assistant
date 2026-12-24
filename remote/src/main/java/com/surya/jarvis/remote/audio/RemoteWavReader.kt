package com.surya.jarvis.remote.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Decodes PCM16 / PCM-float32 WAV payloads (mono or multi-channel, any sample rate)
 * into 16 kHz mono PCM16 LE bytes while preserving exact playback duration.
 */
object RemoteWavReader {

    const val TARGET_RATE_HZ = 16_000

    data class DecodedWav(
        val pcm16kLe: ByteArray,
        val audioFormat: Int,
        val channels: Int,
        val sampleRateHz: Int,
        val bitsPerSample: Int,
        val dataBytes: Int,
        val wavDurationMs: Long,
        val pcmDurationMs: Long
    ) {
        companion object {
            val EMPTY = DecodedWav(ByteArray(0), 0, 0, 0, 0, 0, 0L, 0L)
        }
    }

    fun decodeWavBytesTo16kPcmLe(wavBytes: ByteArray): ByteArray =
        decodeWavBytesDetailed(wavBytes).pcm16kLe

    fun decodeWavBytesDetailed(wavBytes: ByteArray): DecodedWav {
        if (wavBytes.size < 44) return DecodedWav.EMPTY
        val riff = String(wavBytes, 0, 4, Charsets.US_ASCII)
        val wave = String(wavBytes, 8, 4, Charsets.US_ASCII)
        if (riff != "RIFF" || wave != "WAVE") return DecodedWav.EMPTY

        val buf = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN)
        var audioFormat = 1
        var channels = 1
        var sampleRate = TARGET_RATE_HZ
        var bitsPerSample = 16
        var fmtFound = false
        var dataOffset = -1
        var dataSize = 0

        var offset = 12
        while (offset + 8 <= wavBytes.size) {
            val chunkId = String(wavBytes, offset, 4, Charsets.US_ASCII)
            val rawChunkSize = buf.getInt(offset + 4)
            val chunkSize = if (rawChunkSize < 0) 0 else rawChunkSize
            val bodyStart = offset + 8

            when (chunkId) {
                "fmt " -> if (bodyStart + 16 <= wavBytes.size) {
                    audioFormat = buf.getShort(bodyStart).toInt() and 0xFFFF
                    channels = (buf.getShort(bodyStart + 2).toInt() and 0xFFFF).coerceAtLeast(1)
                    sampleRate = buf.getInt(bodyStart + 4).coerceAtLeast(8_000)
                    bitsPerSample = buf.getShort(bodyStart + 14).toInt() and 0xFFFF
                    if (audioFormat == 0xFFFE && bodyStart + 26 <= wavBytes.size) {
                        val subFormat = buf.getShort(bodyStart + 24).toInt() and 0xFFFF
                        if (subFormat != 0) audioFormat = subFormat
                    }
                    fmtFound = true
                }
                "data" -> {
                    dataOffset = bodyStart
                    val remaining = (wavBytes.size - bodyStart).coerceAtLeast(0)
                    dataSize = if (rawChunkSize <= 0 || chunkSize > remaining) remaining else chunkSize
                    break
                }
            }
            if (bodyStart + chunkSize > wavBytes.size) break
            val padded = chunkSize + (chunkSize and 1)
            offset = bodyStart + padded
        }

        if (!fmtFound || dataOffset < 0 || dataSize < 2) return DecodedWav.EMPTY

        val mono: ShortArray = when {
            (audioFormat == 1 || audioFormat == 0xFFFE) && bitsPerSample == 16 -> {
                val totalShorts = dataSize / 2
                val rawShorts = ShortArray(totalShorts)
                ByteBuffer.wrap(wavBytes, dataOffset, totalShorts * 2)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .asShortBuffer()
                    .get(rawShorts)
                downmixChannels(rawShorts, channels)
            }
            audioFormat == 3 && bitsPerSample == 32 -> {
                val totalFloats = dataSize / 4
                val fb = ByteBuffer.wrap(wavBytes, dataOffset, totalFloats * 4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .asFloatBuffer()
                val rawShorts = ShortArray(totalFloats) {
                    val f = fb.get().coerceIn(-1.0f, 1.0f)
                    (f * 32767.0f).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
                downmixChannels(rawShorts, channels)
            }
            else -> return DecodedWav(ByteArray(0), audioFormat, channels, sampleRate, bitsPerSample, dataSize, 0L, 0L)
        }

        if (mono.isEmpty()) return DecodedWav.EMPTY
        val wavDurationMs = (mono.size.toLong() * 1_000L) / sampleRate

        val resampled = if (sampleRate == TARGET_RATE_HZ) {
            mono
        } else {
            val outLen = ((mono.size.toLong() * TARGET_RATE_HZ) / sampleRate).toInt() + 16
            val out = ShortArray(outLen)
            val written = AudioResampler.resampleMono16Bit(mono, mono.size, sampleRate, TARGET_RATE_HZ, out)
            out.copyOf(written)
        }

        val outBytes = ByteArray(resampled.size * 2)
        ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(resampled)
        val pcmDurationMs = (outBytes.size.toLong() * 1_000L) / (TARGET_RATE_HZ * 2L)
        return DecodedWav(
            pcm16kLe = outBytes,
            audioFormat = audioFormat,
            channels = channels,
            sampleRateHz = sampleRate,
            bitsPerSample = bitsPerSample,
            dataBytes = dataSize,
            wavDurationMs = wavDurationMs,
            pcmDurationMs = pcmDurationMs
        )
    }

    private fun downmixChannels(samples: ShortArray, channels: Int): ShortArray {
        if (channels <= 1) return samples
        val frameCount = samples.size / channels
        return ShortArray(frameCount) { frameIdx ->
            var sum = 0L
            val base = frameIdx * channels
            for (ch in 0 until channels) {
                sum += samples[base + ch].toLong()
            }
            (sum / channels).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }
}
