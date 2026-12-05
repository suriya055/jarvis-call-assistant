package com.surya.jarvis

import com.surya.jarvis.cloud.EngineEvent
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.LiveSpeechEngine
import com.surya.jarvis.cloud.SessionConfig
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.call.ScreeningSessionBootstrap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiLiveSessionBootstrapTest {

    @Test
    fun sharedBootstrapConnectsAndSeedsGreetingOnlyAfterConnected() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val engine = FakeEngine()
        val greeting = "Hello, this is Jarvis. Who is calling?"
        val config = ScreeningSessionBootstrap.buildConfig(
            apiKey = "test-key",
            modelId = "gemini-2.5-flash-native-audio-preview-12-2025",
            ownerName = "Test Owner",
            language = SpeechLanguage.AUTO,
            greetingMode = GreetingMode.DEFAULT,
            voiceName = "Charon",
            customMissionText = "",
            halfDuplexGateEnabled = true
        )

        try {
            val job = ScreeningSessionBootstrap.start(
                scope = scope,
                engine = engine,
                config = config,
                greetingText = greeting
            ) {}

            assertEquals(config, engine.connectedConfig)
            assertTrue(engine.connectedConfig?.halfDuplexGateEnabled == true)
            assertEquals(listOf("connect"), engine.callOrder)
            engine.emit(EngineEvent.Connected)

            assertEquals(listOf("connect", "seed", "replay", "connected"), engine.callOrder)
            assertEquals(listOf(greeting), engine.modelTurns)
            val seed = JSONObject(engine.lastSeedJson!!)
                .getJSONObject("clientContent")
            assertFalse(seed.getBoolean("turnComplete"))
            assertEquals("model", seed.getJSONArray("turns").getJSONObject(0).getString("role"))

            engine.emit(EngineEvent.Connected)
            assertEquals(listOf(greeting), engine.modelTurns)
            engine.emit(EngineEvent.ConnectionRetrying)
            engine.emit(EngineEvent.Connected)
            assertEquals(listOf(greeting, greeting), engine.modelTurns)
            assertEquals(3, engine.callOrder.count { it == "replay" })
            job.cancel()
        } finally {
            scope.cancel()
        }
    }

    private class FakeEngine : LiveSpeechEngine {
        private val eventBus = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 4)
        override val events: Flow<EngineEvent> = eventBus
        val callOrder = mutableListOf<String>()
        val modelTurns = mutableListOf<String>()
        var connectedConfig: SessionConfig? = null
        var lastSeedJson: String? = null

        override fun connect(config: SessionConfig) {
            connectedConfig = config
            callOrder += "connect"
        }

        override fun sendModelTurn(text: String) {
            modelTurns += text
            lastSeedJson = com.surya.jarvis.cloud.GeminiLiveProtocol.buildModelTurnJson(text)
            callOrder += "seed"
        }

        override fun replayBufferedCallerAudio() {
            callOrder += "replay"
        }

        suspend fun emit(event: EngineEvent) {
            eventBus.emit(event)
            if (event == EngineEvent.Connected) callOrder += "connected"
        }

        override fun sendAudio(pcm16k: ByteArray, length: Int) = Unit
        override fun sendText(text: String) = Unit
        override fun sendToolResponse(callId: String, name: String, resultJson: JSONObject) = true
        override fun interrupt() = Unit
        override fun close(reason: String) = Unit
    }
}
