package com.surya.jarvis

import com.surya.jarvis.call.CachedGreetingPlaybackGate
import com.surya.jarvis.call.ConnectionWatchdog
import com.surya.jarvis.call.LeakageStats
import com.surya.jarvis.call.PlaybackRmsMonitor
import com.surya.jarvis.call.PromptKind
import com.surya.jarvis.call.ScreeningPolicy
import com.surya.jarvis.call.TurnLatencyTracker
import com.surya.jarvis.call.WebSocketBackpressurePolicy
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
        assertTrue(noKey.statusNote.contains("POCO Brain", ignoreCase = true))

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
    fun manualScreenRequiresNetworkAndKeyAndCannotRestartAfterTakeOver() {
        val noNetwork = ScreeningPolicy.evaluateManualScreenEligibility(
            hasNetwork = false,
            hasApiKey = true,
            alreadyTakenOver = false
        )
        assertFalse(noNetwork.shouldStartScreening)
        assertTrue(noNetwork.statusNote.contains("not answered"))

        val noKey = ScreeningPolicy.evaluateManualScreenEligibility(
            hasNetwork = true,
            hasApiKey = false,
            alreadyTakenOver = false
        )
        assertFalse(noKey.shouldStartScreening)
        assertTrue(noKey.statusNote.contains("POCO Brain"))

        val afterTakeOver = ScreeningPolicy.evaluateManualScreenEligibility(
            hasNetwork = true,
            hasApiKey = true,
            alreadyTakenOver = true
        )
        assertFalse(afterTakeOver.shouldStartScreening)
        assertTrue(afterTakeOver.statusNote.contains("Take Over"))

        val eligible = ScreeningPolicy.evaluateManualScreenEligibility(
            hasNetwork = true,
            hasApiKey = true,
            alreadyTakenOver = false
        )
        assertTrue(eligible.shouldStartScreening)
    }

    @Test
    fun manualScreenGuardRunsAnswerAndMuteOnlyAfterEligibility() {
        val actions = mutableListOf<String>()
        val blockedCases = listOf(
            Triple(false, true, false),
            Triple(true, false, false),
            Triple(true, true, true)
        )
        for ((hasNetwork, hasApiKey, alreadyTakenOver) in blockedCases) {
            val blocked = ScreeningPolicy.runIfManualScreenEligible(
                hasNetwork = hasNetwork,
                hasApiKey = hasApiKey,
                alreadyTakenOver = alreadyTakenOver
            ) {
                actions += "answer"
                actions += "mute"
            }
            assertFalse(blocked.shouldStartScreening)
            assertTrue(actions.isEmpty())
        }

        val eligible = ScreeningPolicy.runIfManualScreenEligible(
            hasNetwork = true,
            hasApiKey = true,
            alreadyTakenOver = false
        ) {
            actions += "answer"
            actions += "mute"
        }
        assertTrue(eligible.shouldStartScreening)
        assertEquals(listOf("answer", "mute"), actions)
    }

    @Test
    fun autoLanguageUsesFirstUtteranceAndDefaultsNonTamilToEnglishOrTanglish() {
        assertEquals(
            SpeechLanguage.ENGLISH_IN,
            ScreeningPolicy.detectAutoLanguage("Hi, Swiggy delivery at the gate")
        )
        assertEquals(
            SpeechLanguage.TAMIL,
            ScreeningPolicy.detectAutoLanguage("வணக்கம், டெலிவரி வந்திருக்கு")
        )
        assertEquals(
            SpeechLanguage.TANGLISH,
            ScreeningPolicy.detectAutoLanguage("sir parcel vanthuruku gate la irukken")
        )
        assertEquals(
            SpeechLanguage.ENGLISH_IN,
            ScreeningPolicy.detectAutoLanguage("Amazon delivery, parcel for Surya")
        )
    }

    @Test
    fun connectionWatchdogArmsOnlyAfterForwardedUtteranceAndDoesNotEndAfterFirstRecovery() {
        val wd = ConnectionWatchdog(timeoutMs = 10_000L)
        wd.reset(nowMs = 1_000L)

        assertFalse(wd.onUtteranceForwarded(nowMs = 22_000L, audioFramesForwarded = 0))
        assertEquals(
            ConnectionWatchdog.TimeoutAction.NONE,
            wd.takeTimeoutAction(nowMs = 40_000L, queueSizeBytes = 0L)
        )

        assertTrue(wd.onUtteranceForwarded(nowMs = 42_000L, audioFramesForwarded = 3, queueSizeBytes = 0L))
        wd.onServerActivity(nowMs = 42_000L)
        wd.onCallerSpeechStopped(nowMs = 42_000L)
        assertEquals(
            ConnectionWatchdog.TimeoutAction.PLAY_STILL_THERE,
            wd.takeTimeoutAction(nowMs = 52_000L, queueSizeBytes = 0L)
        )
        assertEquals(
            ConnectionWatchdog.TimeoutAction.NONE,
            wd.takeTimeoutAction(nowMs = 60_000L, queueSizeBytes = 0L)
        )

        assertEquals(
            ConnectionWatchdog.TimeoutAction.NONE,
            wd.takeTimeoutAction(nowMs = 71_000L, queueSizeBytes = 0L)
        )
        assertEquals(
            ConnectionWatchdog.TimeoutAction.END_CALL,
            wd.takeTimeoutAction(nowMs = 72_000L, queueSizeBytes = 0L)
        )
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
    fun cachedGreetingTextMatchesSelectedGreetingAssets() {
        assertEquals(
            "Hello, this is Jarvis, an AI assistant answering this call. May I ask who is calling and what it is regarding?",
            ScreeningPolicy.greetingText(GreetingMode.DEFAULT, SpeechLanguage.AUTO)
        )
        assertEquals(
            "Hello, நான் Jarvis பேசுறேன். Delivery call-ஆ? எந்த app-ல இருந்துன்னு சொல்றீங்களா?",
            ScreeningPolicy.greetingText(GreetingMode.DELIVERY, SpeechLanguage.TAMIL)
        )
        assertEquals(
            ScreeningPolicy.greetingText(GreetingMode.DELIVERY, SpeechLanguage.TAMIL),
            ScreeningPolicy.greetingText(GreetingMode.DELIVERY, SpeechLanguage.TANGLISH)
        )
        assertEquals(
            "greetings/greeting_delivery_ta.wav",
            ScreeningPolicy.assetPath(PromptKind.GREETING, GreetingMode.DELIVERY, SpeechLanguage.TAMIL)
        )
        assertEquals(
            ScreeningPolicy.greetingText(GreetingMode.DEFAULT, SpeechLanguage.ENGLISH_IN),
            ScreeningPolicy.greetingText(GreetingMode.CUSTOM, SpeechLanguage.ENGLISH_IN)
        )
    }

    @Test
    fun liveVoiceFollowsPlayedGreetingLanguageWithAllMaleCharonDefaults() {
        assertEquals("Charon", ScreeningPolicy.resolveLiveVoice(SpeechLanguage.ENGLISH_IN))
        assertEquals("Charon", ScreeningPolicy.resolveLiveVoice(SpeechLanguage.TAMIL))
        assertEquals("Charon", ScreeningPolicy.resolveLiveVoice(SpeechLanguage.TANGLISH))

        // AUTO plays greeting_<mode>_en.wav -> must use the English greeting voice
        val autoGreeting = ScreeningPolicy.assetPath(PromptKind.GREETING, GreetingMode.DEFAULT, SpeechLanguage.AUTO)
        assertTrue(autoGreeting.endsWith("_en.wav"))
        assertEquals("Charon", ScreeningPolicy.resolveLiveVoice(SpeechLanguage.AUTO))
        assertEquals(
            "Puck",
            ScreeningPolicy.resolveLiveVoice(
                language = SpeechLanguage.AUTO,
                voiceEnglish = "Puck",
                voiceTamil = "Fenrir",
                voiceTanglish = "Orus"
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

    @Test
    fun playbackRmsMonitorComparesPlaybackAndSilentWindowsOncePerInterval() {
        val monitor = PlaybackRmsMonitor(reportIntervalMs = 1_000L)
        assertNull(monitor.record(100.0, jarvisPlaying = true, nowMs = 0L))
        assertNull(monitor.record(300.0, jarvisPlaying = false, nowMs = 500L))

        val snapshot = monitor.record(300.0, jarvisPlaying = true, nowMs = 1_000L)
        assertEquals(2, snapshot?.playbackFrames)
        assertEquals(200.0, snapshot?.playbackAverageRms ?: 0.0, 0.001)
        assertEquals(1, snapshot?.silentFrames)
        assertEquals(300.0, snapshot?.silentAverageRms ?: 0.0, 0.001)
        assertEquals(200.0, monitor.measuredPlaybackRms, 0.001)
    }

    @Test
    fun cachedGreetingPlaybackCanBeClaimedOnlyOncePerCall() {
        val gate = CachedGreetingPlaybackGate()
        assertTrue(gate.claim())
        assertFalse(gate.claim())
        assertFalse(gate.claim())
    }

    @Test
    fun webSocketBackpressureDropsFramesOnceQueueExceedsCap() {
        assertTrue(WebSocketBackpressurePolicy.shouldEnqueueAudioFrame(0L))
        assertTrue(WebSocketBackpressurePolicy.shouldEnqueueAudioFrame(127_999L))
        assertFalse(WebSocketBackpressurePolicy.shouldEnqueueAudioFrame(128_000L))
        assertFalse(WebSocketBackpressurePolicy.shouldEnqueueAudioFrame(2_937_233L))

        // Silence/noise skipping above 24 KB reserves headroom strictly for active speech / utterance end
        assertFalse(WebSocketBackpressurePolicy.shouldSkipIdleNoiseFrame(10_000L, isSpeechActive = false, utteranceComplete = false))
        assertTrue(WebSocketBackpressurePolicy.shouldSkipIdleNoiseFrame(24_000L, isSpeechActive = false, utteranceComplete = false))
        assertFalse(WebSocketBackpressurePolicy.shouldSkipIdleNoiseFrame(64_000L, isSpeechActive = true, utteranceComplete = false))
        assertFalse(WebSocketBackpressurePolicy.shouldSkipIdleNoiseFrame(64_000L, isSpeechActive = false, utteranceComplete = true))
    }
}
