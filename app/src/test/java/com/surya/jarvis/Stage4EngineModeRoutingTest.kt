package com.surya.jarvis

import com.surya.jarvis.call.MidCallFailurePolicy
import com.surya.jarvis.call.ScreeningModeReadiness
import com.surya.jarvis.call.ScreeningPolicy
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.data.M1PrefsMigration
import com.surya.jarvis.data.ScreeningEngineMode
import com.surya.jarvis.offline.OfflineModelAvailability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Stage4EngineModeRoutingTest {

    @Test
    fun m1PrefsMigrationTransitionsLegacyInstallsToAutoHybridWithoutLosingToggles() {
        val fromV0 = M1PrefsMigration.migrate(storedVersion = 0, halfDuplexEnabled = true)
        assertEquals(M1PrefsMigration.CURRENT_VERSION, fromV0.version)
        assertFalse(fromV0.halfDuplexEnabled)
        assertEquals(ScreeningEngineMode.AUTO_HYBRID, fromV0.engineMode)

        val fromV1 = M1PrefsMigration.migrate(storedVersion = 1, halfDuplexEnabled = true)
        assertEquals(M1PrefsMigration.CURRENT_VERSION, fromV1.version)
        assertTrue(fromV1.halfDuplexEnabled)
        assertEquals(ScreeningEngineMode.AUTO_HYBRID, fromV1.engineMode)

        val fromV2OfflineTaker = M1PrefsMigration.migrate(
            storedVersion = 2,
            halfDuplexEnabled = false,
            offlineMessageTakerEnabled = true
        )
        assertEquals(ScreeningEngineMode.OFFLINE_MESSAGE_ONLY, fromV2OfflineTaker.engineMode)
        assertTrue(fromV2OfflineTaker.offlineMessageTakerEnabled)

        val fromV3Cloud = M1PrefsMigration.migrate(
            storedVersion = 3,
            halfDuplexEnabled = false,
            offlineMessageTakerEnabled = false,
            engineModeName = "CLOUD_GEMINI"
        )
        assertEquals(ScreeningEngineMode.AUTO_HYBRID, fromV3Cloud.engineMode)

        val fromV3Remote = M1PrefsMigration.migrate(
            storedVersion = 3,
            halfDuplexEnabled = false,
            offlineMessageTakerEnabled = false,
            engineModeName = ScreeningEngineMode.REMOTE_BRAIN.name
        )
        assertEquals(ScreeningEngineMode.AUTO_HYBRID, fromV3Remote.engineMode)

        val fromV4Remote = M1PrefsMigration.migrate(
            storedVersion = 4,
            halfDuplexEnabled = false,
            offlineMessageTakerEnabled = false,
            engineModeName = ScreeningEngineMode.REMOTE_BRAIN.name
        )
        assertEquals(ScreeningEngineMode.REMOTE_BRAIN, fromV4Remote.engineMode)
    }

    @Test
    fun screeningPolicyModeMatrixOnlyBlocksNoNetworkOrKeyInCloudOnlyMode() {
        val offlineModes = listOf(
            ScreeningEngineMode.OFFLINE_AI,
            ScreeningEngineMode.OFFLINE_MESSAGE_ONLY,
            ScreeningEngineMode.AUTO_HYBRID
        )
        for (mode in offlineModes) {
            val autoDecision = ScreeningPolicy.evaluateAutoScreenEligibility(
                autoScreenEnabled = true,
                isEmergency = false,
                isSkippedContact = false,
                contactDisplayName = null,
                hasNetwork = false,
                hasApiKey = false,
                engineMode = mode
            )
            assertTrue("Mode $mode should allow auto-screen offline", autoDecision.shouldAutoScreen)

            val manualDecision = ScreeningPolicy.evaluateManualScreenEligibility(
                hasNetwork = false,
                hasApiKey = false,
                alreadyTakenOver = false,
                engineMode = mode
            )
            assertTrue("Mode $mode should allow manual screen offline", manualDecision.shouldStartScreening)
        }

        val remoteNoNet = ScreeningPolicy.evaluateAutoScreenEligibility(
            autoScreenEnabled = true,
            isEmergency = false,
            isSkippedContact = false,
            contactDisplayName = null,
            hasNetwork = false,
            hasApiKey = true,
            engineMode = ScreeningEngineMode.REMOTE_BRAIN
        )
        assertFalse(remoteNoNet.shouldAutoScreen)

        val remoteNotPaired = ScreeningPolicy.evaluateManualScreenEligibility(
            hasNetwork = true,
            hasApiKey = false,
            alreadyTakenOver = false,
            engineMode = ScreeningEngineMode.REMOTE_BRAIN
        )
        assertFalse(remoteNotPaired.shouldStartScreening)
    }

    @Test
    fun midCallFailurePolicyRoutesAutoHybridToOfflineAiOrMessageTakerWhileCloudOnlyHangsUp() {
        assertEquals(
            MidCallFailurePolicy.Action.FALLBACK_TO_OFFLINE_AI,
            MidCallFailurePolicy.decide(
                engineMode = ScreeningEngineMode.AUTO_HYBRID,
                isCloudEngine = true,
                offlineModelReady = true
            )
        )
        assertEquals(
            MidCallFailurePolicy.Action.FALLBACK_TO_MESSAGE_TAKER,
            MidCallFailurePolicy.decide(
                engineMode = ScreeningEngineMode.AUTO_HYBRID,
                isCloudEngine = true,
                offlineModelReady = false
            )
        )
        assertEquals(
            MidCallFailurePolicy.Action.FALLBACK_TO_MESSAGE_TAKER,
            MidCallFailurePolicy.decide(
                engineMode = ScreeningEngineMode.AUTO_HYBRID,
                isCloudEngine = false,
                offlineModelReady = true
            )
        )
        assertEquals(
            MidCallFailurePolicy.Action.FALLBACK_TO_MESSAGE_TAKER,
            MidCallFailurePolicy.decide(
                engineMode = ScreeningEngineMode.OFFLINE_AI,
                isCloudEngine = false,
                offlineModelReady = true
            )
        )
        assertEquals(
            MidCallFailurePolicy.Action.HANG_UP_CALL_BACK_LATER,
            MidCallFailurePolicy.decide(
                engineMode = ScreeningEngineMode.REMOTE_BRAIN,
                isCloudEngine = true,
                offlineModelReady = true
            )
        )
    }

    @Test
    fun screeningModeReadinessFlagsMissingCloudPrereqsAndTamilOrCustomOfflineCaveats() {
        val remoteNotPaired = ScreeningModeReadiness.evaluate(
            mode = ScreeningEngineMode.REMOTE_BRAIN,
            language = SpeechLanguage.TAMIL,
            greetingMode = GreetingMode.CUSTOM,
            hasNetwork = true,
            hasApiKey = false,
            offlineModelReady = true,
            offlineModelDetail = "READY",
            hasZipformerFallback = true
        )
        assertFalse(remoteNotPaired.ready)
        assertTrue(remoteNotPaired.headline.contains("POCO Brain not paired"))

        val autoHybridTamil = ScreeningModeReadiness.evaluate(
            mode = ScreeningEngineMode.AUTO_HYBRID,
            language = SpeechLanguage.TAMIL,
            greetingMode = GreetingMode.CUSTOM,
            hasNetwork = false,
            hasApiKey = true,
            offlineModelReady = true,
            offlineModelDetail = "READY (Whisper)",
            hasZipformerFallback = false
        )
        assertTrue(autoHybridTamil.ready)
        assertTrue(autoHybridTamil.warnings.any { it.contains("Zipformer fallback") })
        assertTrue(autoHybridTamil.warnings.any { it.contains("Tamil") })
        assertTrue(autoHybridTamil.warnings.any { it.contains("Custom mission") })
    }

    @Test
    fun whisperLanguageMappingUsesEnForEnglishInAndAutoForMultilingual() {
        assertEquals("en", OfflineModelAvailability.whisperLanguageFor(SpeechLanguage.ENGLISH_IN))
        assertEquals("", OfflineModelAvailability.whisperLanguageFor(SpeechLanguage.AUTO))
        assertEquals("", OfflineModelAvailability.whisperLanguageFor(SpeechLanguage.TAMIL))
        assertEquals("", OfflineModelAvailability.whisperLanguageFor(SpeechLanguage.TANGLISH))
    }
}
