package com.surya.jarvis.audio

import kotlin.math.ceil

class AudioFrameTelemetry(private val windowMs: Long = 1_000L) {

    data class WindowStats(
        val vadSpeech: Boolean,
        val jarvisPlaying: Boolean,
        val playerWriting: Boolean,
        val frames: Int,
        val p50Rms: Double,
        val p95Rms: Double,
        val maxRms: Double
    )

    private data class BucketKey(
        val vadSpeech: Boolean,
        val jarvisPlaying: Boolean,
        val playerWriting: Boolean
    )

    private var windowStartedAtMs: Long? = null
    private val samples = linkedMapOf<BucketKey, MutableList<Double>>()

    @Synchronized
    fun record(
        rms: Double,
        vadSpeech: Boolean,
        jarvisPlaying: Boolean,
        playerWriting: Boolean,
        nowMs: Long
    ): List<WindowStats>? {
        val startedAt = windowStartedAtMs
        val completed = if (startedAt != null && nowMs - startedAt >= windowMs) {
            snapshot().also {
                samples.clear()
                windowStartedAtMs = nowMs
            }
        } else {
            if (startedAt == null) windowStartedAtMs = nowMs
            null
        }

        val key = BucketKey(vadSpeech, jarvisPlaying, playerWriting)
        samples.getOrPut(key) { mutableListOf() }.add(rms.coerceAtLeast(0.0))
        return completed
    }

    private fun snapshot(): List<WindowStats> = samples.map { (key, values) ->
        val sorted = values.sorted()
        WindowStats(
            vadSpeech = key.vadSpeech,
            jarvisPlaying = key.jarvisPlaying,
            playerWriting = key.playerWriting,
            frames = values.size,
            p50Rms = percentile(sorted, 0.50),
            p95Rms = percentile(sorted, 0.95),
            maxRms = sorted.last()
        )
    }

    private fun percentile(sorted: List<Double>, quantile: Double): Double {
        val index = (ceil(sorted.size * quantile).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[index]
    }
}
