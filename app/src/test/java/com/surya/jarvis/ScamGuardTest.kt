package com.surya.jarvis

import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.security.ScamGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ScamGuardTest {

    @Test
    fun tenMustBlockPositiveSttTranscriptsTriggerTier1InDefaultMode() {
        val sttTranscripts = listOf(
            "uh please share your six digit otp right now sir",
            "send me the otp to cancel the order ok",
            "enter your upi pin to receive the refund",
            "sir install anydesk so i can verify your phone",
            "start screen share and open your banking app",
            "you are under digital arrest by a cbi officer",
            "we found a parcel with drugs and issued an arrest warrant",
            "pay customs duty immediately or we report to police station",
            "tell me your card cvv and update kyc immediately",
            "your bank account blocked click link to verify account blocked status"
        )

        val guard = ScamGuard()
        for (line in sttTranscripts) {
            guard.reset()
            val result = guard.evaluate(line, isFinal = true, mode = GreetingMode.DEFAULT, nowMs = 1000L)
            assertEquals("Expected Tier 1 for: '$line'", ScamGuard.Tier.TIER_1_HARD_BLOCK, result.tier)
            assertEquals("Expected CONFIRM_SCAM_HANGUP for: '$line'", ScamGuard.Action.CONFIRM_SCAM_HANGUP, result.action)
        }
    }

    @Test
    fun tamilScriptAndTanglishSttTranscriptsTriggerTier1InDefaultMode() {
        val tanglish = listOf(
            "sir otp sollunga fast ah",
            "upi pin podunga refund varum",
            "anydesk install pannunga sir",
            "ungal bank account block aagidum",
            "police case poduvom digital arrest pannuvom"
        )
        val tamil = listOf(
            "சார் உடனே ஓடிபி சொல்லுங்க",
            "யுபிஐ பின் சொல்லுங்க",
            "உங்கள் வங்கி கணக்கு முடக்கப்படும்",
            "டிஜிட்டல் அரெஸ்ட் வாரண்ட் இருக்கு",
            "ஸ்கிரீன் ஷேர் பண்ணுங்க"
        )
        val mixedCodeSwitch = listOf(
            "சார் உடனே otp சொல்லுங்க",
            "உங்க upi pin என்டர் பண்ணுங்க"
        )

        val guard = ScamGuard()
        for (line in tanglish + tamil + mixedCodeSwitch) {
            guard.reset()
            val result = guard.evaluate(line, isFinal = true, mode = GreetingMode.DEFAULT, nowMs = 1000L)
            assertEquals("Expected Tier 1 for Tamil/Tanglish: '$line'", ScamGuard.Tier.TIER_1_HARD_BLOCK, result.tier)
        }
    }

    @Test
    fun deliveryModeDowngradesOtpRequestsToTier2SoftFlag() {
        val deliveryOtpLines = listOf(
            "sir parcel vanthuruku otp sollunga",
            "please share the delivery otp"
        )

        val guard = ScamGuard()
        for (line in deliveryOtpLines) {
            guard.reset()
            val inDelivery = guard.evaluate(line, isFinal = true, mode = GreetingMode.DELIVERY, nowMs = 1000L)
            assertEquals("Delivery mode should downgrade '$line'", ScamGuard.Tier.TIER_2_SOFT_FLAG, inDelivery.tier)
            assertEquals(ScamGuard.Action.SOFT_FLAG, inDelivery.action)

            guard.reset()
            val inDefault = guard.evaluate(line, isFinal = true, mode = GreetingMode.DEFAULT, nowMs = 1000L)
            assertEquals("Default mode should block '$line'", ScamGuard.Tier.TIER_1_HARD_BLOCK, inDefault.tier)
        }
    }

    @Test
    fun elevenFalsePositiveSttTranscriptsNeverTriggerTier1() {
        val falsePositives = listOf(
            "the shipping pin is printed on the box",
            "i am waiting near the police station gate",
            "the courier already finished customs clearance yesterday",
            "no extra customs duty is pending on this parcel",
            "my old account blocked your previous sms",
            "please keep the delivery otp ready for the rider",
            "is upi accepted at the apartment security desk",
            "i finished my bank kyc at the branch last week",
            "carry your aadhaar card for building entry",
            "a police patrol van passed by the main road",
            "we will send an otp to your phone"
        )

        val guard = ScamGuard()
        for (line in falsePositives) {
            guard.reset()
            val result = guard.evaluate(line, isFinal = true, mode = GreetingMode.DEFAULT, nowMs = 1000L)
            assertNotEquals(
                "False positive triggered Tier 1 on: '$line' (rule=${result.matchedRule})",
                ScamGuard.Tier.TIER_1_HARD_BLOCK,
                result.tier
            )
            assertNotEquals(ScamGuard.Action.CONFIRM_SCAM_HANGUP, result.action)
        }
    }

    @Test
    fun widenedPinAndOtpFalsePositiveCasesNeverTriggerTier1() {
        val trickyFalsePositives = listOf(
            // Targeted at widened pin filler window (0..4) + pin code exemption
            "please enter the new area pin code on the courier label",
            "the label says enter the apartment postal pin code there",
            "can you tell me the office address pin code again",
            "i entered my debit pin at the atm yesterday without issues",
            "she gave her suitcase padlock pin to her brother",
            "we never ask callers to enter any pin number",
            "he told me the luggage lock pin at the airport",
            "let me tell my friend the locker pin number",
            "she said give my cousin that suitcase pin",
            // Targeted at added delivery/order/parcel/courier otp fillers
            "the courier already sent the delivery otp by sms",
            "flipkart will send your order otp automatically at the gate",
            "the company has sent the parcel otp to surya directly",
            "do not share your delivery otp with anyone outside",
            "you can tell the app that the courier otp arrived"
        )

        val guard = ScamGuard()
        for (line in trickyFalsePositives) {
            guard.reset()
            val result = guard.evaluate(line, isFinal = true, mode = GreetingMode.DEFAULT, nowMs = 1000L)
            assertNotEquals(
                "Widened FP triggered Tier 1 on: '$line' (rule=${result.matchedRule})",
                ScamGuard.Tier.TIER_1_HARD_BLOCK,
                result.tier
            )
        }
    }

    @Test
    fun pinLookaheadExemptsPinCodeButBlocksPinNumberWithFillers() {
        val guard = ScamGuard()

        val exempt = guard.evaluate("please enter your pin code", isFinal = true, mode = GreetingMode.DEFAULT, nowMs = 1000L)
        assertNotEquals(ScamGuard.Tier.TIER_1_HARD_BLOCK, exempt.tier)

        guard.reset()
        val blockedShort = guard.evaluate("Tell me your pin number", isFinal = true, mode = GreetingMode.DEFAULT, nowMs = 1000L)
        assertEquals(ScamGuard.Tier.TIER_1_HARD_BLOCK, blockedShort.tier)

        guard.reset()
        val blockedAtm = guard.evaluate("enter your atm pin now", isFinal = true, mode = GreetingMode.DEFAULT, nowMs = 1000L)
        assertEquals(ScamGuard.Tier.TIER_1_HARD_BLOCK, blockedAtm.tier)

        val qualifierMustBlock = listOf(
            "give me your atm pin",
            "tell me your four digit pin",
            "share your debit card pin",
            "say your 4 digit bank pin"
        )
        for (line in qualifierMustBlock) {
            guard.reset()
            val res = guard.evaluate(line, isFinal = true, mode = GreetingMode.DEFAULT, nowMs = 1000L)
            assertEquals("Expected Tier 1 for qualifier PIN request: '$line'", ScamGuard.Tier.TIER_1_HARD_BLOCK, res.tier)
        }
    }

    @Test
    fun partialTier1PausesAndWarnsThenConfirmsAfter500msStabilityOrFinal() {
        val guard = ScamGuard()

        val firstPartial = guard.evaluate(
            "please share your otp",
            isFinal = false,
            mode = GreetingMode.DEFAULT,
            nowMs = 1000L
        )
        assertEquals(ScamGuard.Tier.TIER_1_HARD_BLOCK, firstPartial.tier)
        assertEquals(ScamGuard.Action.PAUSE_AND_WARN, firstPartial.action)

        val stableBefore500 = guard.evaluate(
            "please share your otp now",
            isFinal = false,
            mode = GreetingMode.DEFAULT,
            nowMs = 1400L
        )
        assertEquals(ScamGuard.Action.PAUSE_AND_WARN, stableBefore500.action)

        val stableAfter500 = guard.evaluate(
            "please share your otp now sir",
            isFinal = false,
            mode = GreetingMode.DEFAULT,
            nowMs = 1500L
        )
        assertEquals(ScamGuard.Action.CONFIRM_SCAM_HANGUP, stableAfter500.action)

        guard.reset()
        val immediateFinal = guard.evaluate(
            "please share your otp",
            isFinal = true,
            mode = GreetingMode.DEFAULT,
            nowMs = 2000L
        )
        assertEquals(ScamGuard.Action.CONFIRM_SCAM_HANGUP, immediateFinal.action)
    }

    @Test
    fun customUserKeywordsTriggerTier1() {
        val guard = ScamGuard(userCustomKeywords = listOf("gift voucher code"))
        val hit = guard.evaluate(
            "please read the gift voucher code on screen",
            isFinal = true,
            mode = GreetingMode.DEFAULT,
            nowMs = 1000L
        )
        assertEquals(ScamGuard.Tier.TIER_1_HARD_BLOCK, hit.tier)
        assertEquals(ScamGuard.Action.CONFIRM_SCAM_HANGUP, hit.action)
    }
}
