package com.surya.jarvis.remote.audio

import kotlin.math.ceil

/**
 * Zero-allocation-friendly linear resampler and mono-to-stereo upmixer using caller-supplied buffers.
 */
object AudioResampler {

    /**
     * Resamples [inputCount] mono 16-bit PCM samples from [inRateHz] to [outRateHz].
     * Writes output into [out] and returns the number of samples written.
     */
    fun resampleMono16Bit(
        input: ShortArray,
        inputCount: Int,
        inRateHz: Int,
        outRateHz: Int,
        out: ShortArray
    ): Int {
        if (inputCount <= 0) return 0
        if (inRateHz == outRateHz) {
            val count = minOf(inputCount, out.size)
            System.arraycopy(input, 0, out, 0, count)
            return count
        }

        val expectedOut = ((inputCount.toLong() * outRateHz) / inRateHz).toInt().coerceAtMost(out.size)
        if (expectedOut <= 0) return 0

        val ratio = inRateHz.toDouble() / outRateHz.toDouble()
        for (i in 0 until expectedOut) {
            val srcPos = i * ratio
            val idx0 = srcPos.toInt()
            val idx1 = minOf(idx0 + 1, inputCount - 1)
            val frac = srcPos - idx0
            val s0 = input[idx0].toDouble()
            val s1 = input[idx1].toDouble()
            val interpolated = s0 + (s1 - s0) * frac
            out[i] = interpolated.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return expectedOut
    }

    /**
     * Duplicates [monoCount] mono samples into interleaved stereo [stereoOut] (L=R).
     */
    fun monoToStereo(mono: ShortArray, monoCount: Int, stereoOut: ShortArray): Int {
        val count = minOf(monoCount, stereoOut.size / 2)
        for (i in 0 until count) {
            val s = mono[i]
            val j = i * 2
            stereoOut[j] = s
            stereoOut[j + 1] = s
        }
        return count * 2
    }
}

class StreamingPcm16Resampler(
    val inputSampleRateHz: Int,
    private val outputSampleRateHz: Int
) {
    private var pendingSamples = ShortArray(0)
    private var nextSourcePosition = 0.0
    private var totalInputSamples = 0L
    private var totalOutputSamples = 0L

    init {
        require(inputSampleRateHz > 0) { "inputSampleRateHz must be positive" }
        require(outputSampleRateHz > 0) { "outputSampleRateHz must be positive" }
    }

    fun process(input: ShortArray, inputCount: Int = input.size): ShortArray {
        val count = inputCount.coerceIn(0, input.size)
        if (count == 0) return ShortArray(0)
        totalInputSamples += count
        if (inputSampleRateHz == outputSampleRateHz) {
            totalOutputSamples += count
            return input.copyOf(count)
        }

        val combined = ShortArray(pendingSamples.size + count)
        System.arraycopy(pendingSamples, 0, combined, 0, pendingSamples.size)
        System.arraycopy(input, 0, combined, pendingSamples.size, count)

        val ratio = inputSampleRateHz.toDouble() / outputSampleRateHz
        val capacity = ceil((combined.size - nextSourcePosition) / ratio).toInt() + 1
        val output = ShortArray(capacity.coerceAtLeast(1))
        var written = 0
        while (written < output.size && nextSourcePosition + 1.0 < combined.size) {
            output[written++] = interpolate(combined, nextSourcePosition)
            nextSourcePosition += ratio
        }

        val discard = nextSourcePosition.toInt().coerceIn(0, combined.size - 1)
        pendingSamples = combined.copyOfRange(discard, combined.size)
        nextSourcePosition -= discard
        totalOutputSamples += written
        return output.copyOf(written)
    }

    fun finish(): ShortArray {
        if (pendingSamples.isEmpty() || inputSampleRateHz == outputSampleRateHz) {
            reset()
            return ShortArray(0)
        }

        val ratio = inputSampleRateHz.toDouble() / outputSampleRateHz
        val expectedTotal = totalInputSamples * outputSampleRateHz / inputSampleRateHz
        val remaining = (expectedTotal - totalOutputSamples).coerceAtLeast(0L).toInt()
        val capacity = minOf(
            remaining,
            ceil((pendingSamples.size - nextSourcePosition) / ratio).toInt() + 1
        )
        val output = ShortArray(capacity.coerceAtLeast(1))
        var written = 0
        while (written < remaining && written < output.size && nextSourcePosition < pendingSamples.size) {
            output[written++] = interpolate(pendingSamples, nextSourcePosition)
            nextSourcePosition += ratio
        }
        totalOutputSamples += written
        reset()
        return output.copyOf(written)
    }

    fun reset() {
        pendingSamples = ShortArray(0)
        nextSourcePosition = 0.0
        totalInputSamples = 0L
        totalOutputSamples = 0L
    }

    private fun interpolate(samples: ShortArray, position: Double): Short {
        val index0 = position.toInt().coerceIn(0, samples.lastIndex)
        val index1 = minOf(index0 + 1, samples.lastIndex)
        val fraction = position - index0
        val value = samples[index0] + (samples[index1] - samples[index0]) * fraction
        return value.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
}
