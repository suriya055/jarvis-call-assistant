package com.surya.jarvis.audio

import android.media.AudioFormat

object AudioConfig {
    const val SAMPLE_RATE_HZ = 16_000
    const val CHANNEL_COUNT_MONO = 1
    const val CHANNEL_IN_CONFIG = AudioFormat.CHANNEL_IN_MONO
    const val CHANNEL_OUT_MONO_CONFIG = AudioFormat.CHANNEL_OUT_MONO
    const val CHANNEL_OUT_STEREO_CONFIG = AudioFormat.CHANNEL_OUT_STEREO
    const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
    const val FRAME_DURATION_MS = 20
    const val FRAME_SAMPLES_16K = 320 // 16000 * 0.020
    const val FRAME_BYTES_16K_MONO = FRAME_SAMPLES_16K * 2 // 640 bytes
    const val SILENCE_WATCHDOG_MS = 3_000L
    const val NEAR_ZERO_RMS_THRESHOLD = 18.0
}
