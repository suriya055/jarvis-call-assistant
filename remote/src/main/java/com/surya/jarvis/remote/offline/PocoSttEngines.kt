package com.surya.jarvis.remote.offline

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.surya.jarvis.shared.protocol.ProtocolConstants
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class PocoSttUpdate(
    val text: String,
    val isEndpoint: Boolean
)

interface PocoStreamingSttEngine {
    val name: String
    fun init(modelDir: File)
    fun resetStream()
    fun acceptPcm16k(pcm16Le: ByteArray, length: Int = pcm16Le.size): PocoSttUpdate?
    fun decodeCompleteUtterance(pcm16Le: ByteArray): String {
        resetStream()
        acceptPcm16k(pcm16Le, pcm16Le.size)
        return finalizeUtterance()
    }
    fun finalizeUtterance(): String
    fun release()
}

class PocoPcmUtteranceBuffer(
    private val maxSamples: Int = MAX_UTT_SAMPLES
) {
    private val ring = FloatArray(maxSamples.coerceAtLeast(1))
    private var writePos = 0
    private var count = 0

    fun clear() {
        writePos = 0
        count = 0
    }

    fun appendPcm16Le(pcm16Le: ByteArray, length: Int = pcm16Le.size) {
        val sampleCount = length.coerceIn(0, pcm16Le.size) / 2
        if (sampleCount <= 0) return

        val sb = ByteBuffer.wrap(pcm16Le, 0, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val cap = ring.size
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
        const val MAX_UTT_SAMPLES = ProtocolConstants.SAMPLE_RATE_HZ * 30
    }
}

class PocoWhisperSttEngine(
    private val numThreads: Int = 2,
    private val language: String = "",
    private val modelPrefix: String = "jarvis-whisper-tiny-",
    private val expectedManifest: Map<String, String> = PocoSttModelManifests.JARVIS_WHISPER_TINY_INT8
) : PocoStreamingSttEngine {

    override val name: String = "${modelPrefix}int8(t=$numThreads,lang=${language.ifBlank { "auto" }})"

    private val buffer = PocoPcmUtteranceBuffer()
    private var recognizer: OfflineRecognizer? = null

    override fun init(modelDir: File) {
        release()
        val verification = PocoModelIntegrityVerifier.verify(modelDir, expectedManifest)
        require(verification.ok) {
            "Sherpa Whisper model integrity verification failed: ${verification.failureReason}"
        }
        val whisperConfig = OfflineWhisperModelConfig().apply {
            encoder = File(modelDir, "${modelPrefix}encoder.int8.onnx").absolutePath
            decoder = File(modelDir, "${modelPrefix}decoder.int8.onnx").absolutePath
            language = this@PocoWhisperSttEngine.language
            task = "transcribe"
            tailPaddings = 800
        }
        val modelConfig = OfflineModelConfig().apply {
            whisper = whisperConfig
            tokens = File(modelDir, "${modelPrefix}tokens.txt").absolutePath
            this.numThreads = this@PocoWhisperSttEngine.numThreads
        }
        val featConfig = FeatureConfig().apply {
            sampleRate = ProtocolConstants.SAMPLE_RATE_HZ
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

    override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): PocoSttUpdate? {
        if (recognizer == null) return null
        buffer.appendPcm16Le(pcm16Le, length)
        return null
    }

    override fun finalizeUtterance(): String {
        val rec = recognizer ?: return ""
        val rawSamples = buffer.drainAndClear()
        if (rawSamples.size < MIN_DECODE_SAMPLES) return ""
        val samples = applyPreEmphasisAndNormalize(rawSamples)
        val stream = rec.createStream()
        return try {
            stream.acceptWaveform(samples, ProtocolConstants.SAMPLE_RATE_HZ)
            rec.decode(stream)
            rec.getResult(stream).text.trim()
        } finally {
            runCatching { stream.release() }
        }
    }

    override fun release() {
        buffer.clear()
        runCatching { recognizer?.release() }
        recognizer = null
    }

    companion object {
        private const val MIN_DECODE_SAMPLES = 1_600
        private const val PRE_EMPHASIS_COEFF = 0.90f
        private const val TARGET_PEAK_MINUS_3_DBFS = 0.70710678f

        /**
         * Speech-band conditioning for narrowband cellular VOICE_DOWNLINK capture:
         * 1) 4th-order Butterworth HPF @ 300 Hz (cuts sub-300 Hz boom/rumble)
         * 2) 4th-order Butterworth LPF @ 3200 Hz (cuts >3.3 kHz GSM aliasing)
         * 3) 2nd-order Notch @ 3628 Hz (Q=6.0, suppresses cellular 3628 Hz tone spike)
         * 4) Peaking EQ +10.5 dB @ 1550 Hz (Q=0.75, lifts 800-2800 Hz consonant formants)
         * 5) Peak normalization to -3 dBFS (0.7071)
         */
        fun applyBandpassAndFormantEq(
            samples: FloatArray,
            sampleRateHz: Int = ProtocolConstants.SAMPLE_RATE_HZ,
            targetPeak: Float = TARGET_PEAK_MINUS_3_DBFS
        ): FloatArray {
            if (samples.isEmpty()) return samples
            val work = samples.copyOf()
            val fs = sampleRateHz.toDouble()
            applyBiquadInPlace(work, hpfBiquad(fs, 300.0, 0.70710678))
            applyBiquadInPlace(work, hpfBiquad(fs, 300.0, 0.70710678))
            applyBiquadInPlace(work, lpfBiquad(fs, 3200.0, 0.70710678))
            applyBiquadInPlace(work, lpfBiquad(fs, 3200.0, 0.70710678))
            applyBiquadInPlace(work, notchBiquad(fs, 3628.0, 6.0))
            applyBiquadInPlace(work, peakingBiquad(fs, 1550.0, 10.5, 0.75))

            var peak = 0.0f
            for (v in work) {
                val a = kotlin.math.abs(v)
                if (a > peak) peak = a
            }
            if (peak > 1e-6f) {
                val scale = targetPeak / peak
                for (i in work.indices) {
                    work[i] = (work[i] * scale).coerceIn(-1.0f, 1.0f)
                }
            }
            return work
        }

        fun applyPreEmphasisAndNormalize(
            samples: FloatArray,
            @Suppress("UNUSED_PARAMETER") coeff: Float = PRE_EMPHASIS_COEFF,
            targetPeak: Float = TARGET_PEAK_MINUS_3_DBFS
        ): FloatArray = applyBandpassAndFormantEq(samples, targetPeak = targetPeak)

        private data class Biquad(
            val b0: Double,
            val b1: Double,
            val b2: Double,
            val a1: Double,
            val a2: Double
        )

        private fun hpfBiquad(fs: Double, f0: Double, q: Double): Biquad {
            val w0 = 2.0 * Math.PI * f0 / fs
            val alpha = kotlin.math.sin(w0) / (2.0 * q)
            val cosw = kotlin.math.cos(w0)
            val a0 = 1.0 + alpha
            return Biquad(
                b0 = ((1.0 + cosw) * 0.5) / a0,
                b1 = -(1.0 + cosw) / a0,
                b2 = ((1.0 + cosw) * 0.5) / a0,
                a1 = (-2.0 * cosw) / a0,
                a2 = (1.0 - alpha) / a0
            )
        }

        private fun lpfBiquad(fs: Double, f0: Double, q: Double): Biquad {
            val w0 = 2.0 * Math.PI * f0 / fs
            val alpha = kotlin.math.sin(w0) / (2.0 * q)
            val cosw = kotlin.math.cos(w0)
            val a0 = 1.0 + alpha
            return Biquad(
                b0 = ((1.0 - cosw) * 0.5) / a0,
                b1 = (1.0 - cosw) / a0,
                b2 = ((1.0 - cosw) * 0.5) / a0,
                a1 = (-2.0 * cosw) / a0,
                a2 = (1.0 - alpha) / a0
            )
        }

        private fun notchBiquad(fs: Double, f0: Double, q: Double): Biquad {
            val w0 = 2.0 * Math.PI * f0 / fs
            val alpha = kotlin.math.sin(w0) / (2.0 * q)
            val cosw = kotlin.math.cos(w0)
            val a0 = 1.0 + alpha
            return Biquad(
                b0 = 1.0 / a0,
                b1 = (-2.0 * cosw) / a0,
                b2 = 1.0 / a0,
                a1 = (-2.0 * cosw) / a0,
                a2 = (1.0 - alpha) / a0
            )
        }

        private fun peakingBiquad(fs: Double, f0: Double, dbGain: Double, q: Double): Biquad {
            val amp = Math.pow(10.0, dbGain / 40.0)
            val w0 = 2.0 * Math.PI * f0 / fs
            val alpha = kotlin.math.sin(w0) / (2.0 * q)
            val cosw = kotlin.math.cos(w0)
            val a0 = 1.0 + alpha / amp
            return Biquad(
                b0 = (1.0 + alpha * amp) / a0,
                b1 = (-2.0 * cosw) / a0,
                b2 = (1.0 - alpha * amp) / a0,
                a1 = (-2.0 * cosw) / a0,
                a2 = (1.0 - alpha / amp) / a0
            )
        }

        private fun applyBiquadInPlace(samples: FloatArray, c: Biquad) {
            var x1 = 0.0
            var x2 = 0.0
            var y1 = 0.0
            var y2 = 0.0
            for (i in samples.indices) {
                val x0 = samples[i].toDouble()
                val y0 = c.b0 * x0 + c.b1 * x1 + c.b2 * x2 - c.a1 * y1 - c.a2 * y2
                x2 = x1
                x1 = x0
                y2 = y1
                y1 = y0
                samples[i] = y0.toFloat()
            }
        }
    }
}

class PocoZipformerSttEngine(
    private val numThreads: Int = 2,
    private val expectedManifest: Map<String, String> = PocoSttModelManifests.SHERPA_ZIPFORMER_EN_20M_INT8
) : PocoStreamingSttEngine {

    override val name: String = "sherpa-zipformer-en-20m-int8(t=$numThreads)"

    private var recognizer: OnlineRecognizer? = null
    private var stream: OnlineStream? = null
    private var lastText: String = ""

    override fun init(modelDir: File) {
        release()
        val verification = PocoModelIntegrityVerifier.verify(modelDir, expectedManifest)
        require(verification.ok) {
            "Sherpa Zipformer model integrity verification failed: ${verification.failureReason}"
        }
        val transducer = OnlineTransducerModelConfig().apply {
            encoder = File(modelDir, "encoder-epoch-99-avg-1.int8.onnx").absolutePath
            decoder = File(modelDir, "decoder-epoch-99-avg-1.int8.onnx").absolutePath
            joiner = File(modelDir, "joiner-epoch-99-avg-1.int8.onnx").absolutePath
        }
        val modelConfig = OnlineModelConfig().apply {
            this.transducer = transducer
            tokens = File(modelDir, "tokens.txt").absolutePath
            this.numThreads = this@PocoZipformerSttEngine.numThreads
            modelType = "zipformer"
        }
        val featConfig = FeatureConfig().apply {
            sampleRate = ProtocolConstants.SAMPLE_RATE_HZ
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
        runCatching { stream?.release() }
        stream = newPreparedStream(rec)
        lastText = ""
    }

    private fun newPreparedStream(rec: OnlineRecognizer): OnlineStream {
        val s = rec.createStream()
        s.acceptWaveform(FloatArray(LEADING_PAD_SAMPLES), ProtocolConstants.SAMPLE_RATE_HZ)
        return s
    }

    override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): PocoSttUpdate? {
        val rec = recognizer ?: return null
        val s = stream ?: return null
        val sampleCount = length.coerceIn(0, pcm16Le.size) / 2
        if (sampleCount <= 0) return null

        val floats = FloatArray(sampleCount)
        val sb = ByteBuffer.wrap(pcm16Le, 0, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        for (i in 0 until sampleCount) {
            floats[i] = sb.get(i) / 32768.0f
        }
        s.acceptWaveform(floats, ProtocolConstants.SAMPLE_RATE_HZ)
        while (rec.isReady(s)) {
            rec.decode(s)
        }
        val text = rec.getResult(s).text.trim()
        return if (text.isNotEmpty() && text != lastText) {
            lastText = text
            PocoSttUpdate(text, isEndpoint = false)
        } else {
            null
        }
    }

    override fun finalizeUtterance(): String {
        val rec = recognizer ?: return ""
        val s = stream ?: return ""
        s.acceptWaveform(FloatArray(TRAILING_PAD_SAMPLES), ProtocolConstants.SAMPLE_RATE_HZ)
        s.inputFinished()
        while (rec.isReady(s)) {
            rec.decode(s)
        }
        val text = rec.getResult(s).text.trim()
        lastText = ""
        return text
    }

    override fun release() {
        runCatching { stream?.release() }
        runCatching { recognizer?.release() }
        stream = null
        recognizer = null
        lastText = ""
    }

    companion object {
        private const val LEADING_PAD_SAMPLES = 9_600
        private const val TRAILING_PAD_SAMPLES = 9_600
    }
}

object PocoOfflineAsrNormalizer {
    private val replacements: List<Pair<Regex, String>> = listOf(
        Regex("""\bo[\s.\-]+t[\s.\-]+[pb]\b""", RegexOption.IGNORE_CASE) to "otp",
        Regex("""\b(?:oh?\s+t(?:ea|ee)\s+p(?:ea|ee)|o\s+tea\s+p|o\s+tippy|auto\s+p|all\s+t\s+p)\b""", RegexOption.IGNORE_CASE) to "otp",
        Regex("""\bu[\s.\-]+p[\s.\-]+i\b""", RegexOption.IGNORE_CASE) to "upi",
        Regex("""\bk[\s.\-]+y[\s.\-]+[cs]\b""", RegexOption.IGNORE_CASE) to "kyc",
        Regex("""\bc[\s.\-]+v[\s.\-]+[vb]\b""", RegexOption.IGNORE_CASE) to "cvv",
        Regex("""\bp[\s.\-]+i[\s.\-]+n\b""", RegexOption.IGNORE_CASE) to "pin",
        Regex("""\bany\s+(?:desk|disk)\b""", RegexOption.IGNORE_CASE) to "anydesk",
        Regex("""\bteam\s+(?:viewer|weaver|fever)\b""", RegexOption.IGNORE_CASE) to "teamviewer",
        Regex("""\b(?:adhaar|aadhar|adhar)\b""", RegexOption.IGNORE_CASE) to "aadhaar",
        Regex("""\b(?:swigy|swiggi|swigi)\b""", RegexOption.IGNORE_CASE) to "swiggy",
        Regex("""\b(?:zomatto|somato)\b""", RegexOption.IGNORE_CASE) to "zomato",
        Regex("""\b(?:blue\s+dart|bluedart)\b""", RegexOption.IGNORE_CASE) to "bluedart",
        Regex("""\b(?:flip\s+kart|flipcard)\b""", RegexOption.IGNORE_CASE) to "flipkart"
    )

    private val bracketNoisePattern = Regex("""\[[^\]]*]|\([^)]*\)|\*[^*]*\*""")
    private val nonSpeechHallucinations = setOf(
        "you", "thank you for watching", "thanks for watching",
        "thank you", "subtitles by", "amara org"
    )

    fun normalize(rawTranscript: String): String {
        var text = bracketNoisePattern.replace(rawTranscript, " ").trim()
        if (text.isEmpty()) return ""
        for ((pattern, replacement) in replacements) {
            text = pattern.replace(text, replacement)
        }
        val cleaned = text.replace(Regex("""\s+"""), " ").trim()
        val alphaNumOnly = cleaned.lowercase().replace(Regex("""[^\p{L}\p{Nd}\s]+"""), " ").replace(Regex("""\s+"""), " ").trim()
        if (alphaNumOnly.length <= 1 || alphaNumOnly in nonSpeechHallucinations) {
            return ""
        }
        return cleaned
    }
}

/**
 * Process-scoped warm STT recognizer cache owned by [com.surya.jarvis.remote.server.BrainServerService]
 * so incoming calls reuse an already-loaded Sherpa-ONNX Whisper-Small / Zipformer instance in <20 ms
 * instead of cold-loading 5.9 s per call.
 */
class PocoWarmSttPool(
    private val rawEngineFactory: (PocoOfflineModelAvailability.EngineKind?, Int, String) -> PocoStreamingSttEngine = { kind, threads, lang ->
        PocoOfflineModelAvailability.createSttEngine(kind = kind, numThreads = threads, language = lang)
    }
) {
    private data class CacheKey(
        val modelDirPath: String,
        val kind: PocoOfflineModelAvailability.EngineKind?,
        val language: String
    )

    private val lock = Any()
    private var cachedKey: CacheKey? = null
    private var cachedEngine: PocoStreamingSttEngine? = null

    fun acquireOrCreate(
        modelDir: File,
        kind: PocoOfflineModelAvailability.EngineKind?,
        language: String,
        numThreads: Int = PocoOfflineModelAvailability.DEFAULT_STT_THREADS
    ): PocoStreamingSttEngine {
        val key = CacheKey(modelDir.absolutePath, kind, language)
        synchronized(lock) {
            val existing = cachedEngine
            if (existing != null && cachedKey == key) {
                existing.resetStream()
                return PooledSttHandle(existing, initialized = true)
            }
            runCatching { existing?.release() }
            cachedEngine = null
            cachedKey = null

            val created = rawEngineFactory(kind, numThreads, language)
            created.init(modelDir)
            cachedKey = key
            cachedEngine = created
            return PooledSttHandle(created, initialized = true)
        }
    }

    fun warmUp(
        modelDir: File,
        kind: PocoOfflineModelAvailability.EngineKind?,
        language: String,
        numThreads: Int = PocoOfflineModelAvailability.DEFAULT_STT_THREADS
    ): PocoStreamingSttEngine = acquireOrCreate(modelDir, kind, language, numThreads)

    fun releaseAll() {
        synchronized(lock) {
            runCatching { cachedEngine?.release() }
            cachedEngine = null
            cachedKey = null
        }
    }

    fun isWarm(): Boolean = synchronized(lock) { cachedEngine != null }

    private class PooledSttHandle(
        private val delegate: PocoStreamingSttEngine,
        private val initialized: Boolean
    ) : PocoStreamingSttEngine {
        override val name: String get() = delegate.name
        override fun init(modelDir: File) {
            if (initialized) {
                delegate.resetStream()
            } else {
                delegate.init(modelDir)
            }
        }
        override fun resetStream() = delegate.resetStream()
        override fun acceptPcm16k(pcm16Le: ByteArray, length: Int) = delegate.acceptPcm16k(pcm16Le, length)
        override fun decodeCompleteUtterance(pcm16Le: ByteArray): String = delegate.decodeCompleteUtterance(pcm16Le)
        override fun finalizeUtterance(): String = delegate.finalizeUtterance()
        override fun release() {
            // Owned by PocoWarmSttPool — keep recognizer warm across calls
            delegate.resetStream()
        }
    }
}
