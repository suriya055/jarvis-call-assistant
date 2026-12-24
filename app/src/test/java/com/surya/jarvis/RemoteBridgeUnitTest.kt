package com.surya.jarvis

import com.surya.jarvis.audio.AudioConfig
import com.surya.jarvis.audio.CallAudioPlayer
import com.surya.jarvis.audio.PlaybackQueueDrainGate
import com.surya.jarvis.bridge.RemoteBrainSpeechEngine
import com.surya.jarvis.data.ScreeningEngineMode
import com.surya.jarvis.shared.audio.AudioFrame
import com.surya.jarvis.shared.audio.AudioFrameCodec
import com.surya.jarvis.shared.audio.AudioStreamType
import com.surya.jarvis.shared.audio.BoundedAudioFrameQueue
import com.surya.jarvis.shared.audio.PcmChunkFramer
import com.surya.jarvis.shared.model.GreetingMode
import com.surya.jarvis.shared.model.RemoteCommandType
import com.surya.jarvis.shared.protocol.BridgeControlMessage
import com.surya.jarvis.shared.protocol.ProtocolConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteBridgeUnitTest {

    @Test
    fun bridgeFramerAndBoundedQueueDropOldestFramesUnderBackpressure() {
        val framer = PcmChunkFramer()
        val queue = BoundedAudioFrameQueue<ByteArray>(capacity = ProtocolConstants.AUDIO_QUEUE_CAPACITY_FRAMES)

        // Feed 30 frames worth of 320-sample (640B) chunks
        repeat(30) { idx ->
            val chunk = ByteArray(ProtocolConstants.AUDIO_FRAME_PCM_BYTES) { idx.toByte() }
            val frames = framer.push(chunk)
            assertEquals(1, frames.size)
            val pkt = AudioFrameCodec.encode(
                AudioFrame(
                    streamType = AudioStreamType.CALLER_TO_BRAIN,
                    sequenceNumber = idx.toLong(),
                    timestampElapsedMs = idx * 20L,
                    pcm16kLe = frames[0]
                )
            )
            queue.enqueue(pkt)
        }

        val stats = queue.stats()
        assertEquals(ProtocolConstants.AUDIO_QUEUE_CAPACITY_FRAMES, stats.queuedFrames)
        assertEquals(5L, stats.droppedStaleTotal)

        val oldestRemaining = AudioFrameCodec.decodeOrNull(queue.poll()!!)!!
        assertEquals(5L, oldestRemaining.sequenceNumber)
    }

    @Test
    fun bridgeControlAndEngineModeSupportRemoteCommandsAndTimeouts() {
        assertEquals(ScreeningEngineMode.REMOTE_BRAIN, ScreeningEngineMode.fromName("CLOUD_GEMINI"))
        assertEquals(6_000L, ProtocolConstants.BRAIN_READY_TIMEOUT_MS)

        val switchCmd = BridgeControlMessage.parseOrNull(
            BridgeControlMessage.RemoteCommand(
                callId = "call-1",
                command = RemoteCommandType.SWITCH_MODE,
                greetingMode = GreetingMode.DELIVERY
            ).toJson()
        ) as BridgeControlMessage.RemoteCommand
        assertEquals(RemoteCommandType.SWITCH_MODE, switchCmd.command)
        assertEquals(GreetingMode.DELIVERY, switchCmd.greetingMode)
    }

    @Test
    fun telephonyPlayerTargets16kMonoForRemoteBrainAndDrainGateRecoversFromStalledHead() {
        val primary = CallAudioPlayer.preferredTelephonyConfigs().first()
        assertEquals(16_000, primary.sampleRateHz)
        assertEquals(1, primary.channels)
        assertEquals(AudioConfig.SAMPLE_RATE_HZ, ProtocolConstants.SAMPLE_RATE_HZ)
        assertEquals(512, ProtocolConstants.DOWNLINK_QUEUE_CAPACITY_FRAMES)

        val gate = PlaybackQueueDrainGate(drainGraceMs = 160L, stallFallbackMs = 450L)
        gate.onAudioQueued(0L)
        assertFalse(gate.onQueueDrained(queueEmpty = true, writerIdle = true, nowMs = 1_000L, playbackHeadReachedEnd = false))
        assertFalse(gate.onQueueDrained(queueEmpty = true, writerIdle = true, nowMs = 1_400L, playbackHeadReachedEnd = false))
        assertTrue(gate.onQueueDrained(queueEmpty = true, writerIdle = true, nowMs = 1_460L, playbackHeadReachedEnd = false))
    }

    @Test
    fun transientConnectErrorsTriggerRingWindowRetriesWhileAuthErrorsFailFast() {
        assertTrue(RemoteBrainSpeechEngine.isTransientConnectFailure("Failed to connect to /192.168.1.12:8765"))
        assertTrue(RemoteBrainSpeechEngine.isTransientConnectFailure("java.net.ConnectException: ECONNREFUSED"))
        assertTrue(RemoteBrainSpeechEngine.isTransientConnectFailure("Socket timed out"))
        assertFalse(RemoteBrainSpeechEngine.isTransientConnectFailure("Bridge auth rejected by POCO"))
        assertFalse(RemoteBrainSpeechEngine.isTransientConnectFailure("POCO pairing invalid token"))
        assertFalse(RemoteBrainSpeechEngine.isTransientConnectFailure("POCO device not paired"))
    }
}
