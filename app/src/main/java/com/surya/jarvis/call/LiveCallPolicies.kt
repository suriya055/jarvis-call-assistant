package com.surya.jarvis.call

import com.surya.jarvis.cloud.CallCategory
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.security.ScamGuard
import java.util.ArrayDeque

object CallerAudioGate {
    fun shouldForward(
        gateEnabled: Boolean,
        jarvisSpeaking: Boolean,
        playerWriting: Boolean
    ): Boolean = !gateEnabled || (!jarvisSpeaking && !playerWriting)

    fun forwardFrame(
        frame: ByteArray,
        gateEnabled: Boolean,
        jarvisSpeaking: Boolean,
        playerWriting: Boolean,
        bargeInConfirmed: Boolean,
        onsetBuffer: BargeInAudioBuffer,
        send: (ByteArray) -> Boolean
    ): Int {
        if (gateEnabled && (jarvisSpeaking || playerWriting)) {
            onsetBuffer.add(frame)
            if (!bargeInConfirmed) return 0
            return onsetBuffer.drain().count(send)
        }
        onsetBuffer.clear()
        return if (send(frame)) 1 else 0
    }
}

class BargeInAudioBuffer(private val maxFrames: Int) {
    private val frames = ArrayDeque<ByteArray>()

    init {
        require(maxFrames > 0)
    }

    @Synchronized
    fun add(frame: ByteArray) {
        frames.addLast(frame.copyOf())
        while (frames.size > maxFrames) frames.removeFirst()
    }

    @Synchronized
    fun drain(): List<ByteArray> = buildList {
        while (frames.isNotEmpty()) add(frames.removeFirst())
    }

    @Synchronized
    fun clear() = frames.clear()
}

object LiveCallCategoryClassifier {
    private val scamGuard = ScamGuard()
    private val deliveryTerms = listOf(
        "delivery", "courier", "parcel", "package", "order", "rider",
        "swiggy", "zomato", "amazon", "flipkart", "bluedart", "dunzo"
    )
    private val spamTerms = listOf(
        "loan offer", "personal loan", "credit card", "insurance", "telemarketing",
        "investment plan", "pre-approved", "preapproved", "sales offer", "do not call"
    )
    private val businessTerms = listOf(
        "hr", "interview", "client", "meeting", "appointment", "clinic", "office",
        "manager", "company", "bank", "support", "business"
    )
    private val personalTerms = listOf(
        "cousin", "friend", "college", "amma", "auntie", "brother", "sister",
        "family", "lunch", "home", "call back", "call me back"
    )

    fun classify(text: String): CallCategory {
        val normalized = text.lowercase()
        if (
            scamGuard.evaluate(
                transcript = text,
                isFinal = true,
                mode = GreetingMode.DEFAULT
            ).tier != ScamGuard.Tier.NONE ||
            listOf("otp", "one time password", "upi pin", "bank pin", "remote access", "anydesk").any {
                it in normalized
            }
        ) {
            return CallCategory.SCAM
        }
        return when {
            deliveryTerms.any { it in normalized } -> CallCategory.DELIVERY
            spamTerms.any { it in normalized } -> CallCategory.SPAM
            businessTerms.any { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(normalized) } ->
                CallCategory.BUSINESS
            personalTerms.any { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(normalized) } ->
                CallCategory.PERSONAL
            else -> CallCategory.UNKNOWN
        }
    }
}

object LocalCallSummary {
    fun create(
        category: CallCategory,
        callerTranscripts: List<String>,
        maskNumbers: Boolean = false
    ): String {
        val latest = callerTranscripts.lastOrNull()
            ?.replace(Regex("""\s+"""), " ")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: return "${category.displayLabel} call; no caller transcript available."
        val body = if (maskNumbers) PhoneNumberMask.maskText(latest) else latest
        val prefix = "${category.displayLabel}: "
        return (prefix + body).take(180).replace('\n', ' ')
    }
}

object EndCallPlaybackPolicy {
    private const val SAFETY_MARGIN_MS = 1_500L

    fun cachedGoodbyeTimeoutMs(samples: Int, sampleRateHz: Int = 16_000): Long {
        require(samples >= 0)
        require(sampleRateHz > 0)
        val clipDurationMs = (samples * 1_000L + sampleRateHz - 1) / sampleRateHz
        return clipDurationMs + SAFETY_MARGIN_MS
    }

}

class EndCallSequence(
    private val callerSilenceDurationMs: Long = 3_000L
) {
    enum class State {
        WAITING_FOR_TURN_COMPLETE,
        WAITING_FOR_MODEL_DRAIN,
        PLAY_CACHED_GOODBYE,
        WAITING_FOR_CACHED_DRAIN,
        WAITING_FOR_CALLER_SILENCE,
        CANCELLED,
        HANG_UP
    }

    @Volatile
    var state: State = State.WAITING_FOR_TURN_COMPLETE
        private set

    private var modelAudioPending = false
    private var turnComplete = false
    private var modelSaidGoodbye = false
    private var callerSilenceStartedAtMs: Long? = null

    @Synchronized
    fun onModelAudioQueued() {
        if (state == State.WAITING_FOR_TURN_COMPLETE || state == State.WAITING_FOR_MODEL_DRAIN) {
            modelAudioPending = true
        }
    }

    @Synchronized
    fun onTurnComplete(modelTranscript: String, atMs: Long) {
        if (state != State.WAITING_FOR_TURN_COMPLETE) return
        turnComplete = true
        modelSaidGoodbye = hasGoodbye(modelTranscript)
        updateAfterModelTurn(atMs)
    }

    @Synchronized
    fun onModelTurnTimeout(modelTranscript: String, atMs: Long) {
        if (state != State.WAITING_FOR_TURN_COMPLETE) return
        turnComplete = true
        modelSaidGoodbye = hasGoodbye(modelTranscript)
        updateAfterModelTurn(atMs)
    }

    @Synchronized
    fun onPlaybackDrained(atMs: Long) {
        if (state == State.WAITING_FOR_CACHED_DRAIN) {
            beginCallerSilence(atMs)
            return
        }
        if (state != State.WAITING_FOR_TURN_COMPLETE && state != State.WAITING_FOR_MODEL_DRAIN) return
        modelAudioPending = false
        if (turnComplete) updateAfterModelTurn(atMs)
    }

    @Synchronized
    fun onPlaybackDrainTimeout(atMs: Long) {
        if (state == State.WAITING_FOR_CACHED_DRAIN) {
            beginCallerSilence(atMs)
            return
        }
        if (state == State.WAITING_FOR_TURN_COMPLETE || state == State.WAITING_FOR_MODEL_DRAIN) {
            modelAudioPending = false
            if (turnComplete) updateAfterModelTurn(atMs)
        }
    }

    @Synchronized
    fun startCachedGoodbye(): Boolean {
        if (state != State.PLAY_CACHED_GOODBYE) return false
        state = State.WAITING_FOR_CACHED_DRAIN
        return true
    }

    @Synchronized
    fun onCallerSpeech() {
        if (
            state != State.CANCELLED &&
            state != State.HANG_UP
        ) {
            state = State.CANCELLED
        }
    }

    @Synchronized
    fun shouldHangUp(nowMs: Long): Boolean {
        val startedAt = callerSilenceStartedAtMs ?: return false
        if (state != State.WAITING_FOR_CALLER_SILENCE) return false
        if (nowMs - startedAt < callerSilenceDurationMs) return false
        state = State.HANG_UP
        return true
    }

    @Synchronized
    private fun updateAfterModelTurn(atMs: Long) {
        if (!turnComplete) return
        if (modelAudioPending) {
            state = State.WAITING_FOR_MODEL_DRAIN
        } else if (modelSaidGoodbye) {
            beginCallerSilence(atMs)
        } else {
            state = State.PLAY_CACHED_GOODBYE
        }
    }

    private fun beginCallerSilence(atMs: Long) {
        callerSilenceStartedAtMs = atMs
        state = State.WAITING_FOR_CALLER_SILENCE
    }

    private fun hasGoodbye(text: String): Boolean =
        Regex("""\b(goodbye|bye|take care|talk to you later|have a good day)\b|நன்றி|போகிறேன்""", RegexOption.IGNORE_CASE)
            .containsMatchIn(text)
}

object PhoneNumberMask {
    private val phonePattern = Regex("""(?<!\d)\+?\d(?:[\s().-]*\d){9,14}(?!\d)""")

    fun maskText(value: String): String = phonePattern.replace(value) { match ->
        val digits = match.value.filter(Char::isDigit)
        if (digits.length < 10) match.value else "******${digits.takeLast(2)}"
    }

    fun maskNumber(value: String): String = maskText(value)
}
