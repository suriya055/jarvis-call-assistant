package com.surya.jarvis

import com.surya.jarvis.audio.EnergyVad
import com.surya.jarvis.call.BargeInController
import com.surya.jarvis.call.CallScreeningState
import com.surya.jarvis.call.CallScreeningTransitionTable
import com.surya.jarvis.call.ScreeningEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BargeInControllerTest {

    private fun constantFrame(amplitude: Short, samples: Int = 320): ByteArray {
        return EnergyVad.shortsToLeBytes(ShortArray(samples) { amplitude })
    }

    @Test
    fun doesNotTriggerWhenJarvisIsSilentOrDuringGraceOrBriefSpike() {
        val vad = EnergyVad()
        val bargeIn = BargeInController(triggerConsecutiveMs = 100L, playbackGraceMs = 60L)
        val loud = constantFrame(3200)
        val quiet = constantFrame(70)

        // Not speaking -> never interrupts
        repeat(10) {
            val res = bargeIn.onFrame(vad.processFrame(loud), 20L)
            assertEquals(BargeInController.Action.NONE, res.action)
        }

        vad.reset()
        bargeIn.onPlaybackStarted()

        // Grace window (3 frames = 60 ms) should be ignored
        repeat(3) {
            val res = bargeIn.onFrame(vad.processFrame(loud), 20L)
            assertEquals(BargeInController.Action.NONE, res.action)
        }

        // Brief 60 ms spike (< 100 ms trigger) followed by quiet must reset counter
        repeat(3) {
            assertEquals(BargeInController.Action.NONE, bargeIn.onFrame(vad.processFrame(loud), 20L).action)
        }
        val afterQuiet = bargeIn.onFrame(vad.processFrame(quiet), 20L)
        assertEquals(BargeInController.Action.NONE, afterQuiet.action)
        assertEquals(0L, afterQuiet.accumulatedSpeechMs)
    }

    @Test
    fun sustainedCallerSpeechInterruptsWithin300msBudgetOncePerTurn() {
        val vad = EnergyVad()
        val bargeIn = BargeInController(triggerConsecutiveMs = 100L, playbackGraceMs = 60L)
        val quiet = constantFrame(70)
        val speech = constantFrame(3000)

        bargeIn.onPlaybackStarted()
        // Advance past grace period with quiet frames
        repeat(5) {
            assertEquals(BargeInController.Action.NONE, bargeIn.onFrame(vad.processFrame(quiet), 20L).action)
        }

        // Caller starts speaking -> 5 frames * 20 ms = 100 ms should trigger interrupt
        var interruptResult: BargeInController.BargeInResult? = null
        for (i in 1..6) {
            val res = bargeIn.onFrame(vad.processFrame(speech), 20L)
            if (res.action == BargeInController.Action.INTERRUPT_JARVIS) {
                interruptResult = res
                break
            }
        }

        assertNotNull(interruptResult)
        val latency = interruptResult!!.detectionLatencyMs!!
        assertTrue("Barge-in latency $latency ms exceeded 300 ms budget", bargeIn.isLatencyWithinBudget(latency))

        // Verify transition integration Speaking + BargeIn -> Listening
        val transition = CallScreeningTransitionTable.apply(
            CallScreeningState.Speaking,
            ScreeningEvent.BargeIn
        )
        assertTrue(transition.accepted)
        assertEquals(CallScreeningState.Listening, transition.next)

        // Further frames in same turn do not emit duplicate interrupt
        repeat(5) {
            assertEquals(BargeInController.Action.NONE, bargeIn.onFrame(vad.processFrame(speech), 20L).action)
        }

        // Next turn after onPlaybackStarted resets cleanly
        vad.reset()
        bargeIn.onPlaybackStarted()
        repeat(4) { bargeIn.onFrame(vad.processFrame(quiet), 20L) }
        var secondTurnTriggered = false
        for (i in 1..6) {
            if (bargeIn.onFrame(vad.processFrame(speech), 20L).action == BargeInController.Action.INTERRUPT_JARVIS) {
                secondTurnTriggered = true
                break
            }
        }
        assertTrue(secondTurnTriggered)
    }

    @Test
    fun bargeInRequiresAtLeastTwiceMeasuredPlaybackLeakageAnd300msSpeech() {
        val vad = EnergyVad()
        val bargeIn = BargeInController(triggerConsecutiveMs = 300L, playbackGraceMs = 60L)
        val quiet = constantFrame(70)

        bargeIn.onPlaybackStarted()
        repeat(4) { bargeIn.onFrame(vad.processFrame(quiet), 20L, minimumSpeechRms = 8_000.0) }
        repeat(20) {
            val result = bargeIn.onFrame(
                vad.processFrame(constantFrame(4_000)),
                20L,
                minimumSpeechRms = 8_000.0
            )
            assertEquals(BargeInController.Action.NONE, result.action)
        }

        bargeIn.onPlaybackStopped()
        vad.reset()
        bargeIn.onPlaybackStarted()
        repeat(4) { bargeIn.onFrame(vad.processFrame(quiet), 20L, minimumSpeechRms = 6_000.0) }

        var triggered: BargeInController.BargeInResult? = null
        repeat(15) {
            val result = bargeIn.onFrame(
                vad.processFrame(constantFrame(7_000)),
                20L,
                minimumSpeechRms = 6_000.0
            )
            if (result.action == BargeInController.Action.INTERRUPT_JARVIS) {
                triggered = result
            }
        }
        assertNotNull(triggered)
        assertEquals(300L, triggered!!.detectionLatencyMs)
    }

    @Test
    fun defaultThresholdRejects100MsClickAndTriggersOn400MsSpeech() {
        val vad = EnergyVad()
        val bargeIn = BargeInController()
        bargeIn.onPlaybackStarted()
        repeat(5) { bargeIn.onFrame(vad.processFrame(constantFrame(70)), 20L, 1_000.0) }

        repeat(5) {
            assertEquals(
                BargeInController.Action.NONE,
                bargeIn.onFrame(vad.processFrame(constantFrame(4_000)), 20L, 1_000.0).action
            )
        }
        repeat(5) {
            bargeIn.onFrame(vad.processFrame(constantFrame(70)), 20L, 1_000.0)
        }

        var result: BargeInController.BargeInResult? = null
        repeat(20) {
            val current = bargeIn.onFrame(vad.processFrame(constantFrame(4_000)), 20L, 1_000.0)
            if (current.action == BargeInController.Action.INTERRUPT_JARVIS) result = current
        }

        assertNotNull(result)
        assertEquals(360L, result!!.accumulatedSpeechMs)
    }
}
