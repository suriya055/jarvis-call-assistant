package com.surya.jarvis.call

import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.SpeechLanguage
import java.util.concurrent.atomic.AtomicBoolean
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

    data class ManualScreenDecision(
        val shouldStartScreening: Boolean,
        val statusNote: String
    )

    fun evaluateManualScreenEligibility(
        hasNetwork: Boolean,
        hasApiKey: Boolean,
        alreadyTakenOver: Boolean
    ): ManualScreenDecision {
        return when {
            alreadyTakenOver -> ManualScreenDecision(
                false,
                "Screening is disabled for this call after Take Over"
            )
            !hasNetwork -> ManualScreenDecision(
                false,
                "No network connection — call was not answered; Jarvis screening requires internet"
            )
            !hasApiKey -> ManualScreenDecision(
                false,
                "Gemini API key not set — call was not answered; add it in Settings"
            )
            else -> ManualScreenDecision(true, "Eligible for Jarvis screening")
        }
    }

    fun runIfManualScreenEligible(
        hasNetwork: Boolean,
        hasApiKey: Boolean,
        alreadyTakenOver: Boolean,
        onEligible: () -> Unit
    ): ManualScreenDecision {
        val decision = evaluateManualScreenEligibility(hasNetwork, hasApiKey, alreadyTakenOver)
        if (decision.shouldStartScreening) onEligible()
        return decision
    }

    fun shouldForwardAudioToGemini(
        halfDuplexEnabled: Boolean,
        jarvisIsPlaying: Boolean,
        bargeInDetected: Boolean
    ): Boolean = !halfDuplexEnabled || !jarvisIsPlaying || bargeInDetected

    fun detectAutoLanguage(firstCallerUtterance: String): SpeechLanguage {
        if (firstCallerUtterance.any {
                Character.UnicodeBlock.of(it) == Character.UnicodeBlock.TAMIL
            }
        ) {
            return SpeechLanguage.TAMIL
        }

        val words = firstCallerUtterance.lowercase()
            .split(Regex("[^a-z]+"))
            .filter { it.isNotEmpty() }
            .toSet()
        val tanglishMarkers = setOf(
            "aama", "aamaam", "anga", "enna", "epdi", "eppadi", "inga",
            "iruka", "irukanga", "irukenga", "irukkinga", "irukkom", "irukku",
            "irukken", "illa", "la", "le", "naan", "neenga", "panna", "pannunga",
            "panra", "panranga", "panreenga", "panren", "sollu", "sollunga",
            "unga", "ungal", "vantha", "vanthachu", "vanthirukku", "vanthuruku",
            "varum", "vandhachu", "vandhirukku", "vandhuruku", "venum"
        )
        val commonEnglishWords = setOf(
            "amazon", "app", "at", "call", "company", "delivery", "for", "from",
            "gate", "hello", "hi", "is", "leave", "message", "order", "parcel",
            "please", "security", "sir", "swiggy", "the", "with", "zomato"
        )
        return if (words.any { it in tanglishMarkers } &&
            words.any { it in commonEnglishWords }
        ) {
            SpeechLanguage.TANGLISH
        } else {
            SpeechLanguage.ENGLISH_IN
        }
    }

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

    fun greetingText(mode: GreetingMode, language: SpeechLanguage): String {
        val effectiveMode = if (mode == GreetingMode.CUSTOM) GreetingMode.DEFAULT else mode
        val lang = languageSuffix(language)
        return when (effectiveMode to lang) {
            GreetingMode.DEFAULT to "en" ->
                "Hello, this is Jarvis, an AI assistant answering this call. May I ask who is calling and what it is regarding?"
            GreetingMode.DEFAULT to "ta" ->
                "வணக்கம், நான் ஜார்விஸ், ஒரு AI உதவியாளர் இந்த அழைப்பை ஏற்றுப் பேசுகிறேன். யார் பேசுகிறீர்கள், என்ன விஷயம் என்று சொல்ல முடியுமா?"
            GreetingMode.DEFAULT to "tanglish" ->
                "வணக்கம், நான் ஜார்விஸ், ஒரு AI அசிஸ்டன்ட் இந்த call-ஐ எடுத்துப் பேசுறேன். யாரு பேசுறீங்க, என்ன விஷயம்னு சொல்லுங்க?"
            GreetingMode.DELIVERY to "en" ->
                "Hello, this is Jarvis, an AI assistant. Is this a delivery? Which app or company is it from?"
            GreetingMode.DELIVERY to "ta" ->
                "வணக்கம், நான் ஜார்விஸ், ஒரு AI உதவியாளர். இது டெலிவரி அழைப்பா? எந்த ஆப் அல்லது நிறுவனத்திலிருந்து வருகிறது?"
            GreetingMode.DELIVERY to "tanglish" ->
                "வணக்கம், நான் ஜார்விஸ், ஒரு AI அசிஸ்டன்ட். இது delivery call-ஆ? எந்த app இல்லைன்னா company-ல இருந்து?"
            GreetingMode.IN_MEETING to "en" ->
                "Hello, this is Jarvis, an AI assistant answering this call. They are in a meeting right now. Please leave a short message and I will pass it on."
            GreetingMode.IN_MEETING to "ta" ->
                "வணக்கம், நான் ஜார்விஸ், ஒரு AI உதவியாளர் இந்த அழைப்பை ஏற்றுப் பேசுகிறேன். அவர்கள் இப்போது மீட்டிங்கில் இருக்கிறார்கள். சுருக்கமாகத் தகவல் சொன்னால் நான் தெரிவிக்கிறேன்."
            GreetingMode.IN_MEETING to "tanglish" ->
                "வணக்கம், நான் ஜார்விஸ், ஒரு AI அசிஸ்டன்ட் இந்த call-ஐ எடுத்துப் பேசுறேன். அவங்க இப்போ meeting-ல இருக்காங்க. Short-ஆ message சொல்லுங்க, நான் pass பண்ணிடுறேன்."
            GreetingMode.ANTI_SPAM to "en" ->
                "Hello, this is Jarvis, an AI assistant screening this call. Please state your name and clear purpose in one sentence."
            GreetingMode.ANTI_SPAM to "ta" ->
                "வணக்கம், நான் ஜார்விஸ், ஒரு AI உதவியாளர் இந்த அழைப்பைச் சரிபார்க்கிறேன். உங்கள் பெயரையும் காரணத்தையும் ஒரே வரியில் சொல்லுங்கள்."
            GreetingMode.ANTI_SPAM to "tanglish" ->
                "வணக்கம், நான் ஜார்விஸ், ஒரு AI அசிஸ்டன்ட் இந்த call-ஐ screen பண்றேன். உங்க பேரும் காரணமும் ஒரே line-ல சொல்லுங்க."
            else -> error("Unsupported greeting mode/language: $effectiveMode/$lang")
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
    private var timeoutCount: Int = 0

    enum class TimeoutAction {
        NONE,
        PLAY_STILL_THERE,
        END_CALL
    }

    fun reset(nowMs: Long) {
        lastServerActivityMs = nowMs
        awaitingServerResponse = false
        timeoutCount = 0
    }

    fun onUtteranceForwarded(nowMs: Long, audioFramesForwarded: Int): Boolean {
        if (audioFramesForwarded <= 0) return false
        lastServerActivityMs = nowMs
        awaitingServerResponse = true
        return true
    }

    fun onServerActivity(nowMs: Long) {
        if (awaitingServerResponse) {
            lastServerActivityMs = nowMs
            timeoutCount = 0
        }
    }

    fun onTurnComplete() {
        awaitingServerResponse = false
    }

    fun onRecoveryPromptDrained(nowMs: Long) {
        lastServerActivityMs = nowMs
        awaitingServerResponse = true
    }

    fun isTimedOut(nowMs: Long): Boolean {
        if (!awaitingServerResponse) return false
        return (nowMs - lastServerActivityMs) >= timeoutMs
    }

    fun takeTimeoutAction(nowMs: Long): TimeoutAction {
        if (!isTimedOut(nowMs)) return TimeoutAction.NONE
        awaitingServerResponse = false
        timeoutCount++
        return if (timeoutCount == 1) TimeoutAction.PLAY_STILL_THERE else TimeoutAction.END_CALL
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

class PlaybackRmsMonitor(private val reportIntervalMs: Long = 1_000L) {

    data class Snapshot(
        val playbackFrames: Int,
        val playbackAverageRms: Double,
        val playbackMaxRms: Double,
        val silentFrames: Int,
        val silentAverageRms: Double,
        val silentMaxRms: Double
    )

    private class Accumulator {
        var frames: Int = 0
        var sumRms: Double = 0.0
        var maxRms: Double = 0.0

        fun record(rms: Double) {
            frames++
            sumRms += rms
            maxRms = max(maxRms, rms)
        }

        fun average(): Double = if (frames == 0) 0.0 else sumRms / frames
        fun reset() {
            frames = 0
            sumRms = 0.0
            maxRms = 0.0
        }
    }

    private val playback = Accumulator()
    private val silent = Accumulator()
    private var windowStartedAtMs: Long? = null

    @Volatile
    var measuredPlaybackRms: Double = 0.0
        private set

    @Synchronized
    fun record(rms: Double, jarvisPlaying: Boolean, nowMs: Long): Snapshot? {
        if (windowStartedAtMs == null) {
            windowStartedAtMs = nowMs
        }
        if (jarvisPlaying) playback.record(rms) else silent.record(rms)

        val startedAt = windowStartedAtMs ?: nowMs
        if (nowMs - startedAt < reportIntervalMs) return null

        val snapshot = Snapshot(
            playbackFrames = playback.frames,
            playbackAverageRms = playback.average(),
            playbackMaxRms = playback.maxRms,
            silentFrames = silent.frames,
            silentAverageRms = silent.average(),
            silentMaxRms = silent.maxRms
        )
        if (playback.frames > 0) {
            measuredPlaybackRms = snapshot.playbackAverageRms
        }
        playback.reset()
        silent.reset()
        windowStartedAtMs = nowMs
        return snapshot
    }
}

internal class CachedGreetingPlaybackGate {
    private val claimed = AtomicBoolean(false)

    fun claim(): Boolean = claimed.compareAndSet(false, true)
}
