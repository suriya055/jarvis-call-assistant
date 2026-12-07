package com.surya.jarvis.offline

import com.surya.jarvis.call.LiveCallCategoryClassifier
import com.surya.jarvis.call.PhoneNumberMask
import com.surya.jarvis.call.PromptKind
import com.surya.jarvis.call.ScreeningPolicy
import com.surya.jarvis.cloud.CallCategory
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.security.ScamGuard

/**
 * Deterministic multi-turn offline intent/slot dialog manager (zero LLM).
 * Consumes streaming STT transcripts + ScamGuard decisions and selects cached WAV prompts.
 */
class OfflineDialogManager(
    private val mode: GreetingMode = GreetingMode.DEFAULT,
    private val configuredLanguage: SpeechLanguage = SpeechLanguage.AUTO,
    customScamKeywords: List<String> = emptyList()
) {

    data class Slots(
        val callerName: String? = null,
        val organization: String? = null,
        val purpose: String? = null,
        val category: CallCategory = CallCategory.UNKNOWN,
        val language: SpeechLanguage = SpeechLanguage.ENGLISH_IN
    )

    sealed class Decision {
        data object ContinueListening : Decision()
        data object PauseForScamCheck : Decision()
        data class PromptAndContinue(
            val promptKind: PromptKind,
            val language: SpeechLanguage,
            val category: CallCategory,
            val replyText: String,
            val isScamAlert: Boolean = false
        ) : Decision()

        data class EnterMessageRecording(
            val promptKind: PromptKind,
            val language: SpeechLanguage,
            val category: CallCategory,
            val summary: String,
            val replyText: String
        ) : Decision()

        data class ReplyAndEnd(
            val promptKind: PromptKind,
            val language: SpeechLanguage,
            val category: CallCategory,
            val isScam: Boolean,
            val reason: String,
            val summary: String,
            val replyText: String
        ) : Decision()
    }

    private val scamGuard = ScamGuard(customScamKeywords)
    private var resolvedLanguage: SpeechLanguage = if (configuredLanguage == SpeechLanguage.AUTO) {
        SpeechLanguage.ENGLISH_IN
    } else {
        configuredLanguage
    }
    private var autoLanguageLocked = configuredLanguage != SpeechLanguage.AUTO

    private var callerName: String? = null
    private var organization: String? = null
    private var purpose: String? = null
    private var category: CallCategory = CallCategory.UNKNOWN
    private var turnCount: Int = 0
    private var unclearTurns: Int = 0

    fun snapshot(): Slots = Slots(
        callerName = callerName,
        organization = organization,
        purpose = purpose,
        category = category,
        language = resolvedLanguage
    )

    fun onTranscript(rawText: String, isFinal: Boolean, nowMs: Long): Decision {
        val normalized = OfflineAsrNormalizer.normalize(rawText)
        if (normalized.isBlank()) {
            if (!isFinal) return Decision.ContinueListening
            return escalateUnclear("No intelligible speech")
        }

        if (!autoLanguageLocked && isFinal) {
            resolvedLanguage = ScreeningPolicy.detectAutoLanguage(normalized)
            autoLanguageLocked = true
        }

        val scam = scamGuard.evaluate(normalized, isFinal = isFinal, mode = mode, nowMs = nowMs)
        when (scam.action) {
            ScamGuard.Action.PAUSE_AND_WARN -> {
                category = CallCategory.SCAM
                return Decision.PauseForScamCheck
            }
            ScamGuard.Action.CONFIRM_SCAM_HANGUP -> {
                category = CallCategory.SCAM
                val reason = "ScamGuard matched ${scam.matchedRule ?: "policy"}"
                return buildEndDecision(
                    promptKind = PromptKind.SCAM_REFUSAL,
                    isScam = true,
                    reason = reason,
                    replyText = "I cannot help with this request, and I am ending this call now. Goodbye."
                )
            }
            else -> Unit
        }

        if (!isFinal) return Decision.ContinueListening

        turnCount++
        if (isOfflineTier2WithRequestVerb(normalized, scam)) {
            category = CallCategory.SCAM
            extractSlots(normalized)
            return Decision.PromptAndContinue(
                promptKind = PromptKind.SCAM_REFUSAL,
                language = resolvedLanguage,
                category = CallCategory.SCAM,
                replyText = "I cannot help with this request.",
                isScamAlert = true
            )
        }
        val inferred = LiveCallCategoryClassifier.classify(normalized)
        if (inferred == CallCategory.SCAM && scam.tier == ScamGuard.Tier.TIER_1_HARD_BLOCK) {
            category = CallCategory.SCAM
            return buildEndDecision(
                promptKind = PromptKind.SCAM_REFUSAL,
                isScam = true,
                reason = "Classifier detected scam terms",
                replyText = "I cannot help with this request, and I am ending this call now. Goodbye."
            )
        }
        // When ScamGuard intentionally exempted or downgraded a delivery-safe phrase (e.g., "we will send an otp"),
        // avoid overriding category to SCAM on Tier-2 soft terms; classify the primary non-scam intent cleanly.
        val resolvedInferred = if (inferred == CallCategory.SCAM) {
            val withoutSoftTerms = normalized.replace(Regex("""\b(?:otp|pin)\b""", RegexOption.IGNORE_CASE), "")
            LiveCallCategoryClassifier.classify(withoutSoftTerms)
        } else {
            inferred
        }
        if (resolvedInferred != CallCategory.UNKNOWN) {
            category = resolvedInferred
        }

        extractSlots(normalized)

        val words = normalized.lowercase().split(Regex("""[^a-z0-9]+""")).filter { it.isNotBlank() }
        val isGreetingNoiseOnly = words.size <= 2 &&
            words.all { it in FILLER_WORDS }

        if (isGreetingNoiseOnly || category == CallCategory.UNKNOWN ||
            (scam.tier == ScamGuard.Tier.TIER_2_SOFT_FLAG && category != CallCategory.DELIVERY)
        ) {
            return escalateUnclear("Unrecognized or unclear caller intent")
        }

        if (category == CallCategory.SPAM) {
            return buildEndDecision(
                promptKind = PromptKind.GOODBYE_PLAIN,
                isScam = false,
                reason = "Spam/telemarketing screened",
                replyText = "Thank you for calling. Goodbye."
            )
        }

        return buildEndDecision(
            promptKind = PromptKind.GOODBYE,
            isScam = false,
            reason = "Offline screening completed (${category.wireValue})",
            replyText = "Got it, thank you. I will pass that along right away. Goodbye."
        )
    }

    private fun escalateUnclear(note: String): Decision {
        unclearTurns++
        return when (unclearTurns) {
            1 -> Decision.PromptAndContinue(
                promptKind = PromptKind.PLEASE_REPEAT,
                language = resolvedLanguage,
                category = category,
                replyText = "Sorry, your voice wasn't clear. Could you please repeat that slowly?"
            )
            2 -> Decision.PromptAndContinue(
                promptKind = PromptKind.DID_NOT_UNDERSTAND,
                language = resolvedLanguage,
                category = category,
                replyText = "Sorry, I did not quite understand that. Please briefly say your name and reason for calling."
            )
            else -> Decision.EnterMessageRecording(
                promptKind = PromptKind.LEAVE_MESSAGE_AFTER_BEEP,
                language = resolvedLanguage,
                category = category,
                summary = buildSummary().ifBlank { note },
                replyText = "Sorry, I could not follow that. Please leave your message after the beep."
            )
        }
    }

    fun buildSummary(): String {
        val parts = buildList {
            callerName?.let { add("from $it") }
            organization?.let { add("($it)") }
            purpose?.let { add(it) }
        }
        val body = if (parts.isEmpty()) {
            "no caller details captured"
        } else {
            parts.joinToString(" ")
        }
        return PhoneNumberMask.maskText("${category.displayLabel}: $body")
            .replace('\n', ' ')
            .take(180)
    }

    private fun buildEndDecision(
        promptKind: PromptKind,
        isScam: Boolean,
        reason: String,
        replyText: String
    ): Decision.ReplyAndEnd = Decision.ReplyAndEnd(
        promptKind = promptKind,
        language = resolvedLanguage,
        category = category,
        isScam = isScam,
        reason = reason,
        summary = buildSummary(),
        replyText = replyText
    )

    private fun extractSlots(text: String) {
        if (callerName == null) {
            NAME_PATTERNS.firstNotNullOfOrNull { regex ->
                regex.find(text)?.groupValues?.getOrNull(1)?.trim()
            }?.takeIf { it.isNotBlank() && it.lowercase() !in NON_NAME_WORDS }?.let {
                callerName = it.replaceFirstChar(Char::uppercaseChar)
            }
        }
        if (organization == null) {
            val lower = text.lowercase()
            KNOWN_ORGS.firstOrNull { org ->
                Regex("""\b${Regex.escape(org)}\b""").containsMatchIn(lower)
            }?.let { organization = it.replaceFirstChar(Char::uppercaseChar) }
                ?: ORG_PATTERN.find(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.length >= 2 }?.let {
                    organization = it
                }
        }
        val cleanedPurpose = PhoneNumberMask.maskText(text.trim())
        if (cleanedPurpose.isNotBlank()) {
            purpose = if (purpose == null) cleanedPurpose else "$purpose; $cleanedPurpose".take(140)
        }
    }

    companion object {
        private val OFFLINE_REQUEST_VERBS = Regex(
            """\b(?:share|tell|give|send|provide|forward|read|confirm|enter|verify|update|pay|transfer|deposit|click|install|download|approve|reveal)\b""",
            RegexOption.IGNORE_CASE
        )
        private val NEGATED_PROTECTIVE_CLAUSE = Regex(
            """\b(?:not|never|don'?t|do\s+not)\s+(?:\w+\s+){0,2}(?:share|tell|give|send|enter|confirm|reveal)\b""",
            RegexOption.IGNORE_CASE
        )
        private val ADVISORY_TO_YOUR_PHONE = Regex(
            """\b(?:will|shall|is|has|was|were|got)\s+(?:be\s+)?sen[dt]\b.*\bto\s+your\s+(?:phone|mobile|number)\b""",
            RegexOption.IGNORE_CASE
        )
        private val BENIGN_POSTAL_OR_LOCATION_PIN = Regex(
            """\bpin\s+code\b|\b(?:location|map|gps|drop)\s+pin\b""",
            RegexOption.IGNORE_CASE
        )
        private val BENIGN_UPI_ON_DELIVERY = Regex(
            """\b(?:on\s+delivery|at\s+(?:the\s+)?door(?:step)?|at\s+(?:the\s+)?gate|after\s+checking)\b""",
            RegexOption.IGNORE_CASE
        )
        private val UPI_LINK_OR_COLLECT = Regex(
            """\b(?:link|request|collect|advance|fee|duty|fine|approve)\b""",
            RegexOption.IGNORE_CASE
        )

        fun isOfflineTier2WithRequestVerb(
            normalized: String,
            scamResult: ScamGuard.DetectionResult
        ): Boolean {
            if (scamResult.tier != ScamGuard.Tier.TIER_2_SOFT_FLAG) return false
            if (NEGATED_PROTECTIVE_CLAUSE.containsMatchIn(normalized)) return false
            if (ADVISORY_TO_YOUR_PHONE.containsMatchIn(normalized)) return false
            if (scamResult.matchedRule == "t2_bare_pin" &&
                BENIGN_POSTAL_OR_LOCATION_PIN.containsMatchIn(normalized)
            ) {
                return false
            }
            if (scamResult.matchedRule == "t2_single_upi" &&
                BENIGN_UPI_ON_DELIVERY.containsMatchIn(normalized) &&
                !UPI_LINK_OR_COLLECT.containsMatchIn(normalized)
            ) {
                return false
            }
            return OFFLINE_REQUEST_VERBS.containsMatchIn(normalized)
        }

        private val FILLER_WORDS = setOf(
            "hello", "hi", "hey", "yes", "yeah", "uh", "um", "hmm", "ok", "okay", "sir", "madam"
        )
        private val NON_NAME_WORDS = setOf(
            "delivery", "courier", "bank", "clinic", "office", "calling", "from", "regarding", "here", "the"
        )
        private val KNOWN_ORGS = listOf(
            "swiggy", "zomato", "amazon", "flipkart", "bluedart", "blinkit", "zepto", "dunzo", "clinic", "bank"
        )
        private val NAME_PATTERNS = listOf(
            Regex("""\b(?:this is|my name is|i am|i'm)\s+([a-zA-Z]{2,20})\b""", RegexOption.IGNORE_CASE),
            Regex("""\b([a-zA-Z]{2,20})\s+calling\b""", RegexOption.IGNORE_CASE)
        )
        private val ORG_PATTERN = Regex(
            """\bcalling from\s+([a-zA-Z0-9&.\- ]{2,24}?)(?:\s+(?:about|regarding|for|to)\b|$)""",
            RegexOption.IGNORE_CASE
        )
    }
}
