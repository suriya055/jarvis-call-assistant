package com.surya.jarvis.audio

class PlaybackQueueDrainGate(private val drainGraceMs: Long = 160L) {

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
    fun onQueueDrained(queueEmpty: Boolean, writerIdle: Boolean, nowMs: Long): Boolean {
        if (!hasQueuedAudio || !queueEmpty || !writerIdle) {
            queueEmptySinceMs = null
            return false
        }

        val emptySince = queueEmptySinceMs ?: nowMs.also { queueEmptySinceMs = it }
        if (nowMs - emptySince < drainGraceMs) return false

        hasQueuedAudio = false
        queueEmptySinceMs = null
        return true
    }
}
