package com.surya.jarvis

import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.PromptBuilder
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.security.ScamBannerText
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptAndScamBannerTest {

    @Test
    fun defaultPromptEnforcesReplyRulesWithoutDeliveryInstructions() {
        val prompt = PromptBuilder.buildSystemPrompt(
            ownerName = "Test Owner",
            mode = GreetingMode.DEFAULT,
            language = SpeechLanguage.AUTO,
            customMissionText = ""
        )

        assertTrue(prompt.contains("Never offer to send, share, or tell the caller any details or information"))
        assertTrue(prompt.contains("Keep replies to 1-2 short sentences"))
        assertTrue(prompt.contains("You may take a message"))
        assertTrue(prompt.contains("Default: ask who is calling and what it is regarding"))
        assertTrue(prompt.contains("Do not instruct anyone to leave a parcel"))
        assertFalse(prompt.contains("Tell the rider to leave the parcel"))
    }

    @Test
    fun deliveryPromptAllowsOnlyTheSpecifiedParcelInstruction() {
        val prompt = PromptBuilder.buildSystemPrompt(
            ownerName = "Test Owner",
            mode = GreetingMode.DELIVERY,
            language = SpeechLanguage.AUTO,
            customMissionText = ""
        )

        assertTrue(prompt.contains("Delivery: ask which app or company and the order name"))
        assertTrue(prompt.contains("You may tell the rider to leave the parcel at the gate or with security"))
        assertTrue(prompt.contains("Never offer to send, share, or tell the caller any details or information"))
        assertTrue(prompt.contains("firmly refuse OTP/PIN/UPI requests"))
    }

    @Test
    fun scamBannerUsesReadableCategoryInsteadOfRuleId() {
        assertTrue(ScamBannerText.forRule("t1_otp_imperative").contains("Caller asked for an OTP"))
        assertTrue(ScamBannerText.forRule("t1_anydesk").contains("remote access"))
        assertTrue(ScamBannerText.forRule("t1_upi_pin_approval").contains("PIN or UPI approval"))
        assertFalse(ScamBannerText.forRule("t1_otp_imperative").contains("t1_"))
    }
}
