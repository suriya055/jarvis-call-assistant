package com.surya.jarvis.security

object ScamBannerText {

    fun forRule(ruleId: String?): String {
        val rule = ruleId.orEmpty().lowercase()
        return when {
            "otp" in rule -> "Caller asked for an OTP. Jarvis refused to share sensitive information."
            "pin" in rule || "upi" in rule ->
                "Caller asked for a PIN or UPI approval. Jarvis refused to share sensitive information."
            "anydesk" in rule || "teamviewer" in rule || "screen_share" in rule ->
                "Caller requested remote access or screen sharing. Jarvis refused."
            "aadhaar" in rule || "kyc" in rule ->
                "Caller requested identity or KYC information. Jarvis refused to share sensitive information."
            "digital_arrest" in rule || "arrest" in rule || "cbi" in rule ->
                "Caller used an arrest or law-enforcement threat. Jarvis refused."
            else -> "Caller made a suspicious request. Jarvis refused and ended the screening."
        }
    }
}
