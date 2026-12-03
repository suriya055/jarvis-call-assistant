package com.surya.jarvis

import com.surya.jarvis.audio.EnergyVad
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnergyVadTest {

    private fun constantFrame(amplitude: Short, samples: Int = 320): ByteArray {
        return EnergyVad.shortsToLeBytes(ShortArray(samples) { amplitude })
    }

    @Test
    fun shortBurstBelow250msDoesNotStartSpeechOrEmitUtterance() {
        val vad = EnergyVad()
        val noise = constantFrame(80)
        val pop = constantFrame(2200)

        repeat(10) { vad.processFrame(noise) }

        // 10 frames * 20 ms = 200 ms (< 250 ms minimum)
        repeat(10) {
            val d = vad.processFrame(pop)
            assertFalse(d.isSpeechActive)
            assertEquals(EnergyVad.Event.NONE, d.event)
        }

        // Back to silence -> transient pop is discarded
        val after = vad.processFrame(noise)
        assertEquals(EnergyVad.State.SILENCE, after.state)
        assertEquals(EnergyVad.Event.NONE, after.event)
    }

    @Test
    fun adaptiveNoiseFloorFollowsBackgroundNoiseAndFreezesDuringSpeech() {
        val vad = EnergyVad(initialNoiseFloorRms = 100.0)
        val mediumNoise = constantFrame(450)

        // Feed gradual medium noise below threshold; noise floor should adapt upward without triggering speech
        // Start with frames near 250 then 450 so adaptive floor tracks upward smoothly
        repeat(20) {
            val d = vad.processFrame(constantFrame(220))
            assertFalse(d.isSpeechActive)
        }
        repeat(30) {
            val d = vad.processFrame(mediumNoise)
            assertFalse(d.isSpeechActive)
        }
        val adaptedFloor = vad.noiseFloorRms
        assertTrue("Expected noiseFloorRms to adapt above 300, was $adaptedFloor", adaptedFloor > 300.0)

        // Now feed strong speech (> adaptedFloor * 2.6); floor must stay frozen while speaking
        val speech = constantFrame(3500)
        repeat(15) { vad.processFrame(speech) }
        assertEquals(EnergyVad.State.SPEAKING, vad.state)
        assertEquals(adaptedFloor, vad.noiseFloorRms, 0.001)
    }

    @Test
    fun sustainedSpeechOpensAt250msToleratesBriefPauseAndEndsAt600msSilence() {
        val vad = EnergyVad()
        val silence = constantFrame(70)
        val speech = constantFrame(2500)

        var startedAtMs = -1L
        // 12 frames = 240 ms still MAYBE_SPEECH; 13th frame = 260 ms >= 250 ms opens SPEAKING
        for (i in 1..15) {
            val d = vad.processFrame(speech)
            if (d.event == EnergyVad.Event.SPEECH_STARTED) {
                startedAtMs = d.utteranceMs
            }
        }
        assertTrue("Expected speech to start near 260 ms, got $startedAtMs", startedAtMs in 250L..280L)

        // Brief 200 ms pause (10 silence frames) must keep SPEAKING active
        repeat(10) {
            val d = vad.processFrame(silence)
            assertEquals(EnergyVad.State.SPEAKING, d.state)
            assertEquals(EnergyVad.Event.SPEECH_FRAME, d.event)
        }

        // Continue speaking 5 frames -> resets trailing silence counter
        repeat(5) {
            val d = vad.processFrame(speech)
            assertEquals(EnergyVad.State.SPEAKING, d.state)
        }

        // Now 29 silence frames (580 ms) stay SPEAKING, 30th (600 ms) completes utterance
        repeat(29) {
            val d = vad.processFrame(silence)
            assertEquals(EnergyVad.State.SPEAKING, d.state)
        }
        val completed = vad.processFrame(silence)
        assertEquals(EnergyVad.State.SILENCE, completed.state)
        assertEquals(EnergyVad.Event.UTTERANCE_COMPLETE, completed.event)
        assertEquals(EnergyVad.EndReason.SILENCE_TIMEOUT, completed.endReason)
        assertNotNull(completed.utterancePcm)
        // Total frames buffered: (15 + 10 + 5 + 30) * 640 bytes = 38,400 bytes (includes onset pre-roll)
        assertEquals(60 * 640, completed.utterancePcm!!.size)
    }

    @Test
    fun twelveSecondCapForcesUtteranceComplete() {
        val vad = EnergyVad()
        val speech = constantFrame(3000)

        var capDecision: EnergyVad.VadDecision? = null
        // 600 frames * 20 ms = 12,000 ms
        for (i in 1..600) {
            val d = vad.processFrame(speech)
            if (d.event == EnergyVad.Event.UTTERANCE_COMPLETE) {
                capDecision = d
                break
            }
        }

        assertNotNull(capDecision)
        assertEquals(EnergyVad.EndReason.MAX_DURATION_CAP, capDecision!!.endReason)
        assertEquals(12_000L, capDecision.utteranceMs)
        assertEquals(EnergyVad.State.SILENCE, capDecision.state)
        assertEquals(600 * 640, capDecision.utterancePcm!!.size)
    }
}
