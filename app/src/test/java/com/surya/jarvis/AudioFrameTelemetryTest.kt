package com.surya.jarvis

import com.surya.jarvis.audio.AudioFrameTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioFrameTelemetryTest {

    @Test
    fun aggregatesFrameRmsByVadAndPlaybackStateWithPercentiles() {
        val telemetry = AudioFrameTelemetry(windowMs = 1_000L)
        telemetry.record(100.0, false, false, false, 0L)
        telemetry.record(200.0, false, false, false, 100L)
        telemetry.record(300.0, false, false, false, 200L)
        telemetry.record(400.0, true, false, false, 300L)
        telemetry.record(900.0, true, true, true, 400L)

        val windows = telemetry.record(900.0, true, false, false, 1_000L)

        val noise = windows!!.single { it.vadSpeech.not() }
        assertEquals(3, noise.frames)
        assertEquals(200.0, noise.p50Rms, 0.0)
        assertEquals(300.0, noise.p95Rms, 0.0)
        assertEquals(300.0, noise.maxRms, 0.0)

        val speech = windows.single { it.vadSpeech && !it.jarvisPlaying }
        assertEquals(1, speech.frames)
        assertEquals(400.0, speech.p50Rms, 0.0)
        assertEquals(400.0, speech.p95Rms, 0.0)

        val playing = windows.single { it.jarvisPlaying }
        assertEquals(1, playing.frames)
        assertTrue(playing.playerWriting)
        assertEquals(900.0, playing.maxRms, 0.0)
    }

    @Test
    fun doesNotEmitAWindowBeforeItsIntervalExpires() {
        val telemetry = AudioFrameTelemetry(windowMs = 1_000L)
        telemetry.record(80.0, false, false, false, 1_000L)
        assertTrue(telemetry.record(90.0, false, false, false, 1_999L) == null)
    }
}
