package com.surya.jarvis.shared.audio

import com.surya.jarvis.shared.protocol.ProtocolConstants

/**
 * Buffers variable-size 16 kHz mono PCM16 LE chunks and emits exact 640-byte (20 ms) frames.
 */
class PcmChunkFramer(
    private val frameBytes: Int = ProtocolConstants.AUDIO_FRAME_PCM_BYTES
) {
    private val lock = Any()
    private val pending = ByteArray(frameBytes * 4)
    private var pendingSize = 0

    fun push(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): List<ByteArray> {
        if (length <= 0) return emptyList()
        require(offset >= 0 && offset + length <= bytes.size) {
            "Invalid slice offset=$offset length=$length size=${bytes.size}"
        }
        val out = ArrayList<ByteArray>(length / frameBytes + 1)
        synchronized(lock) {
            var cursor = offset
            var remaining = length
            while (remaining > 0) {
                if (pendingSize == 0 && remaining >= frameBytes) {
                    val direct = ByteArray(frameBytes)
                    System.arraycopy(bytes, cursor, direct, 0, frameBytes)
                    out.add(direct)
                    cursor += frameBytes
                    remaining -= frameBytes
                } else {
                    val space = frameBytes - pendingSize
                    val toCopy = minOf(space, remaining)
                    System.arraycopy(bytes, cursor, pending, pendingSize, toCopy)
                    pendingSize += toCopy
                    cursor += toCopy
                    remaining -= toCopy
                    if (pendingSize == frameBytes) {
                        val completed = ByteArray(frameBytes)
                        System.arraycopy(pending, 0, completed, 0, frameBytes)
                        out.add(completed)
                        pendingSize = 0
                    }
                }
            }
        }
        return out
    }

    /** Pads any leftover tail bytes with silence (zeros) into one final 640-byte frame, or returns null. */
    fun flushPadded(): ByteArray? = synchronized(lock) {
        if (pendingSize <= 0) return@synchronized null
        val padded = ByteArray(frameBytes)
        System.arraycopy(pending, 0, padded, 0, pendingSize)
        pendingSize = 0
        padded
    }

    fun clear() {
        synchronized(lock) {
            pendingSize = 0
        }
    }
}

/**
 * Fixed-capacity FIFO queue that drops the oldest queued frame when saturated so LAN jitter
 * never turns into multi-second audio delay.
 */
class BoundedAudioFrameQueue<T>(
    val capacity: Int = ProtocolConstants.AUDIO_QUEUE_CAPACITY_FRAMES
) {
    init {
        require(capacity > 0) { "Queue capacity must be positive: $capacity" }
    }

    data class QueueStats(
        val queuedFrames: Int,
        val enqueuedTotal: Long,
        val droppedStaleTotal: Long
    )

    private val lock = Any()
    private val deque = ArrayDeque<T>(capacity)
    private var enqueuedTotal = 0L
    private var droppedStaleTotal = 0L

    /** Returns true if enqueued without eviction, false if an oldest frame had to be dropped. */
    fun enqueue(frame: T): Boolean = synchronized(lock) {
        var evicted = false
        while (deque.size >= capacity) {
            deque.removeFirst()
            droppedStaleTotal++
            evicted = true
        }
        deque.addLast(frame)
        enqueuedTotal++
        !evicted
    }

    fun poll(): T? = synchronized(lock) {
        deque.removeFirstOrNull()
    }

    fun clear() {
        synchronized(lock) {
            deque.clear()
        }
    }

    fun stats(): QueueStats = synchronized(lock) {
        QueueStats(
            queuedFrames = deque.size,
            enqueuedTotal = enqueuedTotal,
            droppedStaleTotal = droppedStaleTotal
        )
    }
}
