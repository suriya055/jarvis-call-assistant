package com.surya.jarvis

import com.surya.jarvis.call.GeminiSetupPreflight
import com.surya.jarvis.cloud.EngineEvent
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.LiveSpeechEngine
import com.surya.jarvis.cloud.SessionConfig
import com.surya.jarvis.cloud.SpeechLanguage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiSetupPreflightTest {

    @Test
    fun rejectsInvalidModelBeforeAnswerOrMute() = runBlocking {
        val engine = FakeEngine { emit(EngineEvent.Error("Gemini server error (404): model not found")) }
        val result = GeminiSetupPreflight().await(
            engine,
            config,
            timeoutMs = 100
        )
        val actions = mutableListOf<String>()

        assertEquals(GeminiSetupPreflight.Outcome.INVALID_MODEL, result.outcome)
        assertFalse(
            GeminiSetupPreflight.applyIfConnected(result, isRinging = true, onAnswer = {
                actions += "answer"
            }, onMuteAndStart = {
                actions += "mute"
            })
        )
        assertTrue(actions.isEmpty())
    }

    @Test
    fun classifiesInvalidKeyAndPreservesRedactedCloseCodeAndReason() = runBlocking {
        val invalidKey = GeminiSetupPreflight().await(
            FakeEngine { emit(EngineEvent.Error("Gemini server error (403): API key invalid")) },
            config,
            timeoutMs = 100
        )
        assertEquals(GeminiSetupPreflight.Outcome.INVALID_KEY, invalidKey.outcome)
        assertFalse(invalidKey.message().contains(config.apiKey))

        val closed = GeminiSetupPreflight().await(
            FakeEngine { emit(EngineEvent.Closed("code=1008 policy violation")) },
            config,
            timeoutMs = 100
        )
        assertEquals(GeminiSetupPreflight.Outcome.CLOSED, closed.outcome)
        assertTrue(closed.message().contains("code=1008"))
        assertTrue(closed.message().contains("policy violation"))
    }

    @Test
    fun timeoutDoesNotAnswerOrMuteEitherAutoOrManualScreenRequest() = runBlocking {
        val engine = FakeEngine { }
        val result = GeminiSetupPreflight().await(engine, config, timeoutMs = 20)
        val actions = mutableListOf<String>()

        assertEquals(GeminiSetupPreflight.Outcome.TIMEOUT, result.outcome)
        assertFalse(
            GeminiSetupPreflight.applyIfConnected(result, isRinging = true, onAnswer = {
                actions += "answer"
            }, onMuteAndStart = {
                actions += "mute"
            })
        )
        assertFalse(
            GeminiSetupPreflight.applyIfConnected(result, isRinging = false, onAnswer = {
                actions += "answer"
            }, onMuteAndStart = {
                actions += "mute"
            })
        )
        assertTrue(actions.isEmpty())
    }

    @Test
    fun setupCompleteAllowsAutoAndManualScreenPathsToProceed() = runBlocking {
        val engine = FakeEngine { emit(EngineEvent.Connected) }
        val result = GeminiSetupPreflight().await(engine, config, timeoutMs = 100)
        val actions = mutableListOf<String>()

        assertEquals(GeminiSetupPreflight.Outcome.CONNECTED, result.outcome)
        assertTrue(
            GeminiSetupPreflight.applyIfConnected(result, isRinging = true, onAnswer = {
                actions += "answer"
            }, onMuteAndStart = {
                actions += "mute-and-start"
            })
        )
        assertTrue(
            GeminiSetupPreflight.applyIfConnected(result, isRinging = false, onAnswer = {
                actions += "unexpected-answer"
            }, onMuteAndStart = {
                actions += "mute-and-start"
            })
        )
        assertEquals(listOf("answer", "mute-and-start", "mute-and-start"), actions)
    }

    private class FakeEngine(
        private val onConnect: FakeEngine.() -> Unit
    ) : LiveSpeechEngine {
        private val eventBus = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 8)
        override val events: Flow<EngineEvent> = eventBus

        override fun connect(config: SessionConfig) {
            onConnect()
        }

        fun emit(event: EngineEvent) = eventBus.tryEmit(event)

        override fun sendModelTurn(text: String) = Unit
        override fun sendAudio(pcm16k: ByteArray, length: Int) = Unit
        override fun sendText(text: String) = Unit
        override fun sendToolResponse(callId: String, name: String, resultJson: JSONObject) = Unit
        override fun interrupt() = Unit
        override fun close(reason: String) = Unit
    }

    companion object {
        private val config = SessionConfig(
            apiKey = "test-key",
            modelId = "gemini-2.5-flash-native-audio-preview-12-2025",
            ownerName = "Test",
            language = SpeechLanguage.AUTO,
            greetingMode = GreetingMode.DEFAULT
        )
    }
}
