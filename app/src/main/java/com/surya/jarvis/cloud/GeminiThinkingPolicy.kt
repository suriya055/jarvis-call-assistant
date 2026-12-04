package com.surya.jarvis.cloud

object GeminiThinkingPolicy {
    const val FALLBACK_WINDOW_MS = 3_000L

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
}
