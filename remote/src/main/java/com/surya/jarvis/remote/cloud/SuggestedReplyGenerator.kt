package com.surya.jarvis.remote.cloud

import com.surya.jarvis.remote.offline.PocoReplyLanguagePolicy
import com.surya.jarvis.shared.model.CallCategory
import com.surya.jarvis.shared.model.GreetingMode
import com.surya.jarvis.shared.model.SpeechLanguage

/**
 * 100% local Suggested Reply chip provider (Local LLM suggestions[] -> clean language defaults).
 * Never emits Romanized Tanglish chips.
 */
object SuggestedReplyGenerator {

    fun defaultChipsFor(
        category: CallCategory,
        mode: GreetingMode,
        language: SpeechLanguage
    ): List<String> = if (PocoReplyLanguagePolicy.isTamilUnicodeMode(language)) {
        PocoReplyLanguagePolicy.defaultTamilUnicodeChipsFor(category, mode)
    } else {
        PocoReplyLanguagePolicy.defaultEnglishChipsFor(category, mode)
    }

    suspend fun suggestRepliesOffline(
        callerTranscript: String,
        mode: GreetingMode,
        category: CallCategory,
        language: SpeechLanguage,
        localLlmSuggester: (suspend () -> List<String>?)? = null
    ): List<String> {
        val targetLang = PocoReplyLanguagePolicy.resolveReplyLanguage(language)
        val fallback = defaultChipsFor(category, mode, targetLang)
        if (callerTranscript.isBlank()) return fallback
        val llmChips = runCatching { localLlmSuggester?.invoke() }.getOrNull()
        return if (llmChips.isNullOrEmpty()) {
            fallback
        } else {
            PocoReplyLanguagePolicy.sanitizeSuggestions(llmChips, targetLang, category, mode)
        }
    }
}
