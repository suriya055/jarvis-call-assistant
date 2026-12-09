package com.surya.jarvis.call

import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.data.ScreeningEngineMode
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

enum class PromptKind {
    GREETING,
    SCAM_REFUSAL,
    STILL_THERE,
    PLEASE_REPEAT,
    DID_NOT_UNDERSTAND,
    LEAVE_MESSAGE_AFTER_BEEP,
    ONE_MOMENT,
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
        alreadyTakenOver: Boolean,
        offlineModeEnabled: Boolean = false,
        engineMode: ScreeningEngineMode = if (offlineModeEnabled) {
            ScreeningEngineMode.OFFLINE_MESSAGE_ONLY
        } else {
            ScreeningEngineMode.CLOUD_GEMINI
        }
    ): ManualScreenDecision {
        val requiresCloud = engineMode.requiresCloudOnStart && !offlineModeEnabled
        return when {
            alreadyTakenOver -> ManualScreenDecision(
                false,
                "Screening is disabled for this call after Take Over"
            )
            requiresCloud && !hasNetwork -> ManualScreenDecision(
                false,
                "No network connection â€” call was not answered; Jarvis screening requires internet"
            )
            requiresCloud && !hasApiKey -> ManualScreenDecision(
                false,
                "Gemini API key not set â€” call was not answered; add it in Settings"
            )
            else -> ManualScreenDecision(true, "Eligible for Jarvis screening")
        }
    }

    fun runIfManualScreenEligible(
        hasNetwork: Boolean,
        hasApiKey: Boolean,
        alreadyTakenOver: Boolean,
        offlineModeEnabled: Boolean = false,
        engineMode: ScreeningEngineMode = if (offlineModeEnabled) {
            ScreeningEngineMode.OFFLINE_MESSAGE_ONLY
        } else {
            ScreeningEngineMode.CLOUD_GEMINI
        },
        onEligible: () -> Unit
    ): ManualScreenDecision {
        val decision = evaluateManualScreenEligibility(
            hasNetwork = hasNetwork,
            hasApiKey = hasApiKey,
            alreadyTakenOver = alreadyTakenOver,
            offlineModeEnabled = offlineModeEnabled,
            engineMode = engineMode
        )
        if (decision.shouldStartScreening) onEligible()
        return decision
    }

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
        hasApiKey: Boolean,
        offlineModeEnabled: Boolean = false,
        engineMode: ScreeningEngineMode = if (offlineModeEnabled) {
            ScreeningEngineMode.OFFLINE_MESSAGE_ONLY
        } else {
            ScreeningEngineMode.CLOUD_GEMINI
        }
    ): AutoScreenDecision {
        val requiresCloud = engineMode.requiresCloudOnStart && !offlineModeEnabled
        return when {
            isEmergency -> AutoScreenDecision(false, "Emergency call â€” screening bypassed")
            isSkippedContact -> AutoScreenDecision(
                false,
                "Known contact (${contactDisplayName ?: "Contact"}) â€” normal ring"
            )
            !autoScreenEnabled -> AutoScreenDecision(false, "Auto-screen disabled â€” normal ring")
            requiresCloud && !hasNetwork -> AutoScreenDecision(false, "No network connection â€” normal ring")
            requiresCloud && !hasApiKey -> AutoScreenDecision(false, "Gemini API key not set â€” normal ring")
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
            PromptKind.PLEASE_REPEAT -> "greetings/please_repeat_$lang.wav"
            PromptKind.DID_NOT_UNDERSTAND -> "greetings/did_not_understand_$lang.wav"
            PromptKind.LEAVE_MESSAGE_AFTER_BEEP -> "greetings/leave_message_after_beep_$lang.wav"
            PromptKind.ONE_MOMENT -> "greetings/one_moment_$lang.wav"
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
                "à®µà®£à®•à¯à®•à®®à¯, à®¨à®¾à®©à¯ à®œà®¾à®°à¯à®µà®¿à®¸à¯, à®’à®°à¯ AI à®‰à®¤à®µà®¿à®¯à®¾à®³à®°à¯ à®‡à®¨à¯à®¤ à®…à®´à¯ˆà®ªà¯à®ªà¯ˆ à®à®±à¯à®±à¯à®ªà¯ à®ªà¯‡à®šà¯à®•à®¿à®±à¯‡à®©à¯. à®¯à®¾à®°à¯ à®ªà¯‡à®šà¯à®•à®¿à®±à¯€à®°à¯à®•à®³à¯, à®Žà®©à¯à®© à®µà®¿à®·à®¯à®®à¯ à®Žà®©à¯à®±à¯ à®šà¯Šà®²à¯à®² à®®à¯à®Ÿà®¿à®¯à¯à®®à®¾?"
            GreetingMode.DEFAULT to "tanglish" ->
                "à®µà®£à®•à¯à®•à®®à¯, à®¨à®¾à®©à¯ à®œà®¾à®°à¯à®µà®¿à®¸à¯, à®’à®°à¯ AI à®…à®šà®¿à®¸à¯à®Ÿà®©à¯à®Ÿà¯ à®‡à®¨à¯à®¤ call-à® à®Žà®Ÿà¯à®¤à¯à®¤à¯à®ªà¯ à®ªà¯‡à®šà¯à®±à¯‡à®©à¯. à®¯à®¾à®°à¯ à®ªà¯‡à®šà¯à®±à¯€à®™à¯à®•, à®Žà®©à¯à®© à®µà®¿à®·à®¯à®®à¯à®©à¯ à®šà¯Šà®²à¯à®²à¯à®™à¯à®•?"
            GreetingMode.DELIVERY to "en" ->
                "Hello, this is Jarvis, an AI assistant. Is this a delivery? Which app or company is it from?"
            GreetingMode.DELIVERY to "ta" ->
                "à®µà®£à®•à¯à®•à®®à¯, à®¨à®¾à®©à¯ à®œà®¾à®°à¯à®µà®¿à®¸à¯, à®’à®°à¯ AI à®‰à®¤à®µà®¿à®¯à®¾à®³à®°à¯. à®‡à®¤à¯ à®Ÿà¯†à®²à®¿à®µà®°à®¿ à®…à®´à¯ˆà®ªà¯à®ªà®¾? à®Žà®¨à¯à®¤ à®†à®ªà¯ à®…à®²à¯à®²à®¤à¯ à®¨à®¿à®±à¯à®µà®©à®¤à¯à®¤à®¿à®²à®¿à®°à¯à®¨à¯à®¤à¯ à®µà®°à¯à®•à®¿à®±à®¤à¯?"
            GreetingMode.DELIVERY to "tanglish" ->
                "à®µà®£à®•à¯à®•à®®à¯, à®¨à®¾à®©à¯ à®œà®¾à®°à¯à®µà®¿à®¸à¯, à®’à®°à¯ AI à®…à®šà®¿à®¸à¯à®Ÿà®©à¯à®Ÿà¯. à®‡à®¤à¯ delivery call-à®†? à®Žà®¨à¯à®¤ app à®‡à®²à¯à®²à¯ˆà®©à¯à®©à®¾ company-à®² à®‡à®°à¯à®¨à¯à®¤à¯?"
            GreetingMode.IN_MEETING to "en" ->
                "Hello, this is Jarvis, an AI assistant answering this call. They are in a meeting right now. Please leave a short message and I will pass it on."
            GreetingMode.IN_MEETING to "ta" ->
                "à®µà®£à®•à¯à®•à®®à¯, à®¨à®¾à®©à¯ à®œà®¾à®°à¯à®µà®¿à®¸à¯, à®’à®°à¯ AI à®‰à®¤à®µà®¿à®¯à®¾à®³à®°à¯ à®‡à®¨à¯à®¤ à®…à®´à¯ˆà®ªà¯à®ªà¯ˆ à®à®±à¯à®±à¯à®ªà¯ à®ªà¯‡à®šà¯à®•à®¿à®±à¯‡à®©à¯. à®…à®µà®°à¯à®•à®³à¯ à®‡à®ªà¯à®ªà¯‹à®¤à¯ à®®à¯€à®Ÿà¯à®Ÿà®¿à®™à¯à®•à®¿à®²à¯ à®‡à®°à¯à®•à¯à®•à®¿à®±à®¾à®°à¯à®•à®³à¯. à®šà¯à®°à¯à®•à¯à®•à®®à®¾à®•à®¤à¯ à®¤à®•à®µà®²à¯ à®šà¯Šà®©à¯à®©à®¾à®²à¯ à®¨à®¾à®©à¯ à®¤à¯†à®°à®¿à®µà®¿à®•à¯à®•à®¿à®±à¯‡à®©à¯."
            GreetingMode.IN_MEETING to "tanglish" ->
                "à®µà®£à®•à¯à®•à®®à¯, à®¨à®¾à®©à¯ à®œà®¾à®°à¯à®µà®¿à®¸à¯, à®’à®°à¯ AI à®…à®šà®¿à®¸à¯à®Ÿà®©à¯à®Ÿà¯ à®‡à®¨à¯à®¤ call-à® à®Žà®Ÿà¯à®¤à¯à®¤à¯à®ªà¯ à®ªà¯‡à®šà¯à®±à¯‡à®©à¯. à®…à®µà®™à¯à®• à®‡à®ªà¯à®ªà¯‹ meeting-à®² à®‡à®°à¯à®•à¯à®•à®¾à®™à¯à®•. Short-à®† message à®šà¯Šà®²à¯à®²à¯à®™à¯à®•, à®¨à®¾à®©à¯ pass à®ªà®£à¯à®£à®¿à®Ÿà¯à®±à¯‡à®©à¯."
            GreetingMode.ANTI_SPAM to "en" ->
                "Hello, this is Jarvis, an AI assistant screening this call. Please state your name and clear purpose in one sentence."
            GreetingMode.ANTI_SPAM to "ta" ->
                "à®µà®£à®•à¯à®•à®®à¯, à®¨à®¾à®©à¯ à®œà®¾à®°à¯à®µà®¿à®¸à¯, à®’à®°à¯ AI à®‰à®¤à®µà®¿à®¯à®¾à®³à®°à¯ à®‡à®¨à¯à®¤ à®…à®´à¯ˆà®ªà¯à®ªà¯ˆà®šà¯ à®šà®°à®¿à®ªà®¾à®°à¯à®•à¯à®•à®¿à®±à¯‡à®©à¯. à®‰à®™à¯à®•à®³à¯ à®ªà¯†à®¯à®°à¯ˆà®¯à¯à®®à¯ à®•à®¾à®°à®£à®¤à¯à®¤à¯ˆà®¯à¯à®®à¯ à®’à®°à¯‡ à®µà®°à®¿à®¯à®¿à®²à¯ à®šà¯Šà®²à¯à®²à¯à®™à¯à®•à®³à¯."
            GreetingMode.ANTI_SPAM to "tanglish" ->
                "à®µà®£à®•à¯à®•à®®à¯, à®¨à®¾à®©à¯ à®œà®¾à®°à¯à®µà®¿à®¸à¯, à®’à®°à¯ AI à®…à®šà®¿à®¸à¯à®Ÿà®©à¯à®Ÿà¯ à®‡à®¨à¯à®¤ call-à® screen à®ªà®£à¯à®±à¯‡à®©à¯. à®‰à®™à¯à®• à®ªà¯‡à®°à¯à®®à¯ à®•à®¾à®°à®£à®®à¯à®®à¯ à®’à®°à¯‡ line-à®² à®šà¯Šà®²à¯à®²à¯à®™à¯à®•."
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
    const val DEFAULT_VOICE_TA = "Charon"
    const val DEFAULT_VOICE_TANGLISH = "Charon"
}

class ConnectionWatchdog(private val timeoutMs: Long = 10_000L) {
    private val hardNoInboundTimeoutMs = 30_000L
    private val requiredCallerSilenceMs = 3_000L
    private var lastServerActivityMs: Long = 0L
    private var lastCompletedSendMs: Long = 0L
    private var lastCallerSpeechMs: Long = 0L
    private var callerSpeaking = false
    private var lastQueueSizeBytes = 0L
    private var armed = false
    private var stillTherePlayed = false

    enum class TimeoutAction {
        NONE,
        PLAY_STILL_THERE,
        END_CALL
    }

    @Synchronized
    fun reset(nowMs: Long) {
        lastServerActivityMs = nowMs
        lastCompletedSendMs = nowMs
        lastCallerSpeechMs = nowMs
        callerSpeaking = false
        lastQueueSizeBytes = 0L
        armed = false
        stillTherePlayed = false
    }

    @Synchronized
    fun onCallerSpeechStarted(nowMs: Long) {
        callerSpeaking = true
        lastCallerSpeechMs = nowMs
    }

    @Synchronized
    fun onCallerSpeechStopped(nowMs: Long) {
        callerSpeaking = false
        lastCallerSpeechMs = nowMs
    }

    @Synchronized
    fun onSendQueueSizeChanged(nowMs: Long, queueSizeBytes: Long) {
        if (queueSizeBytes < lastQueueSizeBytes && queueSizeBytes == 0L) {
            lastCompletedSendMs = nowMs
        }
        lastQueueSizeBytes = queueSizeBytes.coerceAtLeast(0L)
    }

    @Synchronized
    fun onUtteranceForwarded(
        nowMs: Long,
        audioFramesForwarded: Int,
        queueSizeBytes: Long = lastQueueSizeBytes
    ): Boolean {
        if (audioFramesForwarded <= 0) return false
        if (queueSizeBytes == 0L) lastCompletedSendMs = nowMs
        lastQueueSizeBytes = queueSizeBytes.coerceAtLeast(0L)
        armed = true
        return true
    }

    @Synchronized
    fun onServerActivity(nowMs: Long) {
        lastServerActivityMs = nowMs
    }

    @Synchronized
    fun onTurnComplete() {
        armed = false
    }

    @Synchronized
    fun takeTimeoutAction(
        nowMs: Long,
        queueSizeBytes: Long = lastQueueSizeBytes,
        socketClosed: Boolean = false,
        socketErrored: Boolean = false
    ): TimeoutAction {
        if (!armed) return TimeoutAction.NONE
        if (socketClosed || socketErrored) return TimeoutAction.END_CALL
        if (callerSpeaking || queueSizeBytes > 0L) return TimeoutAction.NONE
        if (nowMs - lastServerActivityMs >= hardNoInboundTimeoutMs) {
            armed = false
            return TimeoutAction.END_CALL
        }

        val lastActivityMs = maxOf(lastServerActivityMs, lastCompletedSendMs)
        val callerSilentMs = nowMs - lastCallerSpeechMs
        if (
            !stillTherePlayed &&
            nowMs - lastActivityMs >= timeoutMs &&
            callerSilentMs >= requiredCallerSilenceMs
        ) {
            stillTherePlayed = true
            return TimeoutAction.PLAY_STILL_THERE
        }
        return TimeoutAction.NONE
    }
}

object GreetingPlaybackPolicy {
    const val INITIAL_BARGE_IN_DISABLED_MS = 3_000L

    fun isBargeInAllowed(
        nowMs: Long,
        greetingStartedAtMs: Long?,
        calibrationReady: Boolean
    ): Boolean =
        calibrationReady &&
            (greetingStartedAtMs == null || nowMs - greetingStartedAtMs >= INITIAL_BARGE_IN_DISABLED_MS)

    fun isCalibrationNoise(vadSpeech: Boolean, playerWriting: Boolean): Boolean =
        !vadSpeech && !playerWriting
}

object PreflightTimeoutPolicy {
    private const val MIN_AUTO_PREFLIGHT_MS = 3_500L
    private const val RING_SAFETY_MARGIN_MS = 500L

    fun autoTimeoutMs(ringDelayMs: Long): Long =
        maxOf(MIN_AUTO_PREFLIGHT_MS, ringDelayMs - RING_SAFETY_MARGIN_MS)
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

/**
 * Pure fake-clock-testable timing policy for offline AI calls: enforces both per-turn silence
 * escalation (preventing a silent caller from holding the line forever) and hard max call cap.
 */
class OfflineIdleSilencePolicy(
    private val idleTurnTimeoutMs: Long = 8_000L,
    private val maxCallDurationMs: Long = 180_000L
) {
    enum class Action { NONE, ADVANCE_SILENCE_TURN, HANGUP_MAX_CALL_LENGTH }

    private var sessionStartedAtMs: Long? = null
    private var idleSinceMs: Long? = null
    private var playbackActive: Boolean = false
    private var callerSpeaking: Boolean = false

    @Synchronized
    fun onSessionStarted(nowMs: Long) {
        sessionStartedAtMs = nowMs
        idleSinceMs = nowMs
    }

    @Synchronized
    fun onPlaybackStarted() {
        playbackActive = true
        idleSinceMs = null
    }

    @Synchronized
    fun onPlaybackDrained(nowMs: Long) {
        playbackActive = false
        if (!callerSpeaking) {
            idleSinceMs = nowMs
        }
    }

    @Synchronized
    fun onCallerSpeechActive(active: Boolean, nowMs: Long) {
        callerSpeaking = active
        if (active) {
            idleSinceMs = null
        } else if (!playbackActive) {
            idleSinceMs = nowMs
        }
    }

    @Synchronized
    fun tick(nowMs: Long): Action {
        val startedAt = sessionStartedAtMs
        if (startedAt != null && nowMs - startedAt >= maxCallDurationMs) {
            return Action.HANGUP_MAX_CALL_LENGTH
        }
        if (playbackActive || callerSpeaking) return Action.NONE
        val idleStart = idleSinceMs ?: return Action.NONE
        if (nowMs - idleStart >= idleTurnTimeoutMs) {
            idleSinceMs = null
            return Action.ADVANCE_SILENCE_TURN
        }
        return Action.NONE
    }
}

object OfflineEngineFallbackPolicy {
    enum class Action { PROCEED_OFFLINE_AI, FALLBACK_TO_MESSAGE_TAKER }

    fun decideStart(modelReady: Boolean): Action =
        if (modelReady) Action.PROCEED_OFFLINE_AI else Action.FALLBACK_TO_MESSAGE_TAKER

    fun decideAfterPreflight(connected: Boolean): Action =
        if (connected) Action.PROCEED_OFFLINE_AI else Action.FALLBACK_TO_MESSAGE_TAKER
}

object MidCallFailurePolicy {
    enum class Action {
        FALLBACK_TO_OFFLINE_AI,
        FALLBACK_TO_MESSAGE_TAKER,
        HANG_UP_CALL_BACK_LATER
    }

    fun decide(
        engineMode: ScreeningEngineMode,
        isCloudEngine: Boolean,
        offlineModelReady: Boolean
    ): Action = when {
        !isCloudEngine -> Action.FALLBACK_TO_MESSAGE_TAKER
        engineMode == ScreeningEngineMode.AUTO_HYBRID ->
            if (offlineModelReady) Action.FALLBACK_TO_OFFLINE_AI else Action.FALLBACK_TO_MESSAGE_TAKER
        else -> Action.HANG_UP_CALL_BACK_LATER
    }
}

object ScreeningModeReadiness {
    data class Report(
        val ready: Boolean,
        val headline: String,
        val warnings: List<String> = emptyList()
    ) {
        fun toDisplayText(): String = buildString {
            append(headline)
            warnings.forEach { w -> append("\nâ€¢ ").append(w) }
        }
    }

    fun evaluate(
        mode: ScreeningEngineMode,
        language: SpeechLanguage,
        greetingMode: GreetingMode,
        hasNetwork: Boolean,
        hasApiKey: Boolean,
        offlineModelReady: Boolean,
        offlineModelDetail: String,
        hasZipformerFallback: Boolean
    ): Report {
        val warnings = mutableListOf<String>()
        fun addOfflineLangAndCustomWarnings() {
            if (language == SpeechLanguage.TAMIL) {
                warnings += "Offline AI matches English/Tanglish keywords; unrecognized Tamil speech records an encrypted voice message instead."
            }
            if (greetingMode == GreetingMode.CUSTOM) {
                warnings += "Custom mission prompt requires Cloud Gemini; offline modes use the default greeting."
            }
        }
        fun addOfflineModelWarnings() {
            if (!offlineModelReady) {
                warnings += "No verified offline STT model found; calls will fall back to Offline Message Taker."
            } else if (!hasZipformerFallback) {
                warnings += "Zipformer fallback model not installed on device (Whisper only)."
            }
        }

        return when (mode) {
            ScreeningEngineMode.OFFLINE_AI -> {
                addOfflineModelWarnings()
                addOfflineLangAndCustomWarnings()
                Report(
                    ready = true,
                    headline = "Offline STT: $offlineModelDetail",
                    warnings = warnings
                )
            }
            ScreeningEngineMode.OFFLINE_MESSAGE_ONLY -> {
                if (greetingMode == GreetingMode.CUSTOM) {
                    warnings += "Custom mission prompt requires Cloud Gemini; Message Taker uses the default greeting."
                }
                Report(
                    ready = true,
                    headline = "Offline Message Taker ready (zero network, zero STT model needed)",
                    warnings = warnings
                )
            }
            ScreeningEngineMode.AUTO_HYBRID -> {
                val cloudOk = hasNetwork && hasApiKey
                val cloudStatus = when {
                    cloudOk -> "Cloud Gemini ready"
                    !hasApiKey -> "No Gemini API key (routes directly to Offline AI)"
                    else -> "Offline/no internet (routes directly to Offline AI)"
                }
                addOfflineModelWarnings()
                addOfflineLangAndCustomWarnings()
                Report(
                    ready = true,
                    headline = "$cloudStatus Â· Fallback: $offlineModelDetail",
                    warnings = warnings
                )
            }
            ScreeningEngineMode.CLOUD_GEMINI -> {
                val ready = hasNetwork && hasApiKey
                val headline = when {
                    !hasApiKey -> "NOT READY â€” Gemini API key missing (calls will NOT screen)"
                    !hasNetwork -> "NOT READY â€” no internet connection (calls will NOT screen)"
                    else -> "Cloud Only ready (network + API key present)"
                }
                if (!ready) {
                    warnings += "Switch to Auto Hybrid or Offline AI if you want screening when cloud is unavailable."
                }
                Report(
                    ready = ready,
                    headline = headline,
                    warnings = warnings
                )
            }
        }
    }
}

object WebSocketBackpressurePolicy {
    const val MAX_AUDIO_QUEUE_BYTES = 128_000L
    const val SILENCE_SKIP_THRESHOLD_BYTES = 24_000L

    fun shouldEnqueueAudioFrame(
        queueSizeBytes: Long,
        maxQueueBytes: Long = MAX_AUDIO_QUEUE_BYTES
    ): Boolean = queueSizeBytes < maxQueueBytes

    fun shouldSkipIdleNoiseFrame(
        queueSizeBytes: Long,
        isSpeechActive: Boolean,
        utteranceComplete: Boolean,
        silenceSkipThresholdBytes: Long = SILENCE_SKIP_THRESHOLD_BYTES
    ): Boolean = queueSizeBytes >= silenceSkipThresholdBytes && !isSpeechActive && !utteranceComplete
}
