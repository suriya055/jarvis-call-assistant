package com.surya.jarvis

import com.surya.jarvis.call.ConnectionWatchdog
import com.surya.jarvis.call.GreetingPlaybackPolicy
import com.surya.jarvis.call.PreflightTimeoutPolicy
import com.surya.jarvis.data.M1PrefsMigration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V16PoliciesTest {

    @Test
    fun upgradeTurnsOffLegacyHalfDuplexOnlyOnce() {
        val upgraded = M1PrefsMigration.migrate(
            storedVersion = 0,
            halfDuplexEnabled = true
        )
        assertEquals(M1PrefsMigration.CURRENT_VERSION, upgraded.version)
        assertFalse(upgraded.halfDuplexEnabled)

        val userChoiceAfterUpgrade = M1PrefsMigration.migrate(
            storedVersion = upgraded.version,
            halfDuplexEnabled = true
        )
        assertTrue(userChoiceAfterUpgrade.halfDuplexEnabled)
    }

    @Test
    fun watchdogWaitsForCallerSilenceAndEmptySendQueueThenNeverEndsBeforeThirtySecondsWithoutInbound() {
        val watchdog = ConnectionWatchdog()
        watchdog.reset(nowMs = 1_000L)
        watchdog.onCallerSpeechStarted(nowMs = 2_000L)
        assertTrue(
            watchdog.onUtteranceForwarded(
                nowMs = 2_500L,
                audioFramesForwarded = 20,
                queueSizeBytes = 1_024L
            )
        )

        assertEquals(
            ConnectionWatchdog.TimeoutAction.NONE,
            watchdog.takeTimeoutAction(nowMs = 50_000L, queueSizeBytes = 512L)
        )
        watchdog.onServerActivity(nowMs = 50_000L)
        watchdog.onCallerSpeechStopped(nowMs = 50_000L)
        watchdog.onSendQueueSizeChanged(nowMs = 51_000L, queueSizeBytes = 0L)
        assertEquals(
            ConnectionWatchdog.TimeoutAction.NONE,
            watchdog.takeTimeoutAction(nowMs = 52_000L, queueSizeBytes = 0L)
        )
        assertEquals(
            ConnectionWatchdog.TimeoutAction.PLAY_STILL_THERE,
            watchdog.takeTimeoutAction(nowMs = 62_000L, queueSizeBytes = 0L)
        )
        assertEquals(
            ConnectionWatchdog.TimeoutAction.END_CALL,
            watchdog.takeTimeoutAction(nowMs = 62_000L, queueSizeBytes = 0L, socketClosed = true)
        )
    }

    @Test
    fun watchdogWaitsForThreeSecondsOfSilenceAndHardTimeoutRequiresThirtySecondsWithoutInbound() {
        val watchdog = ConnectionWatchdog()
        watchdog.reset(nowMs = 0L)
        watchdog.onCallerSpeechStarted(nowMs = 1_000L)
        watchdog.onUtteranceForwarded(nowMs = 1_100L, audioFramesForwarded = 5, queueSizeBytes = 1_024L)
        watchdog.onCallerSpeechStopped(nowMs = 10_500L)
        watchdog.onSendQueueSizeChanged(nowMs = 10_500L, queueSizeBytes = 0L)

        assertEquals(
            ConnectionWatchdog.TimeoutAction.NONE,
            watchdog.takeTimeoutAction(nowMs = 11_000L, queueSizeBytes = 0L)
        )
        assertEquals(
            ConnectionWatchdog.TimeoutAction.PLAY_STILL_THERE,
            watchdog.takeTimeoutAction(nowMs = 20_500L, queueSizeBytes = 0L)
        )
        watchdog.onServerActivity(nowMs = 21_000L)
        assertEquals(
            ConnectionWatchdog.TimeoutAction.NONE,
            watchdog.takeTimeoutAction(nowMs = 50_999L, queueSizeBytes = 0L)
        )
        assertEquals(
            ConnectionWatchdog.TimeoutAction.END_CALL,
            watchdog.takeTimeoutAction(nowMs = 51_000L, queueSizeBytes = 0L)
        )
    }

    @Test
    fun greetingSuppressesBargeInForThreeSecondsAndOnlyUsesNonSpeechNonPlaybackNoise() {
        assertFalse(
            GreetingPlaybackPolicy.isBargeInAllowed(
                nowMs = 10_000L,
                greetingStartedAtMs = 0L,
                calibrationReady = false
            )
        )
        assertFalse(
            GreetingPlaybackPolicy.isBargeInAllowed(
                nowMs = 2_999L,
                greetingStartedAtMs = 0L,
                calibrationReady = true
            )
        )
        assertTrue(
            GreetingPlaybackPolicy.isBargeInAllowed(
                nowMs = 3_000L,
                greetingStartedAtMs = 0L,
                calibrationReady = true
            )
        )
        assertTrue(GreetingPlaybackPolicy.isCalibrationNoise(vadSpeech = false, playerWriting = false))
        assertFalse(GreetingPlaybackPolicy.isCalibrationNoise(vadSpeech = true, playerWriting = false))
        assertFalse(GreetingPlaybackPolicy.isCalibrationNoise(vadSpeech = false, playerWriting = true))
    }

    @Test
    fun preflightUsesRingDelayMinusHalfSecondAndNeverLessThanThreeAndAHalfSeconds() {
        assertEquals(3_500L, PreflightTimeoutPolicy.autoTimeoutMs(ringDelayMs = 4_000L))
        assertEquals(9_500L, PreflightTimeoutPolicy.autoTimeoutMs(ringDelayMs = 10_000L))
        assertEquals(3_500L, PreflightTimeoutPolicy.autoTimeoutMs(ringDelayMs = 2_000L))
    }
}
