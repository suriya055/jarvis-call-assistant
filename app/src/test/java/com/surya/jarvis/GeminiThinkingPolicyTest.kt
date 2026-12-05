package com.surya.jarvis

import com.surya.jarvis.cloud.GeminiThinkingPolicy
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.SessionConfig
import com.surya.jarvis.cloud.SpeechLanguage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiThinkingPolicyTest {

    private val nativeAudioConfig = SessionConfig(
        apiKey = "test-key",
        modelId = "gemini-2.5-flash-native-audio-preview-12-2025",
        ownerName = "Test Owner",
        language = SpeechLanguage.AUTO,
        greetingMode = GreetingMode.DEFAULT,
        reduceGeminiThinking = true
    )

    @Test
    fun retriesWithoutThinkingOnSetupRejectionOrCloseWithinThreeSecondsOnlyOnce() {
        assertTrue(
            GeminiThinkingPolicy.shouldFallback(
                nativeAudioConfig,
                setupRejected = false,
                elapsedMs = 2_999,
                alreadyAttempted = false
            )
        )
        assertTrue(
            GeminiThinkingPolicy.shouldFallback(
                nativeAudioConfig,
                setupRejected = true,
                elapsedMs = 3_000,
                alreadyAttempted = false
            )
        )
        assertFalse(
            GeminiThinkingPolicy.shouldFallback(
                nativeAudioConfig,
                setupRejected = false,
                elapsedMs = 3_000,
                alreadyAttempted = false
            )
        )
        assertFalse(
            GeminiThinkingPolicy.shouldFallback(
                nativeAudioConfig,
                setupRejected = true,
                elapsedMs = 10,
                alreadyAttempted = true
            )
        )
    }

    @Test
    fun doesNotEnableThinkingConfigForUnsupportedModelIds() {
        assertFalse(GeminiThinkingPolicy.shouldAddConfig(nativeAudioConfig.copy(modelId = "gemini-2.0-flash-live-001")))
    }

    @Test
    fun stalledUtteranceFallsBackOnlyAfterEightSecondsWithoutServerMessages() {
        assertTrue(
            GeminiThinkingPolicy.shouldFallbackForStalledUtterance(
                nativeAudioConfig,
                audioForwarded = true,
                elapsedMs = 8_000,
                serverMessageReceived = false,
                alreadyAttempted = false,
                sendQueueEmpty = true,
                networkHealthy = true
            )
        )
        assertFalse(
            GeminiThinkingPolicy.shouldFallbackForStalledUtterance(
                nativeAudioConfig,
                audioForwarded = false,
                elapsedMs = 10_000,
                serverMessageReceived = false,
                alreadyAttempted = false,
                sendQueueEmpty = true,
                networkHealthy = true
            )
        )
        assertFalse(
            GeminiThinkingPolicy.shouldFallbackForStalledUtterance(
                nativeAudioConfig,
                audioForwarded = true,
                elapsedMs = 7_999,
                serverMessageReceived = false,
                alreadyAttempted = false,
                sendQueueEmpty = true,
                networkHealthy = true
            )
        )
        assertFalse(
            GeminiThinkingPolicy.shouldFallbackForStalledUtterance(
                nativeAudioConfig,
                audioForwarded = true,
                elapsedMs = 10_000,
                serverMessageReceived = true,
                alreadyAttempted = false,
                sendQueueEmpty = true,
                networkHealthy = true
            )
        )
        assertFalse(
            GeminiThinkingPolicy.shouldFallbackForStalledUtterance(
                nativeAudioConfig,
                audioForwarded = true,
                elapsedMs = 10_000,
                serverMessageReceived = false,
                alreadyAttempted = true,
                sendQueueEmpty = true,
                networkHealthy = true
            )
        )
        assertFalse(
            GeminiThinkingPolicy.shouldFallbackForStalledUtterance(
                nativeAudioConfig,
                audioForwarded = true,
                elapsedMs = 10_000,
                serverMessageReceived = false,
                alreadyAttempted = false,
                sendQueueEmpty = false,
                networkHealthy = true
            )
        )
        assertFalse(
            GeminiThinkingPolicy.shouldFallbackForStalledUtterance(
                nativeAudioConfig,
                audioForwarded = true,
                elapsedMs = 10_000,
                serverMessageReceived = false,
                alreadyAttempted = false,
                sendQueueEmpty = true,
                networkHealthy = false
            )
        )
    }
}
