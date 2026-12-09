package com.surya.jarvis.offline

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.surya.jarvis.audio.AudioConfig
import com.surya.jarvis.audio.EnergyVad
import com.surya.jarvis.audio.WavCodec
import com.surya.jarvis.call.PromptKind
import com.surya.jarvis.call.ScreeningPolicy
import com.surya.jarvis.cloud.AudioSendStats
import com.surya.jarvis.cloud.EngineEvent
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.LiveSpeechEngine
import com.surya.jarvis.cloud.SessionConfig
import com.surya.jarvis.cloud.SpeechLanguage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Stage 3 completely offline speech screening engine:
 * 16 kHz PCM -> EnergyVad/StreamingSttEngine -> OfflineAsrNormalizer + ScamGuard + OfflineDialogManager ->
 * cached 16 kHz WAV reply bytes emitted via EngineEvent.AudioOut + TurnComplete / end_call / flag_scam.
 */
class OfflineSpeechEngine(
    private val modelDir: File,
    private val promptPcmLoader: (PromptKind, GreetingMode, SpeechLanguage) -> ByteArray,
    private val sttFactory: () -> StreamingSttEngine = { SherpaOnnxSttEngine(numThreads = 2) },
    private val customScamKeywords: List<String> = emptyList(),
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val hasPromptAsset: (PromptKind, GreetingMode, SpeechLanguage) -> Boolean = { _, _, _ -> true },
    private val sttFactoryForConfig: ((SessionConfig) -> StreamingSttEngine)? = null
) : LiveSpeechEngine {

    private constructor(
        context: Context,
        customScamKeywords: List<String>,
        resolved: OfflineModelAvailability.Status
    ) : this(
        modelDir = resolved.modelDir,
        promptPcmLoader = { kind, mode, language ->
            loadAssetPromptPcm16kLe(context.applicationContext, kind, mode, language)
        },
        sttFactory = {
            OfflineModelAvailability.createSttEngine(resolved.engineKind)
        },
        customScamKeywords = customScamKeywords,
        hasPromptAsset = { kind, mode, language ->
            assetExists(context.applicationContext, kind, mode, language)
        },
        sttFactoryForConfig = { config ->
            OfflineModelAvailability.createSttEngine(
                kind = resolved.engineKind,
                numThreads = OfflineModelAvailability.DEFAULT_STT_THREADS,
                language = OfflineModelAvailability.whisperLanguageFor(config.language)
            )
        }
    )

    constructor(context: Context, customScamKeywords: List<String> = emptyList()) : this(
        context = context,
        customScamKeywords = customScamKeywords,
        resolved = OfflineModelAvailability.check(context)
    )

    override val isCloudEngine: Boolean = false

    private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 128)
    override val events: Flow<EngineEvent> = _events.asSharedFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sttLock = Any()
    private val closed = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val lastFrameAtMs = AtomicLong(-1L)

    private var stt: StreamingSttEngine? = null
    private var dialog: OfflineDialogManager? = null
    private var activeConfig: SessionConfig? = null
    private var preconnectBuffer = ArrayDeque<ByteArray>()
    private var lastPartialNormalized: String = ""

    @Volatile
    var latestSummaryText: String = ""
        private set

    @Volatile
    var isModelLoaded: Boolean = false
        private set

    override fun connect(config: SessionConfig) {
        closed.set(false)
        connected.set(false)
        activeConfig = config
        latestSummaryText = ""
        lastPartialNormalized = ""
        dialog = OfflineDialogManager(
            mode = config.greetingMode,
            configuredLanguage = config.language,
            customScamKeywords = customScamKeywords
        )

        scope.launch {
            val initStart = nowMs()
            try {
                val engine = sttFactoryForConfig?.invoke(config) ?: sttFactory()
                engine.init(modelDir)
                synchronized(sttLock) {
                    if (closed.get()) {
                        engine.release()
                        modelLoaded = false
                        return@launch
                    }
                    stt = engine
                    modelLoaded = true
                    connected.set(true)
                }
                safeLogI("OfflineSpeechEngine initialized (${engine.name}) in ${nowMs() - initStart}ms")
                _events.tryEmit(EngineEvent.Connected)
            } catch (t: Throwable) {
                synchronized(sttLock) {
                    preconnectBuffer.clear()
                    try {
                        stt?.release()
                    } catch (_: Throwable) {
                    }
                    stt = null
                    modelLoaded = false
                    connected.set(false)
                }
                safeLogE("OfflineSpeechEngine failed to initialize", t)
                _events.tryEmit(EngineEvent.Error("Offline STT init failed: ${t.message}", t))
            }
        }
    }

    private var modelLoaded: Boolean
        get() = isModelLoaded
        set(value) {
            isModelLoaded = value
        }

    override fun sendModelTurn(text: String) = Unit

    override fun sendAudio(pcm16k: ByteArray, length: Int) {
        sendAudioAndReport(pcm16k, length)
    }

    override fun sendAudioAndReport(pcm16k: ByteArray, length: Int): Boolean {
        if (closed.get()) return false
        val safeLen = length.coerceIn(0, pcm16k.size)
        if (safeLen <= 0) return false
        val copy = pcm16k.copyOf(safeLen)
        lastFrameAtMs.set(nowMs())

        synchronized(sttLock) {
            val engine = stt
            if (engine == null || !connected.get()) {
                if (preconnectBuffer.size >= MAX_PRECONNECT_FRAMES) preconnectBuffer.removeFirst()
                preconnectBuffer.addLast(copy)
                return true
            }
            try {
                val update = engine.acceptPcm16k(copy, copy.size)
                if (update != null && update.text.isNotBlank()) {
                    handleSttUpdate(update.text, isFinal = false)
                }
            } catch (t: Throwable) {
                failAndUnloadLocked("acceptPcm16k", t)
                return false
            }
        }
        return true
    }

    override fun recordCallerAudioFrame(pcm16k: ByteArray, length: Int) {
        if (closed.get()) return
        val safeLen = length.coerceIn(0, pcm16k.size)
        if (safeLen <= 0) return
        synchronized(sttLock) {
            if (preconnectBuffer.size >= MAX_PRECONNECT_FRAMES) preconnectBuffer.removeFirst()
            preconnectBuffer.addLast(pcm16k.copyOf(safeLen))
        }
    }

    override fun replayBufferedCallerAudio() {
        val buffered: List<ByteArray>
        synchronized(sttLock) {
            if (stt == null || !connected.get() || preconnectBuffer.isEmpty()) return
            buffered = preconnectBuffer.toList()
            preconnectBuffer.clear()
        }
        buffered.forEach { frame ->
            synchronized(sttLock) {
                val engine = stt ?: return@forEach
                try {
                    engine.acceptPcm16k(frame, frame.size)?.let { update ->
                        if (update.text.isNotBlank()) handleSttUpdate(update.text, isFinal = false)
                    }
                } catch (t: Throwable) {
                    failAndUnloadLocked("replayBufferedCallerAudio", t)
                    return
                }
            }
        }
    }

    override fun onCallerUtteranceForwarded() {
        if (closed.get() || !connected.get()) return
        val finalText: String
        synchronized(sttLock) {
            val engine = stt ?: return
            try {
                finalText = engine.finalizeUtterance()
                engine.resetStream()
                lastPartialNormalized = ""
            } catch (t: Throwable) {
                failAndUnloadLocked("finalizeUtterance", t)
                return
            }
        }
        handleSttUpdate(finalText, isFinal = true)
    }

    fun onLowMemoryPressure(reason: String) {
        var emitted = false
        synchronized(sttLock) {
            if (stt == null && !modelLoaded) return
            preconnectBuffer.clear()
            try {
                stt?.release()
            } catch (_: Throwable) {
            }
            stt = null
            modelLoaded = false
            connected.set(false)
            lastPartialNormalized = ""
            if (!closed.get()) {
                emitted = true
            }
        }
        safeLogE("OfflineSpeechEngine unloaded under low memory: $reason")
        if (emitted) {
            _events.tryEmit(EngineEvent.Error("Offline STT unloaded due to low memory: $reason"))
        }
    }

    private fun failAndUnloadLocked(stage: String, t: Throwable) {
        preconnectBuffer.clear()
        try {
            stt?.release()
        } catch (_: Throwable) {
        }
        stt = null
        modelLoaded = false
        connected.set(false)
        lastPartialNormalized = ""
        safeLogE("OfflineSpeechEngine $stage failure; unloading model", t)
        if (!closed.get()) {
            _events.tryEmit(
                EngineEvent.Error(
                    "Offline STT $stage failed (${t::class.simpleName ?: "Error"}): ${t.message}",
                    t
                )
            )
        }
    }

    fun onCallerSilenceTurn() {
        if (closed.get() || !connected.get()) return
        handleSttUpdate("", isFinal = true)
    }

    override fun sendText(text: String) {
        if (closed.get()) return
        handleSttUpdate(text, isFinal = true)
    }

    override fun sendToolResponse(callId: String, name: String, resultJson: JSONObject): Boolean = true

    override fun audioSendStats(): AudioSendStats = AudioSendStats(
        queueSizeBytes = 0L,
        lastFrameSentElapsedMs = lastFrameAtMs.get().takeIf { it >= 0L },
        sendFailures = 0L
    )

    override fun interrupt() {
        synchronized(sttLock) {
            stt?.resetStream()
            lastPartialNormalized = ""
        }
    }

    override fun close(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        connected.set(false)
        synchronized(sttLock) {
            preconnectBuffer.clear()
            stt?.release()
            stt = null
            modelLoaded = false
        }
        scope.cancel()
        safeLogI("OfflineSpeechEngine closed: $reason")
    }

    private fun safeLogI(message: String) {
        try {
            Log.i(TAG, message)
        } catch (_: Throwable) {
        }
    }

    private fun safeLogE(message: String, t: Throwable? = null) {
        try {
            Log.e(TAG, message, t)
        } catch (_: Throwable) {
        }
    }

    private fun handleSttUpdate(rawText: String, isFinal: Boolean) {
        val dlg = dialog ?: return
        val normalized = OfflineAsrNormalizer.normalize(rawText)
        if (!isFinal && normalized == lastPartialNormalized) return
        if (!isFinal && normalized.isNotBlank()) {
            lastPartialNormalized = normalized
        }

        if (normalized.isNotBlank() || isFinal) {
            _events.tryEmit(EngineEvent.CallerTranscript(normalized, isFinal = isFinal))
        }

        val config = activeConfig ?: return
        when (val decision = dlg.onTranscript(normalized, isFinal = isFinal, nowMs = nowMs())) {
            OfflineDialogManager.Decision.ContinueListening -> Unit
            OfflineDialogManager.Decision.PauseForScamCheck -> {
                _events.tryEmit(EngineEvent.Interrupted)
            }
            is OfflineDialogManager.Decision.PromptAndContinue -> {
                emitPromptReply(decision.promptKind, config.greetingMode, decision.language, decision.replyText)
                if (decision.isScamAlert) {
                    _events.tryEmit(
                        EngineEvent.ToolCall(
                            callId = "offline_scam_warn_${nowMs()}",
                            name = "scam_refusal_warn",
                            args = JSONObject().put("reason", "Offline Tier-2 scam keyword + request verb")
                        )
                    )
                }
            }
            is OfflineDialogManager.Decision.EnterMessageRecording -> {
                latestSummaryText = decision.summary
                val promptPcm = promptPcmLoader(decision.promptKind, config.greetingMode, decision.language)
                val gapSilence = ByteArray((AudioConfig.SAMPLE_RATE_HZ * 160 / 1000) * 2)
                val beepPcm = shortsToPcm16Le(
                    WavCodec.generateSineTone16k(freqHz = 880.0, durationMs = 350, amplitude = 5000)
                )
                val combined = promptPcm + gapSilence + beepPcm
                val caption = resolveSpokenCaption(
                    kind = decision.promptKind,
                    mode = config.greetingMode,
                    language = decision.language,
                    preferredText = decision.replyText
                ) + " (beep)"
                if (caption.isNotBlank()) {
                    _events.tryEmit(EngineEvent.JarvisTranscript(caption, isFinal = true))
                }
                if (combined.isNotEmpty()) {
                    _events.tryEmit(EngineEvent.AudioOut(combined, AudioConfig.SAMPLE_RATE_HZ))
                }
                _events.tryEmit(
                    EngineEvent.ToolCall(
                        callId = "offline_record_${nowMs()}",
                        name = "record_message",
                        args = JSONObject().put("reason", "Unrecognized speech; switching to message recording")
                    )
                )
                _events.tryEmit(EngineEvent.TurnComplete)
            }
            is OfflineDialogManager.Decision.ReplyAndEnd -> {
                latestSummaryText = decision.summary
                if (decision.isScam) {
                    _events.tryEmit(
                        EngineEvent.ToolCall(
                            callId = "offline_scam_${nowMs()}",
                            name = "flag_scam",
                            args = JSONObject().put("reason", decision.reason)
                        )
                    )
                } else {
                    _events.tryEmit(
                        EngineEvent.ToolCall(
                            callId = "offline_end_${nowMs()}",
                            name = "end_call",
                            args = JSONObject().put("reason", decision.reason)
                        )
                    )
                    emitPromptReply(decision.promptKind, config.greetingMode, decision.language, decision.replyText)
                }
            }
        }
    }

    private fun emitPromptReply(
        kind: PromptKind,
        mode: GreetingMode,
        language: SpeechLanguage,
        replyText: String
    ) {
        val pcm = promptPcmLoader(kind, mode, language)
        val caption = resolveSpokenCaption(kind, mode, language, replyText)
        if (caption.isNotBlank()) {
            _events.tryEmit(EngineEvent.JarvisTranscript(caption, isFinal = true))
        }
        if (pcm.isNotEmpty()) {
            _events.tryEmit(EngineEvent.AudioOut(pcm, AudioConfig.SAMPLE_RATE_HZ))
        }
        _events.tryEmit(EngineEvent.TurnComplete)
    }

    private fun resolveSpokenCaption(
        kind: PromptKind,
        mode: GreetingMode,
        language: SpeechLanguage,
        preferredText: String
    ): String {
        if (hasPromptAsset(kind, mode, language)) return preferredText
        val isFallbackPrompt = kind == PromptKind.PLEASE_REPEAT ||
            kind == PromptKind.DID_NOT_UNDERSTAND ||
            kind == PromptKind.LEAVE_MESSAGE_AFTER_BEEP ||
            kind == PromptKind.ONE_MOMENT
        return if (isFallbackPrompt) {
            "Are you still there? Please go ahead when you are ready."
        } else {
            preferredText
        }
    }

    companion object {
        private const val TAG = "JarvisOfflineEngine"
        private const val MAX_PRECONNECT_FRAMES = 250 // 5 seconds at 20 ms/frame
        const val DEFAULT_MODEL_SUBDIR = OfflineModelAvailability.WHISPER_MODEL_SUBDIR

        fun assetExists(
            context: Context,
            kind: PromptKind,
            mode: GreetingMode,
            language: SpeechLanguage
        ): Boolean {
            val primary = ScreeningPolicy.assetPath(kind, mode, language)
            val fallback = ScreeningPolicy.assetPath(kind, mode, SpeechLanguage.ENGLISH_IN)
            return listOf(primary, fallback).any { path ->
                try {
                    context.assets.open(path).use { true }
                } catch (_: Exception) {
                    false
                }
            }
        }

        fun loadAssetPromptPcm16kLe(
            context: Context,
            kind: PromptKind,
            mode: GreetingMode,
            language: SpeechLanguage
        ): ByteArray {
            val primary = ScreeningPolicy.assetPath(kind, mode, language)
            val fallback = ScreeningPolicy.assetPath(kind, mode, SpeechLanguage.ENGLISH_IN)
            val fallbackSpokenKind = when (kind) {
                PromptKind.PLEASE_REPEAT,
                PromptKind.DID_NOT_UNDERSTAND,
                PromptKind.LEAVE_MESSAGE_AFTER_BEEP,
                PromptKind.ONE_MOMENT -> PromptKind.STILL_THERE
                else -> null
            }
            val shorts = WavCodec.loadAssetWav16kMono(context, primary)
                ?: WavCodec.loadAssetWav16kMono(context, fallback)
                ?: fallbackSpokenKind?.let {
                    WavCodec.loadAssetWav16kMono(context, ScreeningPolicy.assetPath(it, mode, language))
                        ?: WavCodec.loadAssetWav16kMono(context, ScreeningPolicy.assetPath(it, mode, SpeechLanguage.ENGLISH_IN))
                }
                ?: WavCodec.generateSineTone16k(freqHz = 660.0, durationMs = 240, amplitude = 4000)
            return shortsToPcm16Le(shorts)
        }

        fun shortsToPcm16Le(shorts: ShortArray): ByteArray {
            val bytes = ByteArray(shorts.size * 2)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts)
            return bytes
        }
    }
}
