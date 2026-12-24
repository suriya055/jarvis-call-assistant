package com.surya.jarvis.audio

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin

object WavCodec {

    private const val TAG = "JarvisWavCodec"

    fun buildWavHeader(
        dataBytes: Int,
        sampleRateHz: Int = AudioConfig.SAMPLE_RATE_HZ,
        channels: Int = 1
    ): ByteArray {
        val byteRate = sampleRateHz * channels * 2
        val blockAlign = channels * 2
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM chunk size
            putShort(1) // PCM format
            putShort(channels.toShort())
            putInt(sampleRateHz)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(16) // bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }.array()
    }

    fun encodePcm16LeWavBytes(
        pcm16Le: ByteArray,
        sampleRateHz: Int = AudioConfig.SAMPLE_RATE_HZ,
        channels: Int = 1
    ): ByteArray {
        val evenLength = pcm16Le.size - (pcm16Le.size % 2)
        val header = buildWavHeader(evenLength, sampleRateHz, channels)
        val out = ByteArray(header.size + evenLength)
        System.arraycopy(header, 0, out, 0, header.size)
        System.arraycopy(pcm16Le, 0, out, header.size, evenLength)
        return out
    }

    fun writePcm16Wav(
        file: File,
        samples: ShortArray,
        sampleCount: Int,
        sampleRateHz: Int = AudioConfig.SAMPLE_RATE_HZ,
        channels: Int = 1
    ) {
        val dataBytes = sampleCount * 2
        val header = buildWavHeader(dataBytes, sampleRateHz, channels)
        val pcmBytes = ByteArray(dataBytes)
        ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples, 0, sampleCount)

        FileOutputStream(file).use { fos ->
            fos.write(header)
            fos.write(pcmBytes)
        }
    }

    /**
     * Reads a 16-bit PCM WAV file and returns mono 16 kHz ShortArray (resampling if needed).
     */
    fun readWavAs16kMono(file: File): ShortArray {
        val bytes = FileInputStream(file).use { it.readBytes() }
        return readWavBytesAs16kMono(bytes)
    }

    fun loadAssetWav16kMono(context: Context, assetPath: String): ShortArray? {
        return try {
            val bytes = context.assets.open(assetPath).use { it.readBytes() }
            readWavBytesAs16kMono(bytes)
        } catch (_: Exception) {
            null
        }
    }

    fun readWavBytesAs16kMono(bytes: ByteArray): ShortArray {
        if (bytes.size < 44) return ShortArray(0)

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val channels = buf.getShort(22).toInt()
        val sampleRate = buf.getInt(24)

        // Locate "data" chunk safely in case extra metadata chunks exist
        var offset = 12
        var dataOffset = 44
        var dataSize = bytes.size - 44
        while (offset + 8 <= bytes.size) {
            val chunkId = String(bytes, offset, 4, Charsets.US_ASCII)
            val chunkSize = buf.getInt(offset + 4)
            if (chunkId == "data") {
                dataOffset = offset + 8
                dataSize = minOf(chunkSize, bytes.size - dataOffset)
                break
            }
            offset += 8 + chunkSize
        }

        val totalShorts = dataSize / 2
        val rawShorts = ShortArray(totalShorts)
        ByteBuffer.wrap(bytes, dataOffset, totalShorts * 2)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()
            .get(rawShorts)

        val mono = if (channels <= 1) {
            rawShorts
        } else {
            val monoCount = totalShorts / channels
            ShortArray(monoCount) { i -> rawShorts[i * channels] }
        }

        if (sampleRate == AudioConfig.SAMPLE_RATE_HZ) return mono
        val outLen = ((mono.size.toLong() * AudioConfig.SAMPLE_RATE_HZ) / sampleRate).toInt() + 16
        val out = ShortArray(outLen)
        val written = AudioResampler.resampleMono16Bit(mono, mono.size, sampleRate, AudioConfig.SAMPLE_RATE_HZ, out)
        return out.copyOf(written)
    }

    fun generateSineTone16k(freqHz: Double = 1000.0, durationMs: Int = 2000, amplitude: Int = 10_000): ShortArray {
        val count = (AudioConfig.SAMPLE_RATE_HZ * durationMs) / 1000
        val out = ShortArray(count)
        val fadeSamples = (AudioConfig.SAMPLE_RATE_HZ * 20) / 1000
        for (i in 0 until count) {
            var env = 1.0
            if (i < fadeSamples) env = i.toDouble() / fadeSamples
            else if (i > count - fadeSamples) env = (count - i).toDouble() / fadeSamples
            val sample = sin(2.0 * PI * freqHz * i / AudioConfig.SAMPLE_RATE_HZ) * amplitude * env
            out[i] = sample.toInt().toShort()
        }
        return out
    }

    /**
     * Synthesizes a local offline TTS sample using Android's built-in TextToSpeech engine.
     * Falls back to a spoken-cadence modulated tone if no offline TTS engine/voice is present on the ROM.
     */
    fun generateLocalTtsSample16k(context: Context): Pair<ShortArray, String> {
        val outFile = File(context.cacheDir, "jarvis_m1_tts_sample.wav")
        val initLatch = CountDownLatch(1)
        val synthLatch = CountDownLatch(1)
        var synthSuccess = false
        var tts: TextToSpeech? = null

        try {
            tts = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val enIn = Locale("en", "IN")
                    tts?.language = enIn
                    val preferredMaleIds = listOf(
                        "en-gb-x-rjs-local",
                        "en-gb-x-gbd-local",
                        "en-gb-x-gbb-local",
                        "en-in-x-end-local",
                        "en-us-x-tpd-local",
                        "en-us-x-iom-local",
                        "en-us-x-iol-local"
                    )
                    val offlineVoices = runCatching { tts?.voices }.getOrNull().orEmpty()
                        .filter { !it.isNetworkConnectionRequired }
                    val maleVoice = preferredMaleIds.firstNotNullOfOrNull { id ->
                        offlineVoices.firstOrNull { it.name.equals(id, ignoreCase = true) }
                    }
                    if (maleVoice != null) {
                        tts?.voice = maleVoice
                    }
                    tts?.setSpeechRate(0.94f)
                    tts?.setPitch(0.90f)
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) {
                            synthSuccess = true
                            synthLatch.countDown()
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            synthLatch.countDown()
                        }
                    })
                    val res = tts?.synthesizeToFile(
                        "Hello, this is Jarvis audio test on Redmi seven A.",
                        null,
                        outFile,
                        "m1_tts"
                    )
                    if (res != TextToSpeech.SUCCESS) {
                        synthLatch.countDown()
                    }
                } else {
                    synthLatch.countDown()
                }
                initLatch.countDown()
            }

            initLatch.await(3, TimeUnit.SECONDS)
            synthLatch.await(5, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "Local TTS synthesis threw exception, using fallback cadence", e)
        } finally {
            try {
                tts?.shutdown()
            } catch (_: Exception) {
            }
        }

        if (synthSuccess && outFile.exists() && outFile.length() > 44) {
            val pcm = readWavAs16kMono(outFile)
            if (pcm.isNotEmpty()) {
                return pcm to "Android offline TextToSpeech"
            }
        }

        // Fallback if LineageOS build has no local TTS voice installed (never fake network TTS)
        Log.w(TAG, "Offline TextToSpeech unavailable; falling back to synthesized cadence audio")
        val fallback = buildFallbackCadence16k()
        return fallback to "Fallback local cadence (no offline TTS voice on ROM)"
    }

    private fun buildFallbackCadence16k(): ShortArray {
        val freqs = doubleArrayOf(330.0, 440.0, 523.25, 440.0, 659.25)
        val segSamples = (AudioConfig.SAMPLE_RATE_HZ * 280) / 1000
        val gapSamples = (AudioConfig.SAMPLE_RATE_HZ * 60) / 1000
        val total = freqs.size * (segSamples + gapSamples)
        val out = ShortArray(total)
        var pos = 0
        for (f in freqs) {
            val seg = generateSineTone16k(f, 280, 9000)
            System.arraycopy(seg, 0, out, pos, seg.size)
            pos += seg.size + gapSamples
        }
        return out
    }
}
