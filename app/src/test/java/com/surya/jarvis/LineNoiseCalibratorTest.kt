package com.surya.jarvis

import com.surya.jarvis.audio.LineNoiseCalibrator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LineNoiseCalibratorTest {

    @Test
    fun usesThreeTimesNoiseFloorAfterFirst1500Milliseconds() {
        val calibrator = LineNoiseCalibrator(calibrationMs = 1_500L, minimumThresholdRms = 240.0)
        repeat(20) { index ->
            calibrator.record(
                rms = if (index == 19) 1_000.0 else 100.0,
                isVadNoise = true,
                nowMs = index * 75L
            )
        }
        calibrator.record(rms = 9_000.0, isVadNoise = false, nowMs = 1_400L)

        assertNull(calibrator.finish(nowMs = 1_499L))
        assertEquals(300.0, calibrator.finish(nowMs = 1_500L)!!, 0.0)
    }

    @Test
    fun neverLowersThresholdBelowConfiguredMinimum() {
        val calibrator = LineNoiseCalibrator(calibrationMs = 1_500L, minimumThresholdRms = 240.0)
        calibrator.record(rms = 50.0, isVadNoise = true, nowMs = 0L)

        assertEquals(240.0, calibrator.finish(nowMs = 1_500L)!!, 0.0)
    }

    @Test
    fun speechAndPlaybackFramesDoNotConsumeTheCalibrationWindow() {
        val calibrator = LineNoiseCalibrator(calibrationMs = 1_500L, minimumThresholdRms = 240.0)
        calibrator.record(rms = 9_000.0, isVadNoise = false, nowMs = 0L)
        assertNull(calibrator.finish(nowMs = 2_000L))

        calibrator.record(rms = 100.0, isVadNoise = true, nowMs = 2_000L)
        assertNull(calibrator.finish(nowMs = 3_499L))
        assertEquals(300.0, calibrator.finish(nowMs = 3_500L)!!, 0.0)
    }
}
