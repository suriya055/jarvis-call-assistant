package com.surya.jarvis

import com.surya.jarvis.cloud.RecentCallerAudioBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class RecentCallerAudioBufferTest {

    @Test
    fun snapshotKeepsOnlyTheLastFiveSecondsAndReportsOlderFrames() {
        val buffer = RecentCallerAudioBuffer(windowMs = 5_000L)
        buffer.add(timestampMs = 0L, pcm = byteArrayOf(1))
        buffer.add(timestampMs = 2_000L, pcm = byteArrayOf(2))
        buffer.add(timestampMs = 6_000L, pcm = byteArrayOf(3))

        val snapshot = buffer.snapshot(nowMs = 6_000L)
        assertEquals(2, snapshot.frames.size)
        assertEquals(1L, snapshot.droppedOlderFrameCount)
        assertArrayEquals(byteArrayOf(2), snapshot.frames[0])
        assertArrayEquals(byteArrayOf(3), snapshot.frames[1])
    }

    @Test
    fun storedFramesAreCopiedSoLaterMutationCannotChangeReplayAudio() {
        val buffer = RecentCallerAudioBuffer()
        val source = byteArrayOf(10, 20)
        buffer.add(timestampMs = 0L, pcm = source)
        source[0] = 99

        assertArrayEquals(byteArrayOf(10, 20), buffer.snapshot(nowMs = 0L).frames.single())
    }
}
