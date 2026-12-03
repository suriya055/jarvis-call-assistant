package com.surya.jarvis.security

import com.surya.jarvis.cloud.GreetingMode

/**
 * Deterministic two-tier ScamGuard with word-boundary matching (English/Tanglish),
 * trailing-boundary-free Tamil stems + mixed Latin otp, Delivery-mode downgrades,
 * and partial-vs-final 500 ms stability gating.
 */
class ScamGuard(
    userCustomKeywords: List<String> = emptyList()
) {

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

    fun reset() {
        pendingTier1RuleId = null
        pendingTier1SinceMs = null
    }

    /**
     * Evaluates a caller transcript chunk synchronously.
     * - Partial Tier 1 match returns PAUSE_AND_WARN until either isFinal==true or the match
     *   persists for >= 500 ms across calls.
     */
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

        var topTier1Hit: Pair<Rule, String>? = null
        var topTier2Hit: Pair<Rule, String>? = null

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

            if (effectiveTier == Tier.TIER_1_HARD_BLOCK && topTier1Hit == null) {
                topTier1Hit = rule to match.value
                break
            } else if (effectiveTier == Tier.TIER_2_SOFT_FLAG && topTier2Hit == null) {
                topTier2Hit = rule to match.value
            }
        }

        if (topTier1Hit != null) {
            val (rule, snippet) = topTier1Hit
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

        // Partial revised away without Tier 1 match
        clearPending()

        if (topTier2Hit != null) {
            val (rule, snippet) = topTier2Hit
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

        private const val TAMIL_LEAD = "(?<!\\p{L})"

        fun normalize(input: String): String {
            return input.lowercase()
                .replace(Regex("""[.,!?;:"'()\[\]{}\-_/\\]+"""), " ")
                .replace(Regex("""\s+"""), " ")
                .trim()
        }

        private fun buildRules(customKeywords: List<String>): List<Rule> {
            val list = ArrayList<Rule>()

            // --- TIER 1: High-confidence English phrases & remote access / coercion ---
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

            // Qualifier-based PIN pattern: verb + optional pronoun + optional sensitive/digit qualifiers + pin;
            // exempts "pin code" and negated/advisory clauses ("not/never ... enter/tell/share").
            list += Rule(
                "t1_pin_imperative",
                Regex(
                    """(?<!\b(?:not|never|dont)\s)(?<!\bnever\sask\s\w{1,12}\sto\s)(?<!\bnever\s\w{1,12}\sto\s)\b(?:enter|tell|share|give|send|say)(?:\s+(?:me|us|your|my|the)){0,2}(?:\s+(?:atm|debit|card|upi|bank|four|4|six|6|digit)){0,3}\s+pin\b(?!\s+code\b)"""
                ),
                Tier.TIER_1_HARD_BLOCK
            )

            // Imperative / 2nd-person send/share/tell ... otp (up to 3 filler words).
            // Excludes passive/future notification statements ("we will send an otp to your phone")
            // and warnings ("do not / never share your delivery otp").
            list += Rule(
                "t1_otp_imperative",
                Regex(
                    """(?<!\b(?:will|would|shall|may|might|can|could|to|has|have|had|was|were|is|are|already|not|never|dont)\s)(?<!\bwill\sbe\s)\b(?:share|tell|send|give|forward)\b(?:\s+(?:me|us|your|the|that|this|my|a|an|one|four|six|digit|delivery|order|parcel|courier|\d+)){0,3}\s+\botp\b(?!(?:\s+to\s+your\s+(?:phone|mobile|number)))"""
                ),
                Tier.TIER_1_HARD_BLOCK,
                downgradeInDelivery = true
            )

            // Action-verb combinations for customs duty / customs clearance / police station / account blocked
            list += Rule(
                "t1_customs_action",
                Regex("""\b(?:pay|transfer|deposit|send|clear|settle)\b(?:\s+\w+){0,3}\s+\bcustoms\s+(?:duty|clearance)\b"""),
                Tier.TIER_1_HARD_BLOCK
            )
            list += Rule(
                "t1_police_station_action",
                Regex("""\b(?:report|come|appear|bring|summon|arrest|register)\b(?:\s+\w+){0,3}\s+\bpolice\s+station\b"""),
                Tier.TIER_1_HARD_BLOCK
            )
            list += Rule(
                "t1_account_blocked_action",
                Regex("""\b(?:unblock|verify|reactivate|update|click|resolve)\b(?:\s+\w+){0,4}\s+\baccount\s+blocked\b"""),
                Tier.TIER_1_HARD_BLOCK
            )
            list += Rule(
                "t1_account_blocked_follow",
                Regex("""\baccount\s+blocked\b(?:\s+\w+){0,4}\s+\b(?:unblock|verify|reactivate|update|click|pay|link)\b"""),
                Tier.TIER_1_HARD_BLOCK
            )

            // --- TIER 1: Tanglish stem matching ---
            list += Rule(
                "t1_tanglish_otp",
                Regex("""\botp\b(?:\s+\w+){0,2}\s+\b(?:soll\w*|anupp\w*|pod\w*|kud\w*|tar\w*)\b|\b(?:soll\w*|anupp\w*|pod\w*|kud\w*)\b(?:\s+\w+){0,2}\s+\botp\b"""),
                Tier.TIER_1_HARD_BLOCK,
                downgradeInDelivery = true
            )
            list += Rule(
                "t1_tanglish_upi_pin",
                Regex("""\bupi\s+pin\b(?:\s+\w+){0,2}\s+\b(?:soll\w*|anupp\w*|pod\w*|enter\s+pann\w*)\b"""),
                Tier.TIER_1_HARD_BLOCK
            )
            list += Rule(
                "t1_tanglish_acct_block",
                Regex("""\b(?:bank\s+)?account\s+block\w*\s+aag\w*\b"""),
                Tier.TIER_1_HARD_BLOCK
            )
            list += Rule(
                "t1_tanglish_police_arrest",
                Regex("""\b(?:police\s+case\s+pod\w*|arrest\s+pann\w*)\b"""),
                Tier.TIER_1_HARD_BLOCK
            )
            list += Rule(
                "t1_tanglish_kyc",
                Regex("""\bkyc\s+(?:update|verify)\s+pann\w*\b"""),
                Tier.TIER_1_HARD_BLOCK
            )

            // --- TIER 1: Tamil script stems (NO trailing boundary, supports Latin otp inside Tamil) ---
            list += Rule(
                "t1_tamil_otp",
                Regex("""${TAMIL_LEAD}(?:ஓடிபி\p{L}*|ஒடிபி\p{L}*|otp)\s+(?:\S+\s+){0,2}(?:சொல்ல|அனுப்ப|போட|கொடு)|${TAMIL_LEAD}(?:சொல்ல|அனுப்ப|போட|கொடு)\S*\s+(?:\S+\s+){0,2}(?:ஓடிபி\p{L}*|ஒடிபி\p{L}*|otp)"""),
                Tier.TIER_1_HARD_BLOCK,
                downgradeInDelivery = true
            )
            list += Rule(
                "t1_tamil_pin",
                Regex("""${TAMIL_LEAD}(?:பின்\s*நம்பர்|யுபிஐ\s*பின்|pin)\s+(?:சொல்ல|அனுப்ப|போட)"""),
                Tier.TIER_1_HARD_BLOCK
            )
            list += Rule(
                "t1_tamil_bank_block",
                Regex("""${TAMIL_LEAD}வங்கி\s*கணக்கு\s*(?:முடக்க|பிளாக்)"""),
                Tier.TIER_1_HARD_BLOCK
            )
            list += Rule(
                "t1_tamil_digital_arrest",
                Regex("""${TAMIL_LEAD}(?:டிஜிட்டல்\s*அரெஸ்ட்|அரெஸ்ட்\s*வாரண்ட்)"""),
                Tier.TIER_1_HARD_BLOCK
            )
            list += Rule(
                "t1_tamil_screen_share",
                Regex("""${TAMIL_LEAD}ஸ்கிரீன்\s*ஷேர்\s*பண்ண"""),
                Tier.TIER_1_HARD_BLOCK
            )
            list += Rule(
                "t1_tamil_kyc",
                Regex("""${TAMIL_LEAD}கேஒய்சி\s*அப்டேட்"""),
                Tier.TIER_1_HARD_BLOCK
            )

            // User-added keywords default to Tier 1 hard block with boundary protection
            for ((idx, kw) in customKeywords.withIndex()) {
                val n = normalize(kw)
                if (n.isEmpty()) continue
                val hasTamil = n.any { Character.UnicodeBlock.of(it) == Character.UnicodeBlock.TAMIL }
                val pattern = if (hasTamil) {
                    "$TAMIL_LEAD${Regex.escape(n)}"
                } else {
                    """\b${Regex.escape(n)}\b"""
                }
                list += Rule("t1_user_$idx", Regex(pattern), Tier.TIER_1_HARD_BLOCK)
            }

            // --- TIER 2: Soft-flag contextual / single-word terms ---
            list += Rule("t2_upi_request_collect", Regex("""\bupi\s+(?:request|collect)\b"""), Tier.TIER_2_SOFT_FLAG)
            list += Rule("t2_customs_parcel", Regex("""\bcustoms\s+parcel\b"""), Tier.TIER_2_SOFT_FLAG)
            list += Rule("t2_customs_duty_clearance", Regex("""\bcustoms\s+(?:duty|clearance)\b"""), Tier.TIER_2_SOFT_FLAG)
            list += Rule("t2_police_station", Regex("""\bpolice\s+station\b"""), Tier.TIER_2_SOFT_FLAG)
            list += Rule("t2_account_blocked", Regex("""\baccount\s+blocked\b"""), Tier.TIER_2_SOFT_FLAG)
            list += Rule("t2_bare_otp", Regex("""\botp\b|${TAMIL_LEAD}(?:ஓடிபி|ஒடிபி)"""), Tier.TIER_2_SOFT_FLAG)
            list += Rule("t2_bare_pin", Regex("""\bpin\b"""), Tier.TIER_2_SOFT_FLAG)
            list += Rule("t2_bare_kyc", Regex("""\bkyc\b|${TAMIL_LEAD}கேஒய்சி"""), Tier.TIER_2_SOFT_FLAG)
            list += Rule("t2_bare_aadhaar", Regex("""\baadhaar\b|${TAMIL_LEAD}ஆதார்"""), Tier.TIER_2_SOFT_FLAG)
            list += Rule("t2_single_police", Regex("""\bpolice\b|${TAMIL_LEAD}காவல்துறை"""), Tier.TIER_2_SOFT_FLAG)
            list += Rule("t2_single_customs", Regex("""\bcustoms\b"""), Tier.TIER_2_SOFT_FLAG)
            list += Rule("t2_single_upi", Regex("""\bupi\b"""), Tier.TIER_2_SOFT_FLAG)

            return list
        }
    }
}
