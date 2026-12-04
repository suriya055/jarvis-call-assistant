package com.surya.jarvis

import com.surya.jarvis.audio.PlaybackQueueDrainGate
import com.surya.jarvis.call.BargeInController
import com.surya.jarvis.call.ScreeningPolicy
import com.surya.jarvis.cloud.LiveSpeechEngine
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackDrainTest {

    @Test
    fun cachedGreetingDrainUnblocksCallerAudioForwarding() {
        val bargeIn = BargeInController()
        val drainGate = PlaybackQueueDrainGate(drainGraceMs = 0)
        val fakePlayer = FakePlayer(drainGate) { bargeIn.onPlaybackStopped() }

        fakePlayer.playCachedGreeting { bargeIn.onPlaybackStarted() }
        assertFalse(shouldForward(bargeIn))

        fakePlayer.drain()

        assertFalse(bargeIn.isJarvisSpeaking)
        val engine = FakeEngine()
        if (shouldForward(bargeIn)) engine.sendAudio(byteArrayOf(1, 2), 2)
        assertEquals(1, engine.forwardedAudioCalls)
    }

    @Test
    fun drainWaitsForQueueAndWriterToBecomeIdleAndFiresOnlyOnce() {
        val gate = PlaybackQueueDrainGate(drainGraceMs = 100L)
        gate.onAudioQueued()

        assertFalse(gate.onQueueDrained(queueEmpty = false, writerIdle = true, nowMs = 100L))
        assertFalse(gate.onQueueDrained(queueEmpty = true, writerIdle = false, nowMs = 110L))
        assertFalse(gate.onQueueDrained(queueEmpty = true, writerIdle = true, nowMs = 120L))
        assertTrue(gate.onQueueDrained(queueEmpty = true, writerIdle = true, nowMs = 220L))
        assertFalse(gate.onQueueDrained(queueEmpty = true, writerIdle = true, nowMs = 400L))
    }

    private fun shouldForward(bargeIn: BargeInController): Boolean =
        ScreeningPolicy.shouldForwardAudioToGemini(
            halfDuplexEnabled = true,
            jarvisIsPlaying = bargeIn.isJarvisSpeaking,
            bargeInDetected = false
        )

    private class FakePlayer(
        private val drainGate: PlaybackQueueDrainGate,
        private val onDrained: () -> Unit
    ) {
        fun playCachedGreeting(onStarted: () -> Unit) {
            drainGate.onAudioQueued()
            onStarted()
        }

        fun drain() {
            if (drainGate.onQueueDrained(queueEmpty = true, writerIdle = true, nowMs = 1_000L)) {
                onDrained()
            }
        }

    }

    private class FakeEngine : LiveSpeechEngine {
        override val events = kotlinx.coroutines.flow.emptyFlow<com.surya.jarvis.cloud.EngineEvent>()
        var forwardedAudioCalls = 0
            private set

        override fun connect(config: com.surya.jarvis.cloud.SessionConfig) = Unit
        override fun sendModelTurn(text: String) = Unit
        override fun sendAudio(pcm16k: ByteArray, length: Int) {
            forwardedAudioCalls++
        }
        override fun sendText(text: String) = Unit
        override fun sendToolResponse(callId: String, name: String, resultJson: JSONObject) = Unit
        override fun interrupt() = Unit
        override fun close(reason: String) = Unit
    }
}
