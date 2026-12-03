package com.surya.jarvis.call

import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.SpeechLanguage
import kotlin.math.max

enum class PromptKind {
    GREETING,
    SCAM_REFUSAL,
    STILL_THERE,
    GOODBYE,
    GOODBYE_PLAIN,
    CALL_BACK_LATER
}

/**
 * Pure Kotlin failure-handling policy, 10s connection watchdog, asset lookup, and M2 live metrics.
 */
object ScreeningPolicy {

    data class AutoScreenDecision(
        val shouldAutoScreen: Boolean,
        val statusNote: String
    )

    fun evaluateAutoScreenEligibility(
        autoScreenEnabled: Boolean,
        isEmergency: Boolean,
        isSkippedContact: Boolean,
        contactDisplayName: String?,
        hasNetwork: Boolean,
        hasApiKey: Boolean
    ): AutoScreenDecision {
        return when {
            isEmergency -> AutoScreenDecision(false, "Emergency call — screening bypassed")
            isSkippedContact -> AutoScreenDecision(
                false,
                "Known contact (${contactDisplayName ?: "Contact"}) — normal ring"
            )
            !autoScreenEnabled -> AutoScreenDecision(false, "Auto-screen disabled — normal ring")
            !hasNetwork -> AutoScreenDecision(false, "No network connection — normal ring")
            !hasApiKey -> AutoScreenDecision(false, "Gemini API key not set — normal ring")
            else -> AutoScreenDecision(true, "Eligible for Jarvis screening")
        }
    }

    fun languageSuffix(language: SpeechLanguage): String = when (language) {
        SpeechLanguage.TAMIL -> "ta"
        SpeechLanguage.TANGLISH -> "tanglish"
        SpeechLanguage.ENGLISH_IN, SpeechLanguage.AUTO -> "en"
    }

    fun modeSlug(mode: GreetingMode): String = when (mode) {
        GreetingMode.DEFAULT, GreetingMode.CUSTOM -> "default"
        GreetingMode.DELIVERY -> "delivery"
        GreetingMode.IN_MEETING -> "in_meeting"
        GreetingMode.ANTI_SPAM -> "anti_spam"
    }

    fun assetPath(kind: PromptKind, mode: GreetingMode, language: SpeechLanguage): String {
        val lang = languageSuffix(language)
        return when (kind) {
            PromptKind.GREETING -> "greetings/greeting_${modeSlug(mode)}_$lang.wav"
            PromptKind.SCAM_REFUSAL -> "greetings/scam_refusal_$lang.wav"
            PromptKind.STILL_THERE -> "greetings/still_there_$lang.wav"
            PromptKind.GOODBYE -> "greetings/goodbye_$lang.wav"
            PromptKind.GOODBYE_PLAIN -> "greetings/goodbye_plain_$lang.wav"
            PromptKind.CALL_BACK_LATER -> "greetings/call_back_later_$lang.wav"
        }
    }

    /**
     * Resolves the Gemini Live voice matching the language of the cached greeting played.
     * In AUTO mode, uses the voice corresponding to the greeting language actually selected by languageSuffix(AUTO).
     */
    fun resolveLiveVoice(
        language: SpeechLanguage,
        voiceEnglish: String = DEFAULT_VOICE_EN,
        voiceTamil: String = DEFAULT_VOICE_TA,
        voiceTanglish: String = DEFAULT_VOICE_TANGLISH
    ): String {
        return when (languageSuffix(language)) {
            "ta" -> voiceTamil.ifBlank { DEFAULT_VOICE_TA }
            "tanglish" -> voiceTanglish.ifBlank { DEFAULT_VOICE_TANGLISH }
            else -> voiceEnglish.ifBlank { DEFAULT_VOICE_EN }
        }
    }

    const val DEFAULT_VOICE_EN = "Charon"
    const val DEFAULT_VOICE_TA = "Kore"
    const val DEFAULT_VOICE_TANGLISH = "Kore"
}

class ConnectionWatchdog(private val timeoutMs: Long = 10_000L) {
    private var lastServerActivityMs: Long = 0L
    private var awaitingServerResponse: Boolean = false

    fun onConnectStarted(nowMs: Long) {
        lastServerActivityMs = nowMs
        awaitingServerResponse = false
    }

    fun onCallerActivity(nowMs: Long) {
        if (!awaitingServerResponse) {
            lastServerActivityMs = nowMs
        }
        awaitingServerResponse = true
    }

    fun onServerActivity(nowMs: Long) {
        lastServerActivityMs = nowMs
    }

    fun onTurnComplete() {
        awaitingServerResponse = false
    }

    fun isTimedOut(nowMs: Long): Boolean {
        if (!awaitingServerResponse) return false
        return (nowMs - lastServerActivityMs) >= timeoutMs
    }
}

class TurnLatencyTracker {
    @Volatile
    private var callerStoppedAtMs: Long? = null

    fun markCallerStopped(nowMs: Long) {
        callerStoppedAtMs = nowMs
    }

    fun markFirstJarvisAudio(nowMs: Long): Long? {
        val start = callerStoppedAtMs ?: return null
        callerStoppedAtMs = null
        return max(0L, nowMs - start)
    }
}

class LeakageStats {
    var frames: Int = 0
        private set
    private var sumRms: Double = 0.0
    var maxRms: Double = 0.0
        private set

    val avgRms: Double
        get() = if (frames > 0) sumRms / frames else 0.0

    fun record(rms: Double) {
        frames++
        sumRms += rms
        if (rms > maxRms) maxRms = rms
    }

    fun reset() {
        frames = 0
        sumRms = 0.0
        maxRms = 0.0
    }
}
