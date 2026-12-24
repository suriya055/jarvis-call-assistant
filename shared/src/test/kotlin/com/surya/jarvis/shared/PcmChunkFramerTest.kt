package com.surya.jarvis.shared.audio

import com.surya.jarvis.shared.protocol.ProtocolConstants
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PcmChunkFramerTest {

    @Test
    fun splitsAndAccumulatesIntoExact640ByteFrames() {
        val framer = PcmChunkFramer()
        val first = ByteArray(500) { idx -> (idx % 251).toByte() }
        val second = ByteArray(900) { idx -> ((idx + 17) % 251).toByte() }

        val out1 = framer.push(first)
        assertEquals(0, out1.size)

        val out2 = framer.push(second)
        // 500 + 900 = 1400 bytes -> 2 * 640 = 1280 emitted, 120 remaining
        assertEquals(2, out2.size)
        assertEquals(ProtocolConstants.AUDIO_FRAME_PCM_BYTES, out2[0].size)
        assertEquals(ProtocolConstants.AUDIO_FRAME_PCM_BYTES, out2[1].size)

        val tail = framer.flushPadded()!!
        assertEquals(ProtocolConstants.AUDIO_FRAME_PCM_BYTES, tail.size)
        val combined = first + second
        assertArrayEquals(combined.copyOfRange(0, 640), out2[0])
        assertArrayEquals(combined.copyOfRange(640, 1280), out2[1])
        assertArrayEquals(combined.copyOfRange(1280, 1400), tail.copyOfRange(0, 120))
        assertArrayEquals(ByteArray(520), tail.copyOfRange(120, 640))
        assertNull(framer.flushPadded())
    }
}
