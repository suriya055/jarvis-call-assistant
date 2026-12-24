package com.surya.jarvis.remote.cloud

import java.util.ArrayDeque

class RecentCallerAudioBuffer(
    private val windowMs: Long = 5_000L
) {
    data class Snapshot(
        val frames: List<ByteArray>,
        val droppedOlderFrameCount: Long
    )

    private data class Frame(val timestampMs: Long, val pcm: ByteArray)

    private val frames = ArrayDeque<Frame>()
    private var totalFrames = 0L

    init {
        require(windowMs > 0L)
    }

    @Synchronized
    fun add(timestampMs: Long, pcm: ByteArray, length: Int = pcm.size) {
        require(length in 0..pcm.size)
        totalFrames++
        frames.addLast(Frame(timestampMs, pcm.copyOf(length)))
        discardOlderThan(timestampMs - windowMs)
    }

    @Synchronized
    fun snapshot(nowMs: Long): Snapshot {
        discardOlderThan(nowMs - windowMs)
        return Snapshot(
            frames = frames.map { it.pcm.copyOf() },
            droppedOlderFrameCount = (totalFrames - frames.size).coerceAtLeast(0L)
        )
    }

    @Synchronized
    fun clear() {
        frames.clear()
        totalFrames = 0L
    }

    private fun discardOlderThan(cutoffMs: Long) {
        while (frames.isNotEmpty() && frames.first.timestampMs < cutoffMs) {
            frames.removeFirst()
        }
    }
}
