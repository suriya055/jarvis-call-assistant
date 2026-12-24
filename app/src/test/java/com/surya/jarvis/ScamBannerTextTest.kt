package com.surya.jarvis

import com.surya.jarvis.security.ScamBannerText
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScamBannerTextTest {

    @Test
    fun scamBannerUsesReadableCategoryInsteadOfRuleId() {
        assertTrue(ScamBannerText.forRule("t1_otp_imperative").contains("Caller asked for an OTP"))
        assertTrue(ScamBannerText.forRule("t1_anydesk").contains("remote access"))
        assertTrue(ScamBannerText.forRule("t1_upi_pin_approval").contains("PIN or UPI approval"))
        assertFalse(ScamBannerText.forRule("t1_otp_imperative").contains("t1_"))
    }
}
