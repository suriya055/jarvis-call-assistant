package com.surya.jarvis

import com.surya.jarvis.call.ScreeningPolicy
import com.surya.jarvis.data.M1PrefsMigration
import com.surya.jarvis.data.ScreeningEngineMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Stage4EngineModeRoutingTest {

    @Test
    fun m1PrefsMigrationTransitionsLegacyInstallsToOfflineFirstWithoutLosingToggles() {
        val fromV0 = M1PrefsMigration.migrate(storedVersion = 0, halfDuplexEnabled = true)
        assertEquals(M1PrefsMigration.CURRENT_VERSION, fromV0.version)
        assertFalse(fromV0.halfDuplexEnabled)
        assertEquals(ScreeningEngineMode.OFFLINE_AI, fromV0.engineMode)

        val fromV1 = M1PrefsMigration.migrate(storedVersion = 1, halfDuplexEnabled = true)
        assertEquals(M1PrefsMigration.CURRENT_VERSION, fromV1.version)
        assertTrue(fromV1.halfDuplexEnabled)
        assertEquals(ScreeningEngineMode.OFFLINE_AI, fromV1.engineMode)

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
            engineModeName = ScreeningEngineMode.CLOUD_GEMINI.name
        )
        assertEquals(ScreeningEngineMode.CLOUD_GEMINI, fromV3Cloud.engineMode)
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

        val cloudNoNet = ScreeningPolicy.evaluateAutoScreenEligibility(
            autoScreenEnabled = true,
            isEmergency = false,
            isSkippedContact = false,
            contactDisplayName = null,
            hasNetwork = false,
            hasApiKey = true,
            engineMode = ScreeningEngineMode.CLOUD_GEMINI
        )
        assertFalse(cloudNoNet.shouldAutoScreen)

        val cloudNoKey = ScreeningPolicy.evaluateManualScreenEligibility(
            hasNetwork = true,
            hasApiKey = false,
            alreadyTakenOver = false,
            engineMode = ScreeningEngineMode.CLOUD_GEMINI
        )
        assertFalse(cloudNoKey.shouldStartScreening)
    }
}
