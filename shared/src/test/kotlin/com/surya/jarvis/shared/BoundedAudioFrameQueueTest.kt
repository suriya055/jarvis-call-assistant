package com.surya.jarvis.shared.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BoundedAudioFrameQueueTest {

    @Test
    fun dropsOldestWhenCapacityExceeded() {
        val queue = BoundedAudioFrameQueue<Int>(capacity = 3)
        assertTrue(queue.enqueue(1))
        assertTrue(queue.enqueue(2))
        assertTrue(queue.enqueue(3))
        assertFalse(queue.enqueue(4)) // evicts 1
        assertFalse(queue.enqueue(5)) // evicts 2

        val stats = queue.stats()
        assertEquals(3, stats.queuedFrames)
        assertEquals(5L, stats.enqueuedTotal)
        assertEquals(2L, stats.droppedStaleTotal)

        assertEquals(3, queue.poll())
        assertEquals(4, queue.poll())
        assertEquals(5, queue.poll())
        assertNull(queue.poll())
    }
}
