package com.surya.jarvis.offline

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.surya.jarvis.audio.AudioConfig
import com.surya.jarvis.security.ModelIntegrityVerifier
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Bounded rolling PCM16-LE -> [-1, 1] float utterance buffer for offline Whisper decoding.
 * Keeps up to [maxSamples] most recent samples (30 s at 16 kHz = 480,000 samples) without OOM risk.
 */
class PcmUtteranceBuffer(
    private val maxSamples: Int = MAX_UTT_SAMPLES
) {
    private val ring = FloatArray(maxSamples.coerceAtLeast(1))
    private var writePos = 0
    private var count = 0

    fun sampleCount(): Int = count

    fun clear() {
        writePos = 0
        count = 0
    }

    fun appendPcm16Le(pcm16Le: ByteArray, length: Int = pcm16Le.size) {
        val sampleCount = length.coerceIn(0, pcm16Le.size) / 2
        if (sampleCount <= 0) return

        val sb = ByteBuffer.wrap(pcm16Le, 0, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val cap = ring.size
        // If one chunk exceeds capacity, only its trailing slice can remain in the ring.
        val startIdx = (sampleCount - cap).coerceAtLeast(0)
        for (i in startIdx until sampleCount) {
            ring[writePos] = sb.get(i) / 32768.0f
            writePos = (writePos + 1) % cap
            if (count < cap) count++
        }
    }

    fun drainAndClear(): FloatArray {
        val n = count
        if (n <= 0) return FloatArray(0)
        val out = FloatArray(n)
        val cap = ring.size
        val start = (writePos - n + cap) % cap
        val firstPart = (cap - start).coerceAtMost(n)
        System.arraycopy(ring, start, out, 0, firstPart)
        if (firstPart < n) {
            System.arraycopy(ring, 0, out, firstPart, n - firstPart)
        }
        clear()
        return out
    }

    companion object {
        const val MAX_UTT_SAMPLES = AudioConfig.SAMPLE_RATE_HZ * 30
    }
}

/**
 * Sherpa-ONNX offline Whisper int8 adapter (16 kHz mono) with SHA-256 verification.
 * Buffers utterance frames during VAD speech and decodes at utterance end via [finalizeUtterance].
 */
class SherpaWhisperSttEngine(
    private val numThreads: Int = 2,
    private val language: String = "",
    private val expectedManifest: Map<String, String> = SttModelManifests.JARVIS_WHISPER_TINY_INT8
) : StreamingSttEngine {

    override val name: String = "jarvis-whisper-tiny-int8(t=$numThreads,lang=${language.ifBlank { "auto" }})"

    private val buffer = PcmUtteranceBuffer()
    private var recognizer: OfflineRecognizer? = null

    override fun init(modelDir: File) {
        release()
        val verification = ModelIntegrityVerifier.verify(modelDir, expectedManifest)
        require(verification.ok) {
            "Sherpa Whisper model integrity verification failed: ${verification.failureReason}"
        }
        val whisperConfig = OfflineWhisperModelConfig().apply {
            encoder = File(modelDir, "jarvis-whisper-tiny-encoder.int8.onnx").absolutePath
            decoder = File(modelDir, "jarvis-whisper-tiny-decoder.int8.onnx").absolutePath
            language = this@SherpaWhisperSttEngine.language
            task = "transcribe"
            tailPaddings = 800
        }
        val modelConfig = OfflineModelConfig().apply {
            whisper = whisperConfig
            tokens = File(modelDir, "jarvis-whisper-tiny-tokens.txt").absolutePath
            this.numThreads = this@SherpaWhisperSttEngine.numThreads
        }
        val featConfig = FeatureConfig().apply {
            sampleRate = AudioConfig.SAMPLE_RATE_HZ
            featureDim = 80
        }
        val config = OfflineRecognizerConfig().apply {
            this.featConfig = featConfig
            this.modelConfig = modelConfig
            decodingMethod = "greedy_search"
        }
        recognizer = OfflineRecognizer(assetManager = null, config = config)
        buffer.clear()
    }

    override fun resetStream() {
        buffer.clear()
    }

    override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): SttUpdate? {
        if (recognizer == null) return null
        buffer.appendPcm16Le(pcm16Le, length)
        return null
    }

    override fun finalizeUtterance(): String {
        val rec = recognizer ?: return ""
        val samples = buffer.drainAndClear()
        if (samples.size < MIN_DECODE_SAMPLES) return ""

        val stream = rec.createStream()
        return try {
            stream.acceptWaveform(samples, AudioConfig.SAMPLE_RATE_HZ)
            rec.decode(stream)
            rec.getResult(stream).text.trim()
        } finally {
            try {
                stream.release()
            } catch (_: Exception) {
            }
        }
    }

    override fun release() {
        buffer.clear()
        try {
            recognizer?.release()
        } catch (_: Exception) {
        }
        recognizer = null
    }

    companion object {
        private const val MIN_DECODE_SAMPLES = 1_600 // 100 ms minimum audio to run Whisper encoder
    }
}
