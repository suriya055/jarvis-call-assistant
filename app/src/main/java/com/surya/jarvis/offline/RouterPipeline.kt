package com.surya.jarvis.offline

import com.surya.jarvis.call.PromptKind

/**
 * Deterministic guard + LlamaRouterClient pipeline + Turn-1 hangup policy.
 */
object RouterPipeline {

    private val DELIVERY_BRAND_OR_CONTEXT = Regex(
        "\\b(swiggy|zomato|amazon|flipkart|meesho|ekart|delhivery|bluedart|dtdc|zepto|blinkit|parcel|courier|delivery|order|gate|security)\\b"
    )
    private val DELIVERY_OTP_PHRASE = Regex(
        "\\b(delivery\\s+otp|otp\\s+sollunga|otp\\s+for\\s+delivery|parcel\\s+handover)\\b"
    )
    private val SCAM_THREAT_CUES = Regex(
        "\\b(bank\\s+kyc|kyc\\s+block|account\\s+(block|blocked|freeze|frozen|suspend|suspended)|" +
            "digital\\s+arrest|anydesk|teamviewer|cvv|upi\\s+pin|collect\\s+request|" +
            "power\\s+cut|electricity\\s+bill|sim\\s+deactivat|aadhaar\\s+seized|pan\\s+seized|" +
            "telegram\\s+task|processing\\s+fee|lottery|kbc)\\b"
    )
    private val POLICE_OR_AGENCY_THREAT = Regex(
        "\\b(cbi|customs|police|ncb|ed)\\b.*\\b(warrant|seized|drugs|penalty|money|arrest)\\b"
    )
    private val FRIEND_FAMILY_DELIVERY_CUES = Regex(
        "\\b(friend|nanban|machan|machi|da|appa|amma|anna|akka|thambi|tangachi|family|wife|husband|swiggy|zomato|amazon|flipkart|parcel|delivery)\\b"
    )

    fun normalizeInput(raw: String): String {
        return raw.trim()
            .lowercase()
            .replace(Regex("[!?.,;:'\"-]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /**
     * Evaluates deterministic guards first; falls back to [LlamaRouterClient.classify].
     */
    suspend fun route(transcript: String, client: LlamaRouterClient): RouterResult {
        val norm = normalizeInput(transcript)
        if (norm.isEmpty()) {
            return RouterResult(CallerLabel.OTHER, RouterSource.FALLBACK_PARSE, 0L)
        }

        val hasScamThreat = SCAM_THREAT_CUES.containsMatchIn(norm) ||
            POLICE_OR_AGENCY_THREAT.containsMatchIn(norm)
        if (hasScamThreat) {
            return RouterResult(
                label = CallerLabel.SCAM,
                source = RouterSource.GUARD_SCAM,
                latencyMs = 1L,
                rawOutput = "GUARD_SCAM"
            )
        }

        val hasDeliveryContext = DELIVERY_BRAND_OR_CONTEXT.containsMatchIn(norm)
        val hasDeliveryOtp = DELIVERY_OTP_PHRASE.containsMatchIn(norm)
        if (hasDeliveryContext && (hasDeliveryOtp || norm.contains("otp"))) {
            return RouterResult(
                label = CallerLabel.DELIVERY,
                source = RouterSource.GUARD_DELIVERY,
                latencyMs = 1L,
                rawOutput = "GUARD_DELIVERY"
            )
        }

        return client.classify(transcript)
    }

    /**
     * Strict Turn-1 Scam-Only Hangup Rule:
     * - Turn 1: auto hangup permitted ONLY when final label is SCAM (via GUARD_SCAM or confirmed LLM SCAM
     *   without contradicting friend/family/delivery cues).
     * - SPAM, FRIEND, FAMILY, DELIVERY, WORK, OTHER never auto hangup on Turn 1.
     */
    fun shouldHangUpOnTurn(turnIndex: Int, result: RouterResult, transcript: String): Boolean {
        if (result.label != CallerLabel.SCAM) return false
        if (turnIndex <= 1) {
            if (result.source == RouterSource.GUARD_SCAM) return true
            val norm = normalizeInput(transcript)
            return !FRIEND_FAMILY_DELIVERY_CUES.containsMatchIn(norm)
        }
        return true
    }

    /**
     * Maps all 7 CallerLabels to existing Charon WAV PromptKind assets.
     */
    fun promptKindForLabel(label: CallerLabel): PromptKind = when (label) {
        CallerLabel.FRIEND -> PromptKind.ONE_MOMENT
        CallerLabel.FAMILY -> PromptKind.ONE_MOMENT
        CallerLabel.DELIVERY -> PromptKind.LEAVE_MESSAGE_AFTER_BEEP
        CallerLabel.WORK -> PromptKind.LEAVE_MESSAGE_AFTER_BEEP
        CallerLabel.SPAM -> PromptKind.CALL_BACK_LATER
        CallerLabel.SCAM -> PromptKind.SCAM_REFUSAL
        CallerLabel.OTHER -> PromptKind.PLEASE_REPEAT
    }
}
