package com.surya.jarvis

import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.PromptBuilder
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.security.ScamBannerText
import org.json.JSONArray
import org.junit.Assert.assertEquals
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

        assertTrue(prompt.contains("Protect the owner's private details"))
        assertTrue(prompt.contains("one short sentence and ask at most one question"))
        assertTrue(prompt.contains("You may say \"I can take a message\""))
        assertTrue(prompt.contains("Only after you have taken a message, you may say \"I will pass your message on\""))
        assertTrue(prompt.contains("Default: ask who is calling and what it is regarding"))
        assertTrue(prompt.contains("Do not instruct anyone to leave a parcel"))
        assertFalse(prompt.contains("Tell the rider to leave the parcel"))
        assertFalse(prompt.contains("Never promise to relay caller information"))
    }

    @Test
    fun deliveryPromptAllowsOnlyTheSpecifiedParcelInstruction() {
        val prompt = PromptBuilder.buildSystemPrompt(
            ownerName = "Test Owner",
            mode = GreetingMode.DELIVERY,
            language = SpeechLanguage.AUTO,
            customMissionText = ""
        )

        assertTrue(prompt.contains("ask in one question which app or company and the order name"))
        assertTrue(prompt.contains("\"Please leave the parcel at the gate or with security.\""))
        assertTrue(prompt.contains("You may say \"I can take a message\""))
        assertTrue(prompt.contains("Only after you have taken a message, you may say \"I will pass your message on\""))
        assertTrue(prompt.contains("firmly refuse OTP/PIN/UPI requests"))
    }

    @Test
    fun endCallRequiresGoodbyeOrRepeatedAnswerAndLiveToolsStayOffSpeechPath() {
        val prompt = PromptBuilder.buildSystemPrompt(
            ownerName = "Test Owner",
            mode = GreetingMode.DEFAULT,
            language = SpeechLanguage.AUTO,
            customMissionText = ""
        )
        assertTrue(prompt.contains("caller has said goodbye or has answered the same question twice"))

        val declarations: JSONArray = PromptBuilder.buildFunctionDeclarationsJson()
        val names = (0 until declarations.length()).map {
            declarations.getJSONObject(it).getString("name")
        }
        assertEquals(listOf("flag_scam", "end_call"), names)
    }

    @Test
    fun scamBannerUsesReadableCategoryInsteadOfRuleId() {
        assertTrue(ScamBannerText.forRule("t1_otp_imperative").contains("Caller asked for an OTP"))
        assertTrue(ScamBannerText.forRule("t1_anydesk").contains("remote access"))
        assertTrue(ScamBannerText.forRule("t1_upi_pin_approval").contains("PIN or UPI approval"))
        assertFalse(ScamBannerText.forRule("t1_otp_imperative").contains("t1_"))
    }

    @Test
    fun tamilAndAutoPromptsConstrainLanguageAwayFromTeluguOrKannada() {
        for (lang in listOf(SpeechLanguage.AUTO, SpeechLanguage.TAMIL, SpeechLanguage.TANGLISH)) {
            val prompt = PromptBuilder.buildSystemPrompt("Owner", GreetingMode.DEFAULT, lang, "")
            assertTrue("Prompt for $lang must warn against Telugu/Kannada", prompt.contains("NEVER Telugu, Kannada, Malayalam, or Hindi"))
        }
    }
}
