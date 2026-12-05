package com.surya.jarvis.audio

import kotlin.math.ceil

class LineNoiseCalibrator(
    private val calibrationMs: Long = 1_500L,
    private val minimumThresholdRms: Double = 240.0
) {
    private val noiseSamples = mutableListOf<Double>()
    private var startedAtMs: Long? = null
    private var calibratedThresholdRms: Double? = null

    @Synchronized
    fun record(rms: Double, isVadNoise: Boolean, nowMs: Long) {
        if (calibratedThresholdRms != null) return
        if (!isVadNoise || !rms.isFinite()) return
        val startedAt = startedAtMs ?: nowMs.also { startedAtMs = it }
        if (nowMs - startedAt > calibrationMs) return
        noiseSamples += rms.coerceAtLeast(0.0)
    }

    @Synchronized
    fun finish(nowMs: Long): Double? {
        calibratedThresholdRms?.let { return it }
        val startedAt = startedAtMs ?: return null
        if (nowMs - startedAt < calibrationMs) return null
        val sorted = noiseSamples.sorted()
        val noiseFloor = if (sorted.isEmpty()) 0.0 else {
            sorted[(ceil(sorted.size * 0.90).toInt() - 1).coerceIn(0, sorted.lastIndex)]
        }
        return maxOf(minimumThresholdRms, noiseFloor * 3.0).also {
            calibratedThresholdRms = it
        }
    }
}
