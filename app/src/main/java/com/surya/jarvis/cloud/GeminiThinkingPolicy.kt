package com.surya.jarvis.cloud

object GeminiThinkingPolicy {
    const val FALLBACK_WINDOW_MS = 3_000L
    const val STALLED_UTTERANCE_WINDOW_MS = 8_000L

    fun shouldAddConfig(config: SessionConfig): Boolean =
        config.reduceGeminiThinking &&
            config.modelId.contains("gemini-2.5-flash-native-audio", ignoreCase = true)

    fun shouldFallback(
        config: SessionConfig,
        setupRejected: Boolean,
        elapsedMs: Long,
        alreadyAttempted: Boolean
    ): Boolean =
        shouldAddConfig(config) &&
            !alreadyAttempted &&
            (setupRejected || elapsedMs < FALLBACK_WINDOW_MS)

    fun shouldFallbackForStalledUtterance(
        config: SessionConfig,
        audioForwarded: Boolean,
        elapsedMs: Long,
        serverMessageReceived: Boolean,
        alreadyAttempted: Boolean,
        sendQueueEmpty: Boolean = true,
        networkHealthy: Boolean = true
    ): Boolean =
        shouldAddConfig(config) &&
            audioForwarded &&
            elapsedMs >= STALLED_UTTERANCE_WINDOW_MS &&
            !serverMessageReceived &&
            sendQueueEmpty &&
            networkHealthy &&
            !alreadyAttempted
}
