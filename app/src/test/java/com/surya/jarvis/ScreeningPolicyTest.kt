package com.surya.jarvis

import com.surya.jarvis.call.ConnectionWatchdog
import com.surya.jarvis.call.LeakageStats
import com.surya.jarvis.call.PromptKind
import com.surya.jarvis.call.ScreeningPolicy
import com.surya.jarvis.call.TurnLatencyTracker
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.SpeechLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreeningPolicyTest {

    @Test
    fun autoScreenRequiresNetworkAndApiKeyAlongsideSettings() {
        val noNet = ScreeningPolicy.evaluateAutoScreenEligibility(
            autoScreenEnabled = true,
            isEmergency = false,
            isSkippedContact = false,
            contactDisplayName = null,
            hasNetwork = false,
            hasApiKey = true
        )
        assertFalse(noNet.shouldAutoScreen)
        assertTrue(noNet.statusNote.contains("network", ignoreCase = true))

        val noKey = ScreeningPolicy.evaluateAutoScreenEligibility(
            autoScreenEnabled = true,
            isEmergency = false,
            isSkippedContact = false,
            contactDisplayName = null,
            hasNetwork = true,
            hasApiKey = false
        )
        assertFalse(noKey.shouldAutoScreen)
        assertTrue(noKey.statusNote.contains("API key", ignoreCase = true))

        val allowed = ScreeningPolicy.evaluateAutoScreenEligibility(
            autoScreenEnabled = true,
            isEmergency = false,
            isSkippedContact = false,
            contactDisplayName = null,
            hasNetwork = true,
            hasApiKey = true
        )
        assertTrue(allowed.shouldAutoScreen)
    }

    @Test
    fun connectionWatchdogTriggersAfter10sOnlyWhileCallerIsActiveOrAwaitingReply() {
        val wd = ConnectionWatchdog(timeoutMs = 10_000L)
        wd.onConnectStarted(nowMs = 1_000L)

        // Quiet idle period with no caller speech -> should NOT trigger even after 20 s
        assertFalse(wd.isTimedOut(nowMs = 21_000L))

        // Caller starts speaking -> lastServerActivity stays at 1_000L -> active at 21_000L
        wd.onCallerActivity(nowMs = 22_000L)
        wd.onServerActivity(nowMs = 22_000L)
        assertFalse(wd.isTimedOut(nowMs = 31_999L))
        assertTrue(wd.isTimedOut(nowMs = 32_000L))

        // Server reply clears pending expectation
        wd.onServerActivity(nowMs = 32_100L)
        wd.onTurnComplete()
        assertFalse(wd.isTimedOut(nowMs = 50_000L))
    }

    @Test
    fun assetPathResolutionCoversAllModesAndLanguages() {
        assertEquals(
            "greetings/greeting_default_en.wav",
            ScreeningPolicy.assetPath(PromptKind.GREETING, GreetingMode.DEFAULT, SpeechLanguage.AUTO)
        )
        assertEquals(
            "greetings/greeting_delivery_ta.wav",
            ScreeningPolicy.assetPath(PromptKind.GREETING, GreetingMode.DELIVERY, SpeechLanguage.TAMIL)
        )
        assertEquals(
            "greetings/greeting_anti_spam_tanglish.wav",
            ScreeningPolicy.assetPath(PromptKind.GREETING, GreetingMode.ANTI_SPAM, SpeechLanguage.TANGLISH)
        )
        assertEquals(
            "greetings/scam_refusal_ta.wav",
            ScreeningPolicy.assetPath(PromptKind.SCAM_REFUSAL, GreetingMode.DEFAULT, SpeechLanguage.TAMIL)
        )
        assertEquals(
            "greetings/call_back_later_en.wav",
            ScreeningPolicy.assetPath(PromptKind.CALL_BACK_LATER, GreetingMode.DEFAULT, SpeechLanguage.ENGLISH_IN)
        )
        assertEquals(
            "greetings/goodbye_plain_tanglish.wav",
            ScreeningPolicy.assetPath(PromptKind.GOODBYE_PLAIN, GreetingMode.DEFAULT, SpeechLanguage.TANGLISH)
        )
    }

    @Test
    fun liveVoiceFollowsPlayedGreetingLanguageWithCharonEnAndKoreTaTanglishDefaults() {
        assertEquals("Charon", ScreeningPolicy.resolveLiveVoice(SpeechLanguage.ENGLISH_IN))
        assertEquals("Kore", ScreeningPolicy.resolveLiveVoice(SpeechLanguage.TAMIL))
        assertEquals("Kore", ScreeningPolicy.resolveLiveVoice(SpeechLanguage.TANGLISH))

        // AUTO plays greeting_<mode>_en.wav -> must use the English greeting voice
        val autoGreeting = ScreeningPolicy.assetPath(PromptKind.GREETING, GreetingMode.DEFAULT, SpeechLanguage.AUTO)
        assertTrue(autoGreeting.endsWith("_en.wav"))
        assertEquals("Charon", ScreeningPolicy.resolveLiveVoice(SpeechLanguage.AUTO))
        assertEquals(
            "Aoede",
            ScreeningPolicy.resolveLiveVoice(
                language = SpeechLanguage.AUTO,
                voiceEnglish = "Aoede",
                voiceTamil = "Kore",
                voiceTanglish = "Zephyr"
            )
        )
    }

    @Test
    fun turnLatencyAndDownlinkLeakageStatsComputeAccurateMetrics() {
        val latency = TurnLatencyTracker()
        latency.markCallerStopped(1_000L)
        assertEquals(420L, latency.markFirstJarvisAudio(1_420L))
        // Second chunk of same turn should return null until next caller stop
        assertNull(latency.markFirstJarvisAudio(1_460L))

        val leakage = LeakageStats()
        leakage.record(20.0)
        leakage.record(40.0)
        leakage.record(30.0)
        assertEquals(3, leakage.frames)
        assertEquals(30.0, leakage.avgRms, 0.001)
        assertEquals(40.0, leakage.maxRms, 0.001)
    }
}
