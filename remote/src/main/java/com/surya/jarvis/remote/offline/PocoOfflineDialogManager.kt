package com.surya.jarvis.remote.offline

import com.surya.jarvis.remote.call.PhoneNumberMask
import com.surya.jarvis.shared.model.CallCategory
import com.surya.jarvis.shared.model.GreetingMode
import com.surya.jarvis.shared.model.SpeechLanguage

class PocoScamGuard(userCustomKeywords: List<String> = emptyList()) {

    enum class Tier { NONE, TIER_2_SOFT_FLAG, TIER_1_HARD_BLOCK }
    enum class Action { NONE, SOFT_FLAG, PAUSE_AND_WARN, CONFIRM_SCAM_HANGUP }

    data class DetectionResult(
        val tier: Tier,
        val action: Action,
        val matchedRule: String?,
        val matchedText: String?
    )

    private data class Rule(
        val id: String,
        val regex: Regex,
        val tier: Tier,
        val downgradeInDelivery: Boolean = false
    )

    private val rules: List<Rule> = buildRules(userCustomKeywords)
    private var pendingTier1RuleId: String? = null
    private var pendingTier1SinceMs: Long? = null

    fun evaluate(
        transcript: String,
        isFinal: Boolean,
        mode: GreetingMode,
        nowMs: Long = System.currentTimeMillis()
    ): DetectionResult {
        val norm = normalize(transcript)
        if (norm.isEmpty()) {
            if (!isFinal) clearPending()
            return DetectionResult(Tier.NONE, Action.NONE, null, null)
        }

        var topTier1: Pair<Rule, String>? = null
        var topTier2: Pair<Rule, String>? = null

        for (rule in rules) {
            val match = rule.regex.find(norm) ?: continue
            val effectiveTier = if (rule.tier == Tier.TIER_1_HARD_BLOCK &&
                rule.downgradeInDelivery &&
                mode == GreetingMode.DELIVERY
            ) {
                Tier.TIER_2_SOFT_FLAG
            } else {
                rule.tier
            }
            if (effectiveTier == Tier.TIER_1_HARD_BLOCK && topTier1 == null) {
                topTier1 = rule to match.value
                break
            } else if (effectiveTier == Tier.TIER_2_SOFT_FLAG && topTier2 == null) {
                topTier2 = rule to match.value
            }
        }

        if (topTier1 != null) {
            val (rule, snippet) = topTier1
            if (isFinal) {
                clearPending()
                return DetectionResult(Tier.TIER_1_HARD_BLOCK, Action.CONFIRM_SCAM_HANGUP, rule.id, snippet)
            }
            val firstSeen = pendingTier1SinceMs
            if (pendingTier1RuleId == null || firstSeen == null) {
                pendingTier1RuleId = rule.id
                pendingTier1SinceMs = nowMs
                return DetectionResult(Tier.TIER_1_HARD_BLOCK, Action.PAUSE_AND_WARN, rule.id, snippet)
            }
            return if (nowMs - firstSeen >= PARTIAL_STABILITY_MS) {
                clearPending()
                DetectionResult(Tier.TIER_1_HARD_BLOCK, Action.CONFIRM_SCAM_HANGUP, rule.id, snippet)
            } else {
                DetectionResult(Tier.TIER_1_HARD_BLOCK, Action.PAUSE_AND_WARN, rule.id, snippet)
            }
        }

        clearPending()
        if (topTier2 != null) {
            val (rule, snippet) = topTier2
            return DetectionResult(Tier.TIER_2_SOFT_FLAG, Action.SOFT_FLAG, rule.id, snippet)
        }
        return DetectionResult(Tier.NONE, Action.NONE, null, null)
    }

    private fun clearPending() {
        pendingTier1RuleId = null
        pendingTier1SinceMs = null
    }

    companion object {
        const val PARTIAL_STABILITY_MS = 500L

        fun normalize(input: String): String = input.lowercase()
            .replace(Regex("""[.,!?;:"'()\[\]{}\-_/\\]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

        private fun buildRules(customKeywords: List<String>): List<Rule> {
            val list = ArrayList<Rule>()
            list += Rule("t1_cvv", Regex("""\bcvv\b"""), Tier.TIER_1_HARD_BLOCK)
            list += Rule("t1_anydesk", Regex("""\banydesk\b"""), Tier.TIER_1_HARD_BLOCK)
            list += Rule("t1_teamviewer", Regex("""\bteamviewer\b"""), Tier.TIER_1_HARD_BLOCK)
            list += Rule("t1_screen_share", Regex("""\bscreen\s+shar(?:e|ing)\b"""), Tier.TIER_1_HARD_BLOCK)
            list += Rule("t1_digital_arrest", Regex("""\bdigital\s+arrest\b"""), Tier.TIER_1_HARD_BLOCK)
            list += Rule("t1_parcel_drugs", Regex("""\bparcel\s+(?:with|has|containing)\s+drugs\b"""), Tier.TIER_1_HARD_BLOCK)
            list += Rule("t1_bank_acct_blocked", Regex("""\bbank\s+account\s+(?:is\s+|has\s+been\s+|will\s+be\s+)?blocked\b"""), Tier.TIER_1_HARD_BLOCK)
            list += Rule("t1_upi_pin_approval", Regex("""\bupi\s+(?:pin|approval|approve)\b"""), Tier.TIER_1_HARD_BLOCK)
            list += Rule("t1_cbi_threat", Regex("""\bcbi\s+(?:officer|case|department|raid|warrant)\b"""), Tier.TIER_1_HARD_BLOCK)
            list += Rule("t1_arrest_warrant", Regex("""\barrest\s+warrant\b"""), Tier.TIER_1_HARD_BLOCK)
            list += Rule("t1_kyc_action", Regex("""\b(?:update|verify|complete|submit)\s+(?:\w+\s+){0,2}kyc\b"""), Tier.TIER_1_HARD_BLOCK)
            list += Rule("t1_aadhaar_kyc", Regex("""\baadhaar\s+(?:kyc|verification|update)\b"""), Tier.TIER_1_HARD_BLOCK)
            list += Rule("t1_send_aadhaar", Regex("""\b(?:send|share|give)\s+(?:\w+\s+){0,2}aadhaar\b"""), Tier.TIER_1_HARD_BLOCK)
            list += Rule(
                "t1_pin_imperative",
                Regex("""(?<!\b(?:not|never|dont)\s)\b(?:enter|tell|share|give|send|say)(?:\s+(?:me|us|your|my|the)){0,2}(?:\s+(?:atm|debit|card|upi|bank|four|4|six|6|digit)){0,3}\s+pin\b(?!\s+code\b)"""),
                Tier.TIER_1_HARD_BLOCK
            )
            list += Rule(
                "t1_otp_imperative",
                Regex("""(?<!\b(?:will|would|shall|may|might|can|could|to|has|have|had|was|were|is|are|already|not|never|dont)\s)\b(?:share|tell|send|give|forward)\b(?:\s+(?:me|us|your|the|that|this|my|a|an|one|four|six|digit|delivery|order|parcel|courier|\d+)){0,3}\s+\botp\b(?!(?:\s+to\s+your\s+(?:phone|mobile|number)))"""),
                Tier.TIER_1_HARD_BLOCK,
                downgradeInDelivery = true
            )
            list += Rule("t1_tanglish_otp", Regex("""\botp\b(?:\s+\w+){0,2}\s+\b(?:soll\w*|anupp\w*|pod\w*|kud\w*|tar\w*)\b|\b(?:soll\w*|anupp\w*|pod\w*|kud\w*)\b(?:\s+\w+){0,2}\s+\botp\b"""), Tier.TIER_1_HARD_BLOCK, downgradeInDelivery = true)
            list += Rule("t1_tanglish_upi_pin", Regex("""\bupi\s+pin\b(?:\s+\w+){0,2}\s+\b(?:soll\w*|anupp\w*|pod\w*|enter\s+pann\w*)\b"""), Tier.TIER_1_HARD_BLOCK)
            for ((idx, kw) in customKeywords.withIndex()) {
                val n = normalize(kw)
                if (n.isNotBlank()) list += Rule("t1_user_$idx", Regex("""\b${Regex.escape(n)}\b"""), Tier.TIER_1_HARD_BLOCK)
            }
            list += Rule("t2_upi_request_collect", Regex("""\bupi\s+(?:request|collect)\b"""), Tier.TIER_2_SOFT_FLAG)
            list += Rule("t2_bare_otp", Regex("""\botp\b"""), Tier.TIER_2_SOFT_FLAG)
            list += Rule("t2_bare_pin", Regex("""\bpin\b"""), Tier.TIER_2_SOFT_FLAG)
            list += Rule("t2_bare_kyc", Regex("""\bkyc\b"""), Tier.TIER_2_SOFT_FLAG)
            list += Rule("t2_single_upi", Regex("""\bupi\b"""), Tier.TIER_2_SOFT_FLAG)
            return list
        }
    }
}

object PocoCategoryClassifier {
    private val scamGuard = PocoScamGuard()
    private val deliveryTerms = listOf(
        "delivery", "courier", "parcel", "package", "order", "rider",
        "swiggy", "zomato", "amazon", "flipkart", "bluedart", "dunzo",
        "டெலிவரி", "பார்சல்", "கொரியர்", "ஆர்டர்", "ஸ்விகி", "ஸோமாட்டோ", "அமேசான்"
    )
    private val spamTerms = listOf(
        "loan offer", "personal loan", "credit card", "insurance", "telemarketing",
        "investment plan", "pre-approved", "preapproved", "sales offer", "do not call",
        "லோன்", "கிரெடிட் கார்டு", "இன்சூரன்ஸ்"
    )
    private val businessTerms = listOf(
        "hr", "interview", "client", "meeting", "appointment", "clinic", "office",
        "manager", "company", "bank", "support", "business",
        "அலுவலகம்", "மீட்டிங்", "வங்கி", "கிளையன்ட்"
    )
    private val personalTerms = listOf(
        "cousin", "friend", "college", "amma", "auntie", "brother", "sister",
        "family", "lunch", "home", "call back", "call me back", "summa",
        "சும்மா", "அம்மா", "அப்பா", "தம்பி", "அண்ணா", "அக்கா", "வீட்டுல", "நண்பர்"
    )

    fun classify(text: String): CallCategory {
        val normalized = text.lowercase()
        if (scamGuard.evaluate(text, isFinal = true, mode = GreetingMode.DEFAULT).tier != PocoScamGuard.Tier.NONE ||
            listOf("otp", "one time password", "upi pin", "bank pin", "remote access", "anydesk", "ஓடிபி", "ஓ.டி.பி").any { it in normalized }
        ) {
            return CallCategory.SCAM
        }
        return when {
            deliveryTerms.any { it in normalized } -> CallCategory.DELIVERY
            spamTerms.any { it in normalized } -> CallCategory.SPAM
            businessTerms.any { Regex("""(?<![\p{L}\p{Nd}])${Regex.escape(it)}(?![\p{L}\p{Nd}])""").containsMatchIn(normalized) } -> CallCategory.BUSINESS
            personalTerms.any { Regex("""(?<![\p{L}\p{Nd}])${Regex.escape(it)}(?![\p{L}\p{Nd}])""").containsMatchIn(normalized) } -> CallCategory.PERSONAL
            else -> CallCategory.UNKNOWN
        }
    }
}

/**
 * Deterministic multi-turn offline dialog & reply generator on POCO (supports English & Tanglish).
 */
class PocoOfflineDialogManager(
    private val ownerName: String = "Surya",
    private val mode: GreetingMode = GreetingMode.DEFAULT,
    private val configuredLanguage: SpeechLanguage = SpeechLanguage.AUTO,
    customScamKeywords: List<String> = emptyList()
) {

    sealed class Decision {
        data object ContinueListening : Decision()
        data object PauseForScamCheck : Decision()
        data class PromptAndContinue(
            val language: SpeechLanguage,
            val category: CallCategory,
            val replyText: String,
            val isScamAlert: Boolean = false
        ) : Decision()

        data class EnterMessageRecording(
            val language: SpeechLanguage,
            val category: CallCategory,
            val summary: String,
            val replyText: String
        ) : Decision()

        data class ReplyAndEnd(
            val language: SpeechLanguage,
            val category: CallCategory,
            val isScam: Boolean,
            val reason: String,
            val summary: String,
            val replyText: String
        ) : Decision()
    }

    private val scamGuard = PocoScamGuard(customScamKeywords)
    private var resolvedLanguage: SpeechLanguage = PocoReplyLanguagePolicy.resolveReplyLanguage(configuredLanguage)
    private var autoTamilScriptDetected: Boolean = (configuredLanguage == SpeechLanguage.TAMIL)

    private fun useTamilUnicodeReply(): Boolean =
        configuredLanguage == SpeechLanguage.TAMIL ||
            (configuredLanguage != SpeechLanguage.ENGLISH_IN && autoTamilScriptDetected)

    private var callerName: String? = null
    private var organization: String? = null
    private var purpose: String? = null
    private var category: CallCategory = CallCategory.UNKNOWN
    private var unclearTurns: Int = 0

    fun onTranscript(rawText: String, isFinal: Boolean, nowMs: Long): Decision {
        val normalized = PocoOfflineAsrNormalizer.normalize(rawText)
        if (normalized.isBlank()) {
            if (!isFinal) return Decision.ContinueListening
            return escalateUnclear("No intelligible speech")
        }

        if (!isFinal) return Decision.ContinueListening

        val scam = scamGuard.evaluate(normalized, isFinal = isFinal, mode = mode, nowMs = nowMs)
        if (configuredLanguage != SpeechLanguage.ENGLISH_IN && PocoReplyLanguagePolicy.isTamilOrTanglishText(normalized)) {
            autoTamilScriptDetected = true
            resolvedLanguage = SpeechLanguage.TAMIL
        }
        when (scam.action) {
            PocoScamGuard.Action.PAUSE_AND_WARN -> {
                category = CallCategory.SCAM
                return Decision.PauseForScamCheck
            }
            PocoScamGuard.Action.CONFIRM_SCAM_HANGUP -> {
                category = CallCategory.SCAM
                val reason = "ScamGuard matched ${scam.matchedRule ?: "policy"}"
                return Decision.ReplyAndEnd(
                    language = resolvedLanguage,
                    category = CallCategory.SCAM,
                    isScam = true,
                    reason = reason,
                    summary = buildSummary(),
                    replyText = scamRefusalText(endCall = true)
                )
            }
            else -> Unit
        }

        if (!isFinal) return Decision.ContinueListening

        if (isOfflineTier2WithRequestVerb(normalized, scam)) {
            category = CallCategory.SCAM
            extractSlots(normalized)
            return Decision.PromptAndContinue(
                language = resolvedLanguage,
                category = CallCategory.SCAM,
                replyText = scamRefusalText(endCall = false),
                isScamAlert = true
            )
        }

        val inferred = PocoCategoryClassifier.classify(normalized)
        if (inferred == CallCategory.SCAM && scam.tier == PocoScamGuard.Tier.TIER_1_HARD_BLOCK) {
            category = CallCategory.SCAM
            return Decision.ReplyAndEnd(
                language = resolvedLanguage,
                category = CallCategory.SCAM,
                isScam = true,
                reason = "Classifier detected scam terms",
                summary = buildSummary(),
                replyText = scamRefusalText(endCall = true)
            )
        }

        val resolvedInferred = if (inferred == CallCategory.SCAM) {
            PocoCategoryClassifier.classify(normalized.replace(Regex("""\b(?:otp|pin)\b""", RegexOption.IGNORE_CASE), ""))
        } else {
            inferred
        }
        if (resolvedInferred != CallCategory.UNKNOWN) {
            category = resolvedInferred
        }
        extractSlots(normalized)

        val words = normalized.lowercase().split(Regex("""[^\p{L}\p{Nd}]+""")).filter { it.isNotBlank() }
        val isGreetingOnly = words.size <= 2 && words.all { it in FILLER_WORDS }

        if (isGreetingOnly) {
            return Decision.PromptAndContinue(
                language = resolvedLanguage,
                category = category,
                replyText = if (useTamilUnicodeReply()) {
                    "வணக்கம்! நீங்கள் யார், என்ன விஷயம் என்று சொல்லுங்கள்?"
                } else {
                    "Hello, may I know who is calling and how I can help?"
                }
            )
        }

        if (category == CallCategory.UNKNOWN ||
            (scam.tier == PocoScamGuard.Tier.TIER_2_SOFT_FLAG && category != CallCategory.DELIVERY)
        ) {
            return escalateUnclear("Unclear caller intent")
        }

        if (category == CallCategory.SPAM) {
            return Decision.ReplyAndEnd(
                language = resolvedLanguage,
                category = category,
                isScam = false,
                reason = "Spam/telemarketing screened",
                summary = buildSummary(),
                replyText = spamGoodbyeText()
            )
        }

        return Decision.ReplyAndEnd(
            language = resolvedLanguage,
            category = category,
            isScam = false,
            reason = "POCO offline screening completed (${category.wireValue})",
            summary = buildSummary(),
            replyText = closingAckText()
        )
    }

    private fun escalateUnclear(note: String): Decision {
        unclearTurns++
        val tamilReply = useTamilUnicodeReply()
        return when (unclearTurns) {
            1 -> Decision.PromptAndContinue(
                language = resolvedLanguage,
                category = category,
                replyText = if (tamilReply) {
                    "$ownerName இப்போது பிஸியாக இருக்கிறார்கள். உங்கள் பெயர் மற்றும் அழைத்த காரணத்தைத் தெளிவாகச் சொல்லுங்கள்."
                } else {
                    "$ownerName is busy right now. Could you tell me who is calling and why?"
                }
            )
            2 -> Decision.PromptAndContinue(
                language = resolvedLanguage,
                category = category,
                replyText = if (tamilReply) {
                    "மன்னிக்கவும், தெளிவாகக் கேட்கவில்லை. உங்கள் பெயர் மற்றும் காரணத்தைக் கூறுங்கள்."
                } else {
                    "I didn't quite catch that. Please share your name and reason for calling."
                }
            )
            else -> Decision.EnterMessageRecording(
                language = resolvedLanguage,
                category = category,
                summary = buildSummary().ifBlank { note },
                replyText = if (tamilReply) {
                    "சுருக்கமாக உங்கள் செய்தியைக் கூறுங்கள், நான் $ownerName-க்கு தெரிவிக்கிறேன். நன்றி."
                } else {
                    "Please leave a short message and I will pass it along to $ownerName."
                }
            )
        }
    }

    private fun scamRefusalText(endCall: Boolean): String {
        return PocoReplyLanguagePolicy.tamilUnicodeFallbackFor(
            category = CallCategory.SCAM,
            ownerName = ownerName,
            scam = true,
            endCall = endCall
        ).takeIf { useTamilUnicodeReply() } ?: PocoReplyLanguagePolicy.englishFallbackFor(
            category = CallCategory.SCAM,
            ownerName = ownerName,
            scam = true,
            endCall = endCall
        )
    }

    private fun spamGoodbyeText(): String =
        if (useTamilUnicodeReply()) {
            PocoReplyLanguagePolicy.tamilUnicodeFallbackFor(CallCategory.SPAM, ownerName, scam = false, endCall = true)
        } else {
            PocoReplyLanguagePolicy.englishFallbackFor(CallCategory.SPAM, ownerName, scam = false, endCall = true)
        }

    private fun closingAckText(): String = if (useTamilUnicodeReply()) {
        PocoReplyLanguagePolicy.tamilUnicodeFallbackFor(category, ownerName, scam = false, endCall = true)
    } else {
        when (category) {
            CallCategory.DELIVERY -> "Got it, please leave the parcel at the gate or door and I will inform $ownerName right away. Thanks!"
            else -> "Got it, thank you. I will pass that along to $ownerName right away. Goodbye."
        }
    }

    fun buildSummary(): String {
        val parts = buildList {
            callerName?.let { add("from $it") }
            organization?.let { add("($it)") }
            purpose?.let { add(it) }
        }
        val body = if (parts.isEmpty()) "no caller details captured" else parts.joinToString(" ")
        return PhoneNumberMask.maskText("${category.displayLabel}: $body").replace('\n', ' ').take(180)
    }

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
            KNOWN_ORGS.firstOrNull { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(lower) }
                ?.let { organization = it.replaceFirstChar(Char::uppercaseChar) }
        }
        val cleaned = PhoneNumberMask.maskText(text.trim())
        if (cleaned.isNotBlank()) {
            purpose = if (purpose == null) cleaned else "$purpose; $cleaned".take(140)
        }
    }

    companion object {
        private val OFFLINE_REQUEST_VERBS = Regex(
            """\b(?:share|tell|give|send|provide|forward|read|confirm|enter|verify|update|pay|transfer|deposit|click|install|download|approve|reveal)\b""",
            RegexOption.IGNORE_CASE
        )
        private val NEGATED_PROTECTIVE = Regex("""\b(?:not|never|don'?t|do\s+not)\s+(?:\w+\s+){0,2}(?:share|tell|give|send|enter|confirm|reveal)\b""", RegexOption.IGNORE_CASE)
        private val ADVISORY_TO_PHONE = Regex("""\b(?:will|shall|is|has|was|were|got)\s+(?:be\s+)?sen[dt]\b.*\bto\s+your\s+(?:phone|mobile|number)\b""", RegexOption.IGNORE_CASE)
        private val BENIGN_PIN_CODE = Regex("""\bpin\s+code\b|\b(?:location|map|gps|drop)\s+pin\b""", RegexOption.IGNORE_CASE)
        private val BENIGN_UPI_DELIVERY = Regex("""\b(?:on\s+delivery|at\s+(?:the\s+)?door(?:step)?|at\s+(?:the\s+)?gate|after\s+checking)\b""", RegexOption.IGNORE_CASE)
        private val UPI_COLLECT = Regex("""\b(?:link|request|collect|advance|fee|duty|fine|approve)\b""", RegexOption.IGNORE_CASE)

        fun isOfflineTier2WithRequestVerb(normalized: String, scamResult: PocoScamGuard.DetectionResult): Boolean {
            if (scamResult.tier != PocoScamGuard.Tier.TIER_2_SOFT_FLAG) return false
            if (NEGATED_PROTECTIVE.containsMatchIn(normalized)) return false
            if (ADVISORY_TO_PHONE.containsMatchIn(normalized)) return false
            if (scamResult.matchedRule == "t2_bare_pin" && BENIGN_PIN_CODE.containsMatchIn(normalized)) return false
            if (scamResult.matchedRule == "t2_single_upi" && BENIGN_UPI_DELIVERY.containsMatchIn(normalized) && !UPI_COLLECT.containsMatchIn(normalized)) return false
            return OFFLINE_REQUEST_VERBS.containsMatchIn(normalized)
        }

        private val FILLER_WORDS = setOf(
            "hello", "hi", "hey", "yes", "yeah", "uh", "um", "hmm", "ok", "okay", "sir", "madam",
            "vanakkam", "வணக்கம்", "ஹலோ"
        )
        private val NON_NAME_WORDS = setOf("delivery", "courier", "bank", "clinic", "office", "calling", "from", "regarding", "here", "the")
        private val KNOWN_ORGS = listOf("swiggy", "zomato", "amazon", "flipkart", "bluedart", "blinkit", "zepto", "dunzo", "clinic", "bank")
        private val NAME_PATTERNS = listOf(
            Regex("""\b(?:this is|my name is|i am|i'm)\s+([a-zA-Z]{2,20})\b""", RegexOption.IGNORE_CASE),
            Regex("""\b([a-zA-Z]{2,20})\s+calling\b""", RegexOption.IGNORE_CASE)
        )
    }
}
