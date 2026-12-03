package com.surya.jarvis.audio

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
