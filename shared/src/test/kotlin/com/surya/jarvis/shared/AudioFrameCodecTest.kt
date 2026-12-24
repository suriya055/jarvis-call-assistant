package com.surya.jarvis.shared.audio

import com.surya.jarvis.shared.protocol.ProtocolConstants
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioFrameCodecTest {

    @Test
    fun roundTripPreservesHeaderAndPayload() {
        val pcm = ByteArray(ProtocolConstants.AUDIO_FRAME_PCM_BYTES) { idx -> (idx * 3).toByte() }
        val input = AudioFrame(
            streamType = AudioStreamType.BRAIN_TO_CALLER,
            sequenceNumber = 0x1234ABCDL,
            timestampElapsedMs = 9876543210123L,
            pcm16kLe = pcm,
            endOfTurnHint = true
        )

        val encoded = AudioFrameCodec.encode(input)
        assertEquals(ProtocolConstants.AUDIO_PACKET_BYTES, encoded.size)

        val decoded = AudioFrameCodec.decodeOrNull(encoded)
        assertNotNull(decoded)
        assertEquals(AudioStreamType.BRAIN_TO_CALLER, decoded!!.streamType)
        assertEquals(0x1234ABCDL, decoded.sequenceNumber)
        assertEquals(9876543210123L, decoded.timestampElapsedMs)
        assertTrue(decoded.endOfTurnHint)
        assertArrayEquals(pcm, decoded.pcm16kLe)
    }

    @Test
    fun decodeRejectsWrongLengthMagicVersionAndStream() {
        val valid = AudioFrameCodec.encode(
            AudioFrame(
                streamType = AudioStreamType.CALLER_TO_BRAIN,
                sequenceNumber = 7L,
                timestampElapsedMs = 100L,
                pcm16kLe = ByteArray(ProtocolConstants.AUDIO_FRAME_PCM_BYTES),
                endOfTurnHint = false
            )
        )
        assertFalse(AudioFrameCodec.decodeOrNull(valid)!!.endOfTurnHint)

        assertNull(AudioFrameCodec.decodeOrNull(ByteArray(100)))

        val badMagic = valid.copyOf().apply { this[0] = 0x00 }
        assertNull(AudioFrameCodec.decodeOrNull(badMagic))

        val badVersion = valid.copyOf().apply { this[2] = 0x20 }
        assertNull(AudioFrameCodec.decodeOrNull(badVersion))

        val badStream = valid.copyOf().apply { this[3] = 99 }
        assertNull(AudioFrameCodec.decodeOrNull(badStream))
    }
}
