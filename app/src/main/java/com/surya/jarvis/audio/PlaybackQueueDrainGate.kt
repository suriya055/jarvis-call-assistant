package com.surya.jarvis.audio

class PlaybackQueueDrainGate(
    private val drainGraceMs: Long = 160L,
    private val stallFallbackMs: Long = 450L
) {

    private var hasQueuedAudio = false
    private var queueEmptySinceMs: Long? = null

    @Synchronized
    fun onAudioQueued(nowMs: Long = System.currentTimeMillis()) {
        hasQueuedAudio = true
        queueEmptySinceMs = null
    }

    @Synchronized
    fun onAudioFlushed() {
        hasQueuedAudio = false
        queueEmptySinceMs = null
    }

    @Synchronized
    fun onQueueDrained(
        queueEmpty: Boolean,
        writerIdle: Boolean,
        nowMs: Long,
        playbackHeadReachedEnd: Boolean = true
    ): Boolean {
        if (!hasQueuedAudio || !queueEmpty || !writerIdle) {
            queueEmptySinceMs = null
            return false
        }

        val emptySince = queueEmptySinceMs ?: nowMs.also { queueEmptySinceMs = it }
        val requiredWaitMs = if (playbackHeadReachedEnd) drainGraceMs else stallFallbackMs
        if (nowMs - emptySince < requiredWaitMs) return false

        hasQueuedAudio = false
        queueEmptySinceMs = null
        return true
    }
}
