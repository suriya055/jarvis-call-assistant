package com.surya.jarvis.remote.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.surya.jarvis.remote.offline.PocoReplyLanguagePolicy
import com.surya.jarvis.remote.offline.PocoTtsModelAvailability
import com.surya.jarvis.shared.model.CallCategory
import com.surya.jarvis.shared.model.SpeechLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Synthesizes verbatim speech on POCO M8 5G into 16 kHz mono PCM16 LE:
 * - Tier 1 (0 ms): Composable [CharonSentenceBank] (`tts_models/charon_bank/`) concatenating 1+ pre-rendered Charon WAVs.
 * - Tier 2 (< 0.5 s): Warm Sherpa-ONNX Piper VITS (`vits-piper-en_US-ryan-medium`) for custom typed/dynamic English text.
 * - Tier 3 (fallback): Verified offline Android male TTS (`ta-in-x-tad-local` / `en-gb-x-rjs-local`).
 */
class PocoTtsSynthesizer(
    private val context: Context,
    private val piperStatusProvider: () -> PocoTtsModelAvailability.Status = {
        PocoTtsModelAvailability.check(context)
    },
    private val piperBackendFactory: () -> PiperTtsBackend = { SherpaPiperTtsBackend() },
    val charonBank: CharonSentenceBank = CharonSentenceBank(context)
) {

    data class GeneratedPiperPcm(
        val samples: FloatArray,
        val sampleRateHz: Int
    )

    interface PiperTtsBackend {
        fun open(status: PocoTtsModelAvailability.Status, numThreads: Int)
        fun generate(text: String, sid: Int, speed: Float): GeneratedPiperPcm?
        fun close()
    }

    class SherpaPiperTtsBackend : PiperTtsBackend {
        @Volatile
        private var tts: OfflineTts? = null

        override fun open(status: PocoTtsModelAvailability.Status, numThreads: Int) {
            close()
            val modelFile = status.modelFile ?: error("Missing Piper ONNX model file")
            val tokensFile = status.tokensFile ?: error("Missing Piper tokens.txt")
            val dataDir = status.dataDir ?: error("Missing Piper espeak-ng-data")
            val vitsCfg = OfflineTtsVitsModelConfig().apply {
                model = modelFile.absolutePath
                lexicon = status.lexiconPath
                tokens = tokensFile.absolutePath
                this.dataDir = dataDir.absolutePath
                dictDir = ""
                noiseScale = 0.667f
                noiseScaleW = 0.8f
                lengthScale = 1.0f
            }
            val modelCfg = OfflineTtsModelConfig().apply {
                vits = vitsCfg
                this.numThreads = numThreads
                debug = false
                provider = "cpu"
            }
            val config = OfflineTtsConfig().apply {
                model = modelCfg
                maxNumSentences = 1
                silenceScale = 0.2f
            }
            tts = OfflineTts(assetManager = null, config = config)
        }

        override fun generate(text: String, sid: Int, speed: Float): GeneratedPiperPcm? {
            val engine = tts ?: return null
            val audio = engine.generate(text = text, sid = sid, speed = speed)
            val samples = audio.samples
            if (samples.isEmpty()) return null
            return GeneratedPiperPcm(samples = samples, sampleRateHz = audio.sampleRate)
        }

        override fun close() {
            val cur = tts
            tts = null
            runCatching { cur?.release() }
        }
    }

    data class VoiceCandidate(
        val name: String,
        val language: String,
        val isNetworkRequired: Boolean,
        val features: Set<String> = emptySet()
    )

    data class VoiceTuningConfig(
        val preferredEnglishVoiceId: String = "",
        val preferredTamilVoiceId: String = "",
        val speechRate: Float = DEFAULT_SPEECH_RATE,
        val pitch: Float = DEFAULT_PITCH,
        val outputGain: Float = DEFAULT_OUTPUT_GAIN
    )

    private val appContext = context.applicationContext
    private val synthMutex = Mutex()
    private val pending = ConcurrentHashMap<String, CompletableResult>()

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var initialized = false
    private val initLatch = CountDownLatch(1)

    @Volatile
    private var tuningConfig = VoiceTuningConfig()

    private class CompletableResult {
        val latch = CountDownLatch(1)
        @Volatile var ok = false
    }

    private val piperLock = Any()
    @Volatile
    private var piperBackend: PiperTtsBackend? = null
    @Volatile
    private var piperStatus: PocoTtsModelAvailability.Status? = null
    @Volatile
    private var piperLoadedModelPath: String? = null

    @Volatile
    private var lastSelectedVoiceName: String = ""

    fun updateTuning(config: VoiceTuningConfig) {
        val sanitized = VoiceTuningConfig(
            preferredEnglishVoiceId = config.preferredEnglishVoiceId.trim()
                .takeUnless { isExcludedFemaleVoice(it) }.orEmpty(),
            preferredTamilVoiceId = config.preferredTamilVoiceId.trim()
                .takeUnless { isExcludedFemaleVoice(it) }.orEmpty(),
            speechRate = clampSpeechRate(config.speechRate),
            pitch = clampPitch(config.pitch),
            outputGain = clampOutputGain(config.outputGain)
        )
        tuningConfig = sanitized
        val engine = tts
        if (initialized && engine != null) {
            lastSelectedVoiceName = ""
            engine.setSpeechRate(sanitized.speechRate)
            engine.setPitch(sanitized.pitch)
        }
    }

    fun isPiperReady(): Boolean = ensurePiperLoaded() != null

    fun piperStatusSummary(): String {
        val st = piperStatus ?: piperStatusProvider()
        return st.detail
    }

    private fun shouldUsePiperForEnglish(): Boolean {
        val pref = tuningConfig.preferredEnglishVoiceId
        return pref.isBlank() || pref.equals(PIPER_RYAN_ID, ignoreCase = true)
    }

    private fun ensurePiperLoaded(): Pair<PiperTtsBackend, PocoTtsModelAvailability.Status>? {
        val st = piperStatusProvider()
        piperStatus = st
        val modelFile = st.modelFile
        if (!st.ready || modelFile == null) {
            unloadPiper()
            return null
        }
        synchronized(piperLock) {
            val existing = piperBackend
            if (existing != null && piperLoadedModelPath == modelFile.absolutePath) {
                return existing to st
            }
            runCatching { existing?.close() }
            piperBackend = null
            piperLoadedModelPath = null
            return try {
                val t0 = System.currentTimeMillis()
                val backend = piperBackendFactory()
                backend.open(st, PIPER_TTS_THREADS)
                piperBackend = backend
                piperLoadedModelPath = modelFile.absolutePath
                runCatching {
                    Log.i(
                        TAG,
                        "[PIPER_WARM] Loaded ${st.modelName} in ${System.currentTimeMillis() - t0}ms"
                    )
                }
                backend to st
            } catch (t: Throwable) {
                runCatching { Log.e(TAG, "[PIPER_ERR] Failed loading Piper OfflineTts: ${t.message}", t) }
                null
            }
        }
    }

    private fun unloadPiper() {
        synchronized(piperLock) {
            runCatching { piperBackend?.close() }
            piperBackend = null
            piperLoadedModelPath = null
        }
    }

    fun availableMaleVoices(language: SpeechLanguage): List<VoiceCandidate> {
        val isTa = PocoReplyLanguagePolicy.isTamilUnicodeMode(language)
        val out = mutableListOf<VoiceCandidate>()
        if (!isTa && piperStatusProvider().ready) {
            out += VoiceCandidate(
                name = PIPER_RYAN_ID,
                language = "en",
                isNetworkRequired = false,
                features = setOf("male", "neural", "piper")
            )
        }
        val eng = tts
        if (initialized && eng != null) {
            val raw = runCatching { eng.voices }.getOrNull().orEmpty().map { v ->
                VoiceCandidate(
                    name = v.name,
                    language = v.locale?.language.orEmpty(),
                    isNetworkRequired = v.isNetworkConnectionRequired,
                    features = v.features.orEmpty()
                )
            }
            val langCode = if (isTa) "ta" else "en"
            out += filterVerifiedMaleVoices(raw, langCode)
        }
        return out
    }

    fun warmUp() {
        Thread({ ensurePiperLoaded(); charonBank.status() }, "PocoTtsWarmUp").start()
        if (tts != null) return
        synchronized(this) {
            if (tts != null) return
            try {
                lateinit var engineRef: TextToSpeech
                engineRef = TextToSpeech(appContext) { status ->
                    initialized = (status == TextToSpeech.SUCCESS)
                    if (initialized) {
                        engineRef.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) = Unit
                            override fun onDone(utteranceId: String?) {
                                val res = utteranceId?.let { pending.remove(it) }
                                res?.ok = true
                                res?.latch?.countDown()
                            }

                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                val res = utteranceId?.let { pending.remove(it) }
                                res?.ok = false
                                res?.latch?.countDown()
                            }

                            override fun onError(utteranceId: String?, errorCode: Int) {
                                val res = utteranceId?.let { pending.remove(it) }
                                res?.ok = false
                                res?.latch?.countDown()
                            }
                        })
                        val allVoices = runCatching { engineRef.voices }.getOrNull().orEmpty()
                        val offlineVoices = allVoices.filter { !it.isNetworkConnectionRequired }
                        offlineVoices.sortedBy { it.name }.forEach { v ->
                            Log.i(
                                TAG,
                                "[TTS_VOICE] name=${v.name} locale=${v.locale} quality=${v.quality} latency=${v.latency} features=${v.features}"
                            )
                        }
                        val chosen = configureMaleVoice(engineRef, Locale("en", "IN"))
                        Log.i(
                            TAG,
                            "POCO TextToSpeech initialized=true offlineVoices=${offlineVoices.size} selectedMaleVoice=${chosen?.name ?: "default"} rate=$DEFAULT_SPEECH_RATE pitch=$DEFAULT_PITCH"
                        )
                    } else {
                        Log.i(TAG, "POCO TextToSpeech initialized=false status=$status")
                    }
                    initLatch.countDown()
                }
                tts = engineRef
            } catch (t: Throwable) {
                Log.e(TAG, "Failed creating POCO TextToSpeech", t)
                initLatch.countDown()
            }
        }
    }

    fun voiceSummary(language: SpeechLanguage = SpeechLanguage.AUTO): String {
        val snap = tuningConfig
        val isTa = PocoReplyLanguagePolicy.isTamilUnicodeMode(language)
        val bankStatus = charonBank.status()
        val piperSt = piperStatus ?: piperStatusProvider()
        if (bankStatus.ready && !isTa && piperSt.ready && shouldUsePiperForEnglish()) {
            return "Voice: Charon (${bankStatus.count} clips) + Piper Ryan (${"%.2f".format(snap.speechRate)}x, gain ${"%.2f".format(snap.outputGain)})"
        }
        if (bankStatus.ready && (isTa || shouldUsePiperForEnglish())) {
            return "Voice: Charon (${bankStatus.count} clips, 0ms) · gain ${"%.2f".format(snap.outputGain)}"
        }
        if (!isTa && shouldUsePiperForEnglish() && piperSt.ready) {
            return "Voice: Piper Ryan (${piperSt.modelName}, ${"%.2f".format(snap.speechRate)}x, gain ${"%.2f".format(snap.outputGain)})"
        }
        val current = lastSelectedVoiceName.ifBlank {
            val eng = tts
            if (initialized && eng != null) {
                val loc = if (isTa) Locale("ta", "IN") else Locale("en", "IN")
                selectBestMaleVoice(runCatching { eng.voices }.getOrNull(), loc, preferredVoiceIdFor(loc))?.name.orEmpty()
            } else {
                ""
            }
        }
        val tag = current.ifBlank { "pending TTS init" }
        return "Voice: $tag (${"%.2f".format(snap.speechRate)}x, pitch ${"%.2f".format(snap.pitch)}, gain ${"%.2f".format(snap.outputGain)})"
    }

    suspend fun synthesizeCharonIds(
        ids: List<String>,
        silenceGapMs: Int = CharonSentenceBank.DEFAULT_SILENCE_GAP_MS
    ): ByteArray? = synthMutex.withLock {
        withContext(Dispatchers.IO) {
            val t0 = System.currentTimeMillis()
            val chain = charonBank.synthesizeIds(ids, silenceGapMs) ?: return@withContext null
            val genMs = (System.currentTimeMillis() - t0).coerceAtLeast(0L)
            lastSelectedVoiceName = CHARON_VOICE_ID
            runCatching {
                Log.i(
                    TAG,
                    "[TTS_WAV] engine=CHARON_BANK ids=${chain.ids.joinToString("+")} wavMs=${chain.durationMs}ms " +
                        "-> pcm16kBytes=${chain.pcm16kLe.size} pcmMs=${chain.durationMs}ms synthMs=${genMs}ms"
                )
            }
            chain.pcm16kLe
        }
    }

    suspend fun playTestSample(text: String, language: SpeechLanguage): String = synthMutex.withLock {
        val bankSt = charonBank.status()
        if (bankSt.ready) {
            val preferredIds = if (PocoReplyLanguagePolicy.isTamilUnicodeMode(language)) {
                listOf("s01_intro_ta", "s02_who_why_ta")
            } else {
                listOf("s16_intro_en", "s17_who_why_en")
            }
            val t0 = System.currentTimeMillis()
            val chain = charonBank.synthesizeIds(preferredIds)
                ?: charonBank.matchAndSynthesize(text, language = language)
            if (chain != null) {
                val synthMs = (System.currentTimeMillis() - t0).coerceAtLeast(0L)
                lastSelectedVoiceName = CHARON_VOICE_ID
                runCatching {
                    Log.i(
                        TAG,
                        "[TTS_WAV_TEST] engine=CHARON_BANK ids=${chain.ids.joinToString("+")} reqLang=$language " +
                            "gain=${tuningConfig.outputGain} rateHz=16000Hz wavMs=${chain.durationMs}ms " +
                            "-> pcm16kBytes=${chain.pcm16kLe.size} pcmMs=${chain.durationMs}ms synthMs=${synthMs}ms"
                    )
                }
                return@withLock withContext(Dispatchers.IO) {
                    playPcm16kPreview(chain.pcm16kLe)
                    "Playing Charon bank (${chain.ids.joinToString("+")}) · ${synthMs}ms synth · ${chain.durationMs}ms"
                }
            }
        }

        val safeText = sanitizeTtsInput(text, language)
        if (safeText.isEmpty()) return@withLock "Empty sample text"
        return@withLock withContext(Dispatchers.IO) {
            val hasTamilScript = PocoReplyLanguagePolicy.containsTamilUnicode(safeText)
            if (!hasTamilScript && shouldUsePiperForEnglish()) {
                val piper = ensurePiperLoaded()
                if (piper != null) {
                    val res = synthesizeWithPiperLocked(piper.first, piper.second, safeText, language, isTest = true)
                    if (res != null && res.first.isNotEmpty()) {
                        playPcm16kPreview(res.first)
                        val ms = (res.first.size * 1000L) / 32_000L
                        return@withContext "Playing Piper Ryan (${piper.second.modelName}) · ${res.second}ms synth · ${ms}ms"
                    }
                }
            }

            warmUp()
            initLatch.await(4, TimeUnit.SECONDS)
            val engine = tts
            if (!initialized || engine == null) {
                return@withContext "POCO TTS not ready"
            }
            val desiredLocale = resolveDesiredLocale(engine, safeText, language)
            val chosen = configureMaleVoice(engine, desiredLocale)
                ?: return@withContext "No verified offline male TTS voice installed for $desiredLocale"
            val uttId = "poco_test_${UUID.randomUUID()}"
            val outFile = File(appContext.cacheDir, "$uttId.wav")
            val resultHolder = CompletableResult()
            pending[uttId] = resultHolder

            var wavSummary = ""
            try {
                // Also synthesize to file briefly so [TTS_WAV] confirms exact header & duration
                val rcFile = engine.synthesizeToFile(safeText, Bundle(), outFile, uttId)
                if (rcFile == TextToSpeech.SUCCESS) {
                    resultHolder.latch.await(8, TimeUnit.SECONDS)
                    if (resultHolder.ok && outFile.exists() && outFile.length() > 44L) {
                        val decoded = RemoteWavReader.decodeWavBytesDetailed(outFile.readBytes())
                        wavSummary = " · ${decoded.sampleRateHz}Hz -> ${decoded.pcmDurationMs}ms"
                        Log.i(
                            TAG,
                            "[TTS_WAV_TEST] voice=${chosen.name} rate=${tuningConfig.speechRate} pitch=${tuningConfig.pitch} gain=${tuningConfig.outputGain} " +
                                "format=${decoded.audioFormat} ch=${decoded.channels} rateHz=${decoded.sampleRateHz}Hz wavMs=${decoded.wavDurationMs}ms pcmMs=${decoded.pcmDurationMs}ms"
                        )
                    }
                }
                val speakId = "poco_speak_${UUID.randomUUID()}"
                engine.speak(safeText, TextToSpeech.QUEUE_FLUSH, Bundle(), speakId)
            } catch (t: Throwable) {
                Log.e(TAG, "Test voice error", t)
            } finally {
                pending.remove(uttId)
                runCatching { outFile.delete() }
            }
            "Playing male voice: ${chosen.name}$wavSummary"
        }
    }

    suspend fun synthesizePcm16k(
        text: String,
        language: SpeechLanguage,
        category: CallCategory? = null
    ): ByteArray? = synthMutex.withLock {
        val trimmedRaw = text.trim()
        if (trimmedRaw.isEmpty()) return@withLock null
        return@withLock withContext(Dispatchers.IO) {
            // Tier 1 (0 ms): Explicit ID chain or pre-rendered Charon bank sentence match
            val tBank0 = System.currentTimeMillis()
            val directChain = charonBank.matchAndSynthesize(trimmedRaw, category = category, language = language)
            if (directChain != null) {
                val bankMs = (System.currentTimeMillis() - tBank0).coerceAtLeast(0L)
                lastSelectedVoiceName = CHARON_VOICE_ID
                runCatching {
                    Log.i(
                        TAG,
                        "[TTS_WAV] engine=CHARON_BANK ids=${directChain.ids.joinToString("+")} chars=${trimmedRaw.length} " +
                            "reqLang=$language gain=${tuningConfig.outputGain} rateHz=16000Hz wavMs=${directChain.durationMs}ms " +
                            "-> pcm16kBytes=${directChain.pcm16kLe.size} pcmMs=${directChain.durationMs}ms synthMs=${bankMs}ms"
                    )
                }
                return@withContext directChain.pcm16kLe
            }

            val safeText = sanitizeTtsInput(trimmedRaw, language)
            if (safeText.isEmpty()) return@withContext null

            if (safeText != trimmedRaw) {
                val tSan0 = System.currentTimeMillis()
                val sanitizedChain = charonBank.matchAndSynthesize(safeText, category = category, language = language)
                if (sanitizedChain != null) {
                    val bankMs = (System.currentTimeMillis() - tSan0).coerceAtLeast(0L)
                    lastSelectedVoiceName = CHARON_VOICE_ID
                    runCatching {
                        Log.i(
                            TAG,
                            "[TTS_WAV] engine=CHARON_BANK ids=${sanitizedChain.ids.joinToString("+")} chars=${safeText.length} " +
                                "reqLang=$language gain=${tuningConfig.outputGain} rateHz=16000Hz wavMs=${sanitizedChain.durationMs}ms " +
                                "-> pcm16kBytes=${sanitizedChain.pcm16kLe.size} pcmMs=${sanitizedChain.durationMs}ms synthMs=${bankMs}ms"
                        )
                    }
                    return@withContext sanitizedChain.pcm16kLe
                }
            }

            // Tier 2 (< 0.5 s): Fast Sherpa-ONNX Piper VITS for custom English Say / unbanked text
            val hasTamilScript = PocoReplyLanguagePolicy.containsTamilUnicode(safeText)
            if (!hasTamilScript && shouldUsePiperForEnglish()) {
                val piper = ensurePiperLoaded()
                if (piper != null) {
                    val piperRes = synthesizeWithPiperLocked(piper.first, piper.second, safeText, language, isTest = false)
                    if (piperRes != null && piperRes.first.isNotEmpty()) {
                        return@withContext piperRes.first
                    }
                }
            }

            warmUp()
            initLatch.await(4, TimeUnit.SECONDS)
            val engine = tts
            if (!initialized || engine == null) {
                Log.w(TAG, "TextToSpeech not ready for Say synthesis")
                return@withContext null
            }

            val desiredLocale = resolveDesiredLocale(engine, safeText, language)
            val chosenVoice = configureMaleVoice(engine, desiredLocale) ?: run {
                Log.w(TAG, "Refusing TTS synthesis: no verified male offline voice for $desiredLocale")
                return@withContext null
            }

            val uttId = "poco_tts_${UUID.randomUUID()}"
            val outFile = File(appContext.cacheDir, "$uttId.wav")
            val resultHolder = CompletableResult()
            pending[uttId] = resultHolder

            try {
                val rc = engine.synthesizeToFile(safeText, Bundle(), outFile, uttId)
                if (rc != TextToSpeech.SUCCESS) {
                    pending.remove(uttId)
                    Log.w(TAG, "synthesizeToFile failed rc=$rc")
                    return@withContext null
                }
                resultHolder.latch.await(8, TimeUnit.SECONDS)
                if (!resultHolder.ok || !outFile.exists() || outFile.length() <= 44L) {
                    Log.w(TAG, "POCO TTS output invalid ok=${resultHolder.ok} bytes=${outFile.length()}")
                    return@withContext null
                }
                val wavBytes = outFile.readBytes()
                val decoded = RemoteWavReader.decodeWavBytesDetailed(wavBytes)
                val pcm16k = decoded.pcm16kLe
                val durationDeltaMs = kotlin.math.abs(decoded.wavDurationMs - decoded.pcmDurationMs)
                Log.i(
                    TAG,
                    "[TTS_WAV] engine=ANDROID_TTS chars=${safeText.length} locale=$desiredLocale voice=${chosenVoice.name} reqLang=$language " +
                        "rate=${tuningConfig.speechRate} pitch=${tuningConfig.pitch} gain=${tuningConfig.outputGain} " +
                        "format=${decoded.audioFormat} ch=${decoded.channels} rateHz=${decoded.sampleRateHz}Hz " +
                        "bits=${decoded.bitsPerSample} dataBytes=${decoded.dataBytes} wavMs=${decoded.wavDurationMs}ms " +
                        "-> pcm16kBytes=${pcm16k.size} pcmMs=${decoded.pcmDurationMs}ms deltaMs=$durationDeltaMs"
                )
                if (durationDeltaMs > 25L && decoded.wavDurationMs > 0L) {
                    Log.w(TAG, "[TTS_WAV] Duration drift detected: wavMs=${decoded.wavDurationMs} vs pcmMs=${decoded.pcmDurationMs}")
                }
                pcm16k.takeIf { it.isNotEmpty() }
            } catch (t: Throwable) {
                Log.e(TAG, "POCO TTS synthesis error", t)
                null
            } finally {
                pending.remove(uttId)
                runCatching { outFile.delete() }
            }
        }
    }

    private fun synthesizeWithPiperLocked(
        backend: PiperTtsBackend,
        status: PocoTtsModelAvailability.Status,
        safeText: String,
        language: SpeechLanguage,
        isTest: Boolean
    ): Pair<ByteArray, Long>? {
        return try {
            val t0 = System.currentTimeMillis()
            val gen = backend.generate(safeText, sid = 0, speed = tuningConfig.speechRate)
                ?: return null
            if (gen.samples.isEmpty() || gen.sampleRateHz <= 0) return null
            val pcm16k = downsampleFloatTo16kPcm16Le(gen.samples, gen.sampleRateHz)
            val wavMs = (gen.samples.size.toLong() * 1_000L) / gen.sampleRateHz
            val pcmMs = (pcm16k.size.toLong() * 1_000L) / 32_000L
            val genMs = (System.currentTimeMillis() - t0).coerceAtLeast(0L)
            lastSelectedVoiceName = PIPER_RYAN_ID
            val tag = if (isTest) "[TTS_WAV_TEST]" else "[TTS_WAV]"
            runCatching {
                Log.i(
                    TAG,
                    "$tag engine=SHERPA_PIPER voice=$PIPER_RYAN_ID chars=${safeText.length} " +
                        "reqLang=$language rate=${tuningConfig.speechRate} gain=${tuningConfig.outputGain} " +
                        "rateHz=${gen.sampleRateHz}Hz wavMs=${wavMs}ms -> pcm16kBytes=${pcm16k.size} pcmMs=${pcmMs}ms synthMs=${genMs}ms"
                )
            }
            if (pcm16k.isEmpty()) null else (pcm16k to genMs)
        } catch (t: Throwable) {
            runCatching { Log.e(TAG, "Piper TTS synthesis failed, falling back to Android TTS: ${t.message}", t) }
            null
        }
    }

    private fun playPcm16kPreview(pcm16kLe: ByteArray) {
        val gainApplied = applyPcm16Gain(pcm16kLe, tuningConfig.outputGain)
        val minBuf = AudioTrack.getMinBufferSize(
            RemoteWavReader.TARGET_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufBytes = maxOf(minBuf, gainApplied.size)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(RemoteWavReader.TARGET_RATE_HZ)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(bufBytes)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        try {
            track.write(gainApplied, 0, gainApplied.size)
            track.play()
            val durMs = (gainApplied.size.toLong() * 1_000L) / 32_000L
            Thread.sleep((durMs + 150L).coerceAtMost(10_000L))
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    private fun resolveDesiredLocale(engine: TextToSpeech, clean: String, language: SpeechLanguage): Locale {
        val hasTamilScript = PocoReplyLanguagePolicy.containsTamilUnicode(clean)
        return if (hasTamilScript) {
            val ta = Locale("ta", "IN")
            if (engine.isLanguageAvailable(ta) >= TextToSpeech.LANG_AVAILABLE) ta else Locale("en", "IN")
        } else {
            Locale("en", "IN")
        }
    }

    private fun preferredVoiceIdFor(locale: Locale): String =
        if (locale.language.equals("ta", ignoreCase = true)) {
            tuningConfig.preferredTamilVoiceId
        } else {
            tuningConfig.preferredEnglishVoiceId
        }

    private fun configureMaleVoice(engine: TextToSpeech, desiredLocale: Locale): Voice? {
        val voices = runCatching { engine.voices }.getOrNull()
        val chosen = selectBestMaleVoice(voices, desiredLocale, preferredVoiceIdFor(desiredLocale)) ?: return null
        val snap = tuningConfig
        engine.language = chosen.locale ?: desiredLocale
        engine.voice = chosen
        lastSelectedVoiceName = chosen.name
        engine.setSpeechRate(snap.speechRate)
        engine.setPitch(snap.pitch)
        return chosen
    }

    fun shutdown() {
        synchronized(this) {
            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
            tts = null
            initialized = false
        }
        unloadPiper()
    }

    companion object {
        private const val TAG = "PocoTtsSynthesizer"
        const val CHARON_VOICE_ID = "charon-bank"
        const val PIPER_RYAN_ID = "vits-piper-en_US-ryan-medium"
        const val PIPER_TTS_THREADS = 4
        const val DEFAULT_SPEECH_RATE = 0.94f
        const val MIN_SPEECH_RATE = 0.75f
        const val MAX_SPEECH_RATE = 1.20f
        const val DEFAULT_PITCH = 0.90f
        const val MIN_PITCH = 0.70f
        const val MAX_PITCH = 1.15f
        const val DEFAULT_OUTPUT_GAIN = 1.00f
        const val MIN_OUTPUT_GAIN = 0.70f
        const val MAX_OUTPUT_GAIN = 1.50f

        fun clampSpeechRate(rate: Float): Float = rate.coerceIn(MIN_SPEECH_RATE, MAX_SPEECH_RATE)
        fun clampPitch(pitch: Float): Float = pitch.coerceIn(MIN_PITCH, MAX_PITCH)
        fun clampOutputGain(gain: Float): Float = gain.coerceIn(MIN_OUTPUT_GAIN, MAX_OUTPUT_GAIN)

        /**
         * Applies call output gain to 16 kHz mono PCM16 LE bytes with smooth soft-limiting above
         * 85% full scale and hard int16 clamping to avoid harsh digital clipping.
         */
        fun applyPcm16Gain(pcm16Le: ByteArray, gain: Float): ByteArray {
            val safeGain = clampOutputGain(gain)
            if (pcm16Le.size < 2 || kotlin.math.abs(safeGain - 1.0f) <= 0.005f) {
                return pcm16Le
            }
            val sampleCount = pcm16Le.size / 2
            val out = ByteArray(pcm16Le.size)
            val inBuf = java.nio.ByteBuffer.wrap(pcm16Le).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val outBuf = java.nio.ByteBuffer.wrap(out).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val knee = 27_852.0 // ~85% of 32767
            val maxAmp = 32_767.0
            for (i in 0 until sampleCount) {
                val scaled = inBuf.get(i).toDouble() * safeGain
                val absScaled = kotlin.math.abs(scaled)
                val limited = if (absScaled <= knee) {
                    scaled
                } else {
                    val excess = (absScaled - knee) / (maxAmp - knee)
                    val compressed = knee + (maxAmp - knee) * kotlin.math.tanh(excess)
                    if (scaled >= 0.0) compressed else -compressed
                }
                val clamped = kotlin.math.round(limited).toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
                outBuf.put(i, clamped)
            }
            return out
        }

        // Deep / verified male Google TTS offline voice IDs (ordered by preference for Jarvis tone)
        val PREFERRED_MALE_VOICE_IDS: List<String> = listOf(
            "en-gb-x-rjs-local",
            "en-gb-x-gbd-local",
            "en-gb-x-gbb-local",
            "en-in-x-end-local",
            "en-us-x-tpd-local",
            "en-us-x-iom-local",
            "en-us-x-iol-local",
            "en-au-x-aud-local",
            "en-au-x-auc-local",
            "ta-in-x-tad-local"
        )

        private val KNOWN_FEMALE_MARKERS = listOf(
            "-sfg-", "-gba-", "-gbc-", "-gbg-", "-ena-", "-enb-", "-enc-", "-ene-",
            "-sfb-", "-tpc-", "-tpf-", "-iob-", "-iog-", "-aub-",
            "-taa-", "-tab-", "-tac-", "female", "woman"
        )

        fun isExcludedFemaleVoice(voiceName: String): Boolean {
            val lower = voiceName.lowercase()
            return lower.endsWith("-language") || KNOWN_FEMALE_MARKERS.any { it in lower }
        }

        fun sanitizeTtsInput(text: String, language: SpeechLanguage): String {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return ""
            val resolved = PocoReplyLanguagePolicy.sanitizeReply(
                rawReply = trimmed,
                targetLanguage = PocoReplyLanguagePolicy.resolveReplyLanguage(language)
            )
            if (resolved != trimmed) {
                runCatching { Log.w(TAG, "[TTS_LANG_GUARD] Blocked Tanglish/script mismatch for lang=$language") }
            }
            return resolved
        }

        fun filterVerifiedMaleVoices(
            voices: List<VoiceCandidate>,
            preferredLanguage: String
        ): List<VoiceCandidate> {
            val offline = voices.filter { v ->
                !v.isNetworkRequired &&
                    v.name.isNotBlank() &&
                    !v.features.any { f -> f.equals("notInstalled", ignoreCase = true) }
            }
            if (offline.isEmpty()) return emptyList()

            val curatedSet = PREFERRED_MALE_VOICE_IDS.toSet()
            val filtered = offline.filter { v ->
                val matchesLang = if (preferredLanguage.equals("ta", ignoreCase = true)) {
                    v.language.equals("ta", ignoreCase = true)
                } else {
                    v.language.equals(preferredLanguage, ignoreCase = true) ||
                        v.language.equals("en", ignoreCase = true)
                }
                if (!matchesLang || isExcludedFemaleVoice(v.name)) return@filter false
                if (v.features.any { f -> f.contains("female", ignoreCase = true) }) return@filter false
                val inCurated = curatedSet.any { it.equals(v.name, ignoreCase = true) }
                val explicitMale = v.features.any { f -> f.contains("male", ignoreCase = true) }
                inCurated || explicitMale
            }

            return filtered.sortedBy { v ->
                val idx = PREFERRED_MALE_VOICE_IDS.indexOfFirst { it.equals(v.name, ignoreCase = true) }
                if (idx >= 0) idx else Int.MAX_VALUE
            }
        }

        fun selectBestMaleVoiceName(
            voices: List<VoiceCandidate>,
            preferredLanguage: String,
            preferredVoiceId: String = ""
        ): String? {
            val verifiedMales = filterVerifiedMaleVoices(voices, preferredLanguage)
            if (verifiedMales.isEmpty()) return null
            if (preferredVoiceId.isNotBlank()) {
                val explicit = verifiedMales.firstOrNull { it.name.equals(preferredVoiceId.trim(), ignoreCase = true) }
                if (explicit != null) return explicit.name
            }
            return verifiedMales.first().name
        }

        fun selectBestMaleVoice(
            voices: Collection<Voice>?,
            preferredLocale: Locale,
            preferredVoiceId: String = ""
        ): Voice? {
            if (voices.isNullOrEmpty()) return null
            val mapped = voices.map { v ->
                VoiceCandidate(
                    name = v.name,
                    language = v.locale?.language.orEmpty(),
                    isNetworkRequired = v.isNetworkConnectionRequired,
                    features = v.features.orEmpty()
                )
            }
            val selectedName = selectBestMaleVoiceName(mapped, preferredLocale.language, preferredVoiceId) ?: return null
            return voices.firstOrNull { it.name.equals(selectedName, ignoreCase = true) }
        }

        /**
         * Anti-aliased downsampler converting Kokoro float PCM (e.g. 24 kHz) into 16 kHz mono PCM16 LE.
         */
        fun downsampleFloatTo16kPcm16Le(samples: FloatArray, inRateHz: Int): ByteArray {
            if (samples.isEmpty() || inRateHz <= 0) return ByteArray(0)
            val filtered = DoubleArray(samples.size) { samples[it].toDouble() }
            if (inRateHz > RemoteWavReader.TARGET_RATE_HZ) {
                val w0 = 2.0 * Math.PI * 7_200.0 / inRateHz.toDouble()
                val alpha = kotlin.math.sin(w0) / (2.0 * 0.70710678)
                val cosw = kotlin.math.cos(w0)
                val a0 = 1.0 + alpha
                val b0 = ((1.0 - cosw) * 0.5) / a0
                val b1 = (1.0 - cosw) / a0
                val b2 = b0
                val a1 = (-2.0 * cosw) / a0
                val a2 = (1.0 - alpha) / a0
                var x1 = 0.0
                var x2 = 0.0
                var y1 = 0.0
                var y2 = 0.0
                for (i in filtered.indices) {
                    val x0 = filtered[i]
                    val y0 = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
                    x2 = x1
                    x1 = x0
                    y2 = y1
                    y1 = y0
                    filtered[i] = y0
                }
            }

            val outRate = RemoteWavReader.TARGET_RATE_HZ
            val outCount = if (inRateHz == outRate) {
                filtered.size
            } else {
                ((filtered.size.toLong() * outRate) / inRateHz).toInt().coerceAtLeast(1)
            }
            val outBytes = ByteArray(outCount * 2)
            val outBuf = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            if (inRateHz == outRate) {
                for (i in 0 until outCount) {
                    val s = (filtered[i].coerceIn(-1.0, 1.0) * 32767.0).roundToInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    outBuf.put(i, s)
                }
            } else {
                val ratio = inRateHz.toDouble() / outRate.toDouble()
                for (i in 0 until outCount) {
                    val srcPos = i * ratio
                    val idx0 = srcPos.toInt().coerceIn(0, filtered.lastIndex)
                    val idx1 = minOf(idx0 + 1, filtered.lastIndex)
                    val frac = srcPos - idx0
                    val v = filtered[idx0] + (filtered[idx1] - filtered[idx0]) * frac
                    val s = (v.coerceIn(-1.0, 1.0) * 32767.0).roundToInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    outBuf.put(i, s)
                }
            }
            return outBytes
        }
    }
}
