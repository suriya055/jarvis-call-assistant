package com.surya.jarvis

import com.surya.jarvis.audio.UnderrunLogThrottle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioUnderrunTest {

    @Test
    fun underrunCountsAreReportedNoMoreThanOncePerSecond() {
        val throttle = UnderrunLogThrottle(initialCount = 2, startedAtMs = 1_000L)

        assertNull(throttle.sample(count = 3, nowMs = 1_999L))

        val first = throttle.sample(count = 4, nowMs = 2_000L)
        assertEquals(4, first?.count)
        assertEquals(2, first?.delta)

        assertNull(throttle.sample(count = 5, nowMs = 2_999L))

        val second = throttle.sample(count = 5, nowMs = 3_000L)
        assertEquals(5, second?.count)
        assertEquals(1, second?.delta)
    }
}
