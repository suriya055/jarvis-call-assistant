package com.surya.jarvis.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AudioResamplerTest {

    @Test
    fun resample48kTo16kPreservesLengthAndTone() {
        val inSamples = ShortArray(960) { i ->
            (kotlin.math.sin(2.0 * kotlin.math.PI * 1000.0 * i / 48_000.0) * 10_000).toInt().toShort()
        }
        val out = ShortArray(400)
        val written = AudioResampler.resampleMono16Bit(inSamples, inSamples.size, 48_000, 16_000, out)
        assertEquals(320, written)
        val peak = out.take(written).maxOf { kotlin.math.abs(it.toInt()) }
        assertTrue("Expected non-zero tone peak, got $peak", peak > 8000)
    }

    @Test
    fun monoToStereoDuplicatesSamples() {
        val mono = shortArrayOf(100, -200, 300)
        val stereo = ShortArray(6)
        val written = AudioResampler.monoToStereo(mono, 3, stereo)
        assertEquals(6, written)
        assertEquals(100.toShort(), stereo[0])
        assertEquals(100.toShort(), stereo[1])
        assertEquals((-200).toShort(), stereo[2])
        assertEquals((-200).toShort(), stereo[3])
    }

    @Test
    fun wavCodecRoundTrip() {
        val tmp = File.createTempFile("jarvis_test", ".wav")
        tmp.deleteOnExit()
        val tone = WavCodec.generateSineTone16k(1000.0, 100, 8000)
        WavCodec.writePcm16Wav(tmp, tone, tone.size, 16_000, 1)
        val readBack = WavCodec.readWavAs16kMono(tmp)
        assertEquals(tone.size, readBack.size)
        assertEquals(tone[40], readBack[40])
    }
}
