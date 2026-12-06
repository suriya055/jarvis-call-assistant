package com.surya.jarvis.offline

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.surya.jarvis.audio.AudioConfig
import com.surya.jarvis.security.ModelIntegrityVerifier
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Sherpa-ONNX streaming Zipformer int8 adapter (16 kHz mono) with SHA-256 verification.
 */
class SherpaOnnxSttEngine(
    private val numThreads: Int = 2,
    private val expectedManifest: Map<String, String> = SttModelManifests.SHERPA_ZIPFORMER_EN_20M_INT8
) : StreamingSttEngine {

    override val name: String = "sherpa-zipformer-en-20m-int8(t=$numThreads)"

    private var recognizer: OnlineRecognizer? = null
    private var stream: OnlineStream? = null
    private var lastText: String = ""

    override fun init(modelDir: File) {
        release()
        val verification = ModelIntegrityVerifier.verify(modelDir, expectedManifest)
        require(verification.ok) {
            "Sherpa model integrity verification failed: ${verification.failureReason}"
        }
        val transducer = OnlineTransducerModelConfig().apply {
            encoder = File(modelDir, "encoder-epoch-99-avg-1.int8.onnx").absolutePath
            decoder = File(modelDir, "decoder-epoch-99-avg-1.int8.onnx").absolutePath
            joiner = File(modelDir, "joiner-epoch-99-avg-1.int8.onnx").absolutePath
        }
        val modelConfig = OnlineModelConfig().apply {
            this.transducer = transducer
            tokens = File(modelDir, "tokens.txt").absolutePath
            this.numThreads = this@SherpaOnnxSttEngine.numThreads
            modelType = "zipformer"
        }
        val featConfig = FeatureConfig().apply {
            sampleRate = AudioConfig.SAMPLE_RATE_HZ
            featureDim = 80
        }
        val config = OnlineRecognizerConfig().apply {
            this.featConfig = featConfig
            this.modelConfig = modelConfig
            decodingMethod = "greedy_search"
            enableEndpoint = false
        }
        val rec = OnlineRecognizer(assetManager = null, config = config)
        recognizer = rec
        stream = newPreparedStream(rec)
        lastText = ""
    }

    override fun resetStream() {
        val rec = recognizer ?: return
        try {
            stream?.release()
        } catch (_: Exception) {
        }
        stream = newPreparedStream(rec)
        lastText = ""
    }

    private fun newPreparedStream(rec: OnlineRecognizer): OnlineStream {
        val s = rec.createStream()
        // Zipformer initial CNN/subsampling benefits from brief leading zero context when clips start at t=0.
        s.acceptWaveform(FloatArray(LEADING_PAD_SAMPLES), AudioConfig.SAMPLE_RATE_HZ)
        return s
    }

    override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): SttUpdate? {
        val rec = recognizer ?: return null
        val s = stream ?: return null
        val sampleCount = length.coerceIn(0, pcm16Le.size) / 2
        if (sampleCount <= 0) return null

        val floats = FloatArray(sampleCount)
        val sb = ByteBuffer.wrap(pcm16Le, 0, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        for (i in 0 until sampleCount) {
            floats[i] = sb.get(i) / 32768.0f
        }
        s.acceptWaveform(floats, AudioConfig.SAMPLE_RATE_HZ)
        while (rec.isReady(s)) {
            rec.decode(s)
        }
        val text = rec.getResult(s).text.trim()
        return if (text.isNotEmpty() && text != lastText) {
            lastText = text
            SttUpdate(text, isEndpoint = false)
        } else {
            null
        }
    }

    override fun finalizeUtterance(): String {
        val rec = recognizer ?: return ""
        val s = stream ?: return ""
        s.acceptWaveform(FloatArray(TRAILING_PAD_SAMPLES), AudioConfig.SAMPLE_RATE_HZ)
        s.inputFinished()
        while (rec.isReady(s)) {
            rec.decode(s)
        }
        val text = rec.getResult(s).text.trim()
        lastText = ""
        return text
    }

    override fun release() {
        try {
            stream?.release()
        } catch (_: Exception) {
        }
        try {
            recognizer?.release()
        } catch (_: Exception) {
        }
        stream = null
        recognizer = null
        lastText = ""
    }

    companion object {
        private const val LEADING_PAD_SAMPLES = 9_600 // 600 ms at 16 kHz for Zipformer left-context frames
        private const val TRAILING_PAD_SAMPLES = 9_600 // 600 ms at 16 kHz to flush right-context frames
    }
}
