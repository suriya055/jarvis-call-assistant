package com.surya.jarvis.remote.offline

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.surya.jarvis.remote.cloud.AudioSendStats
import com.surya.jarvis.remote.cloud.EngineEvent
import com.surya.jarvis.remote.cloud.LiveSpeechEngine
import com.surya.jarvis.remote.cloud.SessionConfig
import com.surya.jarvis.remote.cloud.SpeechLanguage
import com.surya.jarvis.shared.model.CallCategory
import com.surya.jarvis.shared.model.GreetingMode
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * POCO-hosted Offline AI speech engine (implements LiveSpeechEngine):
 * 16 kHz caller PCM -> PocoEnergyVad -> Sherpa-ONNX Whisper-Tiny / Zipformer STT ->
 * PocoLocalLlmEngine (GGUF via llama.cpp, <= 4.2s) with instant rule-based PocoOfflineDialogManager fallback ->
 * PocoTtsSynthesizer (16 kHz PCM16) -> EngineEvent.AudioOut & SuggestedReplies.
 */
class PocoOfflineBrainEngine(
    private val modelDir: File?,
    private val engineKind: PocoOfflineModelAvailability.EngineKind?,
    private val ttsSynthesizer: suspend (String, SpeechLanguage) -> ByteArray?,
    private val localLlmEngine: PocoLocalLlmEngine? = null,
    private val autoReplyEnabledProvider: () -> Boolean = { true },
    private val debugWavWriter: PocoDebugWavWriter? = null,
    private val postGreetingCooldownMs: Long = DEFAULT_POST_GREETING_COOLDOWN_MS,
    private val sttFactory: (PocoOfflineModelAvailability.EngineKind?, SessionConfig) -> PocoStreamingSttEngine = { kind, cfg ->
        PocoOfflineModelAvailability.createSttEngine(
            kind = kind,
            numThreads = PocoOfflineModelAvailability.DEFAULT_STT_THREADS,
            language = PocoOfflineModelAvailability.whisperLanguageFor(cfg.sttLanguageHint)
        )
    },
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val allowNoLocalSttModel: Boolean = false
) : LiveSpeechEngine {

    constructor(
        context: Context,
        ttsSynthesizer: suspend (String, SpeechLanguage) -> ByteArray?,
        localLlmEngine: PocoLocalLlmEngine? = null,
        autoReplyEnabledProvider: () -> Boolean = { true },
        warmSttPool: PocoWarmSttPool? = null
    ) : this(
        modelDir = PocoOfflineModelAvailability.check(context).takeIf { it.ready }?.modelDir,
        engineKind = PocoOfflineModelAvailability.check(context).engineKind,
        ttsSynthesizer = ttsSynthesizer,
        localLlmEngine = localLlmEngine,
        autoReplyEnabledProvider = autoReplyEnabledProvider,
        debugWavWriter = PocoDebugWavWriter(
            context.applicationContext.getExternalFilesDir(null)?.let {
                File(it, PocoDebugWavWriter.DEBUG_STT_SUBDIR)
            }
        ),
        sttFactory = { kind, cfg ->
            val st = PocoOfflineModelAvailability.check(context)
            val dir = st.takeIf { it.ready }?.modelDir
            val lang = PocoOfflineModelAvailability.whisperLanguageFor(cfg.sttLanguageHint)
            val offlineEngine = if (warmSttPool != null && dir != null) {
                warmSttPool.acquireOrCreate(
                    modelDir = dir,
                    kind = kind,
                    language = lang,
                    numThreads = PocoOfflineModelAvailability.DEFAULT_STT_THREADS
                )
            } else {
                PocoOfflineModelAvailability.createSttEngine(
                    kind = kind,
                    numThreads = PocoOfflineModelAvailability.DEFAULT_STT_THREADS,
                    language = lang
                )
            }
            if (GoogleSpeechRecognizerSttEngine.isSupported(context)) {
                GoogleSpeechRecognizerSttEngine(
                    context = context,
                    language = cfg.language,
                    fallbackEngine = offlineEngine
                )
            } else {
                offlineEngine
            }
        },
        allowNoLocalSttModel = GoogleSpeechRecognizerSttEngine.isSupported(context)
    )

    override val isCloudEngine: Boolean = false

    private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 128)
    override val events: Flow<EngineEvent> = _events.asSharedFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sttLock = Any()
    private val closed = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val lastFrameAtMs = AtomicLong(-1L)
    private val callerTurnCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val consecutiveBlankFinals = java.util.concurrent.atomic.AtomicInteger(0)

    private var stt: PocoStreamingSttEngine? = null
    private var dialog: PocoOfflineDialogManager? = null
    private var vad: PocoEnergyVad? = null
    private var activeConfig: SessionConfig? = null
    private var lastPartialNormalized: String = ""
    @Volatile
    private var suppressAudioUntilElapsedMs: Long = 0L
    private val recentHistory = ArrayDeque<String>()

    override fun connect(config: SessionConfig) {
        closed.set(false)
        connected.set(false)
        callerTurnCount.set(0)
        consecutiveBlankFinals.set(0)
        activeConfig = config
        lastPartialNormalized = ""
        suppressAudioUntilElapsedMs = 0L
        recentHistory.clear()
        vad = PocoEnergyVad(endSilenceMs = config.endSilenceMs.toLong().coerceIn(450L, 2_000L))
        dialog = PocoOfflineDialogManager(
            ownerName = config.ownerName,
            mode = config.greetingMode,
            configuredLanguage = config.language
        )

        val dir = modelDir
        if ((dir == null || engineKind == null) && !allowNoLocalSttModel) {
            _events.tryEmit(EngineEvent.Error("POCO offline STT model not found in stt_models/"))
            return
        }

        if (localLlmEngine != null && localLlmEngine.isAvailable()) {
            scope.launch {
                if (!closed.get()) {
                    localLlmEngine.warmUp()
                }
            }
        }

        scope.launch {
            val initStart = nowMs()
            try {
                val engine = sttFactory(engineKind, config)
                engine.init(dir ?: File("."))
                synchronized(sttLock) {
                    if (closed.get()) {
                        engine.release()
                        return@launch
                    }
                    stt = engine
                    connected.set(true)
                }
                safeLogI(
                    "[STT_CFG] engine=${engine.name} kind=$engineKind modelDir=${dir?.name ?: "google-stt"} " +
                        "sttHint=${config.sttLanguageHint} whisperLang=${PocoOfflineModelAvailability.whisperLanguageFor(config.sttLanguageHint).ifBlank { "auto" }} " +
                        "replyLang=${PocoReplyLanguagePolicy.resolveReplyLanguage(config.language)} " +
                        "llm=${localLlmEngine?.status()?.detail ?: "none"} initMs=${nowMs() - initStart}"
                )
                _events.tryEmit(EngineEvent.Connected)
            } catch (t: Throwable) {
                synchronized(sttLock) {
                    runCatching { stt?.release() }
                    stt = null
                    connected.set(false)
                }
                safeLogE("PocoOfflineBrainEngine init failed", t)
                _events.tryEmit(EngineEvent.Error("Offline STT init failed: ${t.message}", t))
            }
        }
    }

    override fun sendModelTurn(text: String) {
        val clean = text.trim()
        if (clean.isBlank()) return
        if (clean.startsWith("[")) return
        // Greeting/TTS was played on Redmi; reset stale echo buffers & apply brief cooldown
        vad?.reset()
        synchronized(sttLock) {
            stt?.resetStream()
            lastPartialNormalized = ""
        }
        if (postGreetingCooldownMs > 0L) {
            suppressAudioUntilElapsedMs = nowMs() + postGreetingCooldownMs
        }
        synchronized(recentHistory) {
            if (recentHistory.size >= MAX_HISTORY_LINES) recentHistory.removeFirst()
            recentHistory.addLast("Jarvis: $clean")
        }
    }

    override fun sendAudio(pcm16k: ByteArray, length: Int) {
        sendAudioAndReport(pcm16k, length)
    }

    override fun sendAudioAndReport(pcm16k: ByteArray, length: Int): Boolean {
        if (closed.get()) return false
        val safeLen = length.coerceIn(0, pcm16k.size)
        if (safeLen <= 0) return false
        val now = nowMs()
        lastFrameAtMs.set(now)
        if (suppressAudioUntilElapsedMs > 0L && now < suppressAudioUntilElapsedMs) {
            return true
        }

        val copy = pcm16k.copyOf(safeLen)
        val decision = vad?.processFrame(copy, copy.size) ?: return false

        synchronized(sttLock) {
            val engine = stt ?: return false
            if (!connected.get()) return false
            try {
                when (decision.event) {
                    PocoEnergyVad.Event.SPEECH_STARTED,
                    PocoEnergyVad.Event.SPEECH_FRAME -> {
                        val update = engine.acceptPcm16k(copy, copy.size)
                        if (update != null && update.text.isNotBlank()) {
                            handleSttUpdate(update.text, isFinal = false)
                        }
                    }
                    PocoEnergyVad.Event.UTTERANCE_COMPLETE -> {
                        val uttBytes = decision.utterancePcm
                        val savedDebug = if (uttBytes != null && uttBytes.isNotEmpty()) {
                            debugWavWriter?.saveUtterance(uttBytes)
                        } else {
                            null
                        }
                        val tStt0 = nowMs()
                        val finalText = if (
                            uttBytes != null &&
                            uttBytes.isNotEmpty() &&
                            (engineKind == PocoOfflineModelAvailability.EngineKind.WHISPER_SMALL ||
                                engineKind == PocoOfflineModelAvailability.EngineKind.WHISPER_TINY)
                        ) {
                            engine.decodeCompleteUtterance(uttBytes)
                        } else {
                            engine.finalizeUtterance()
                        }
                        val sttMs = (nowMs() - tStt0).coerceAtLeast(0L)
                        val turnStartMs = nowMs()
                        engine.resetStream()
                        lastPartialNormalized = ""
                        val uttMs = savedDebug?.durationMs ?: 0L
                        val debugNote = savedDebug?.let {
                            "sttMs=${sttMs}ms wav=${it.fileName} durMs=${it.durationMs} rms=${"%.1f".format(it.rms)} peak=${it.peak}"
                        } ?: "sttMs=${sttMs}ms wav=none"
                        safeLogI("[VAD_UTT] bytes=${uttBytes?.size ?: 0} floor=${"%.1f".format(vad?.noiseFloorRms ?: 0.0)} $debugNote raw=\"$finalText\"")
                        handleSttUpdate(
                            rawText = finalText,
                            isFinal = true,
                            debugNote = debugNote,
                            sttMs = sttMs,
                            turnStartMs = turnStartMs,
                            uttDurationMs = uttMs
                        )
                    }
                    PocoEnergyVad.Event.NONE -> Unit
                }
            } catch (t: Throwable) {
                safeLogE("Offline STT audio failure", t)
                _events.tryEmit(EngineEvent.Error("Offline STT runtime failed: ${t.message}", t))
                return false
            }
        }
        return true
    }

    override fun onCallerUtteranceForwarded() {
        if (closed.get() || !connected.get()) return
        val tStt0 = nowMs()
        val finalText: String
        synchronized(sttLock) {
            val engine = stt ?: return
            finalText = engine.finalizeUtterance()
            engine.resetStream()
            lastPartialNormalized = ""
        }
        val sttMs = (nowMs() - tStt0).coerceAtLeast(0L)
        if (finalText.isNotBlank()) {
            handleSttUpdate(finalText, isFinal = true, sttMs = sttMs, turnStartMs = nowMs())
        }
    }

    override fun sendText(text: String) {
        if (closed.get()) return
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("[")) return
        handleSttUpdate(trimmed, isFinal = true, sttMs = 0L, turnStartMs = nowMs())
    }

    override fun sendToolResponse(callId: String, name: String, resultJson: JSONObject): Boolean = true

    override fun audioSendStats(): AudioSendStats = AudioSendStats(
        queueSizeBytes = 0L,
        lastFrameSentElapsedMs = lastFrameAtMs.get().takeIf { it >= 0L },
        sendFailures = 0L
    )

    override fun interrupt() {
        vad?.reset()
        synchronized(sttLock) {
            stt?.resetStream()
            lastPartialNormalized = ""
        }
    }

    override fun close(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        connected.set(false)
        synchronized(sttLock) {
            runCatching { stt?.release() }
            stt = null
        }
        scope.cancel()
        if (localLlmEngine != null) {
            CoroutineScope(Dispatchers.IO).launch {
                localLlmEngine.unload()
            }
        }
        safeLogI("PocoOfflineBrainEngine closed: $reason")
    }

    private fun handleSttUpdate(
        rawText: String,
        isFinal: Boolean,
        debugNote: String = "",
        sttMs: Long = 0L,
        turnStartMs: Long = nowMs(),
        uttDurationMs: Long = 0L
    ) {
        val normalized = PocoOfflineAsrNormalizer.normalize(rawText)
        if (!isFinal && normalized == lastPartialNormalized) return
        if (!isFinal) {
            lastPartialNormalized = normalized
        }
        val sttName = synchronized(sttLock) { stt?.name.orEmpty() }
        if (normalized.isBlank()) {
            if (isFinal) {
                val blankCount = consecutiveBlankFinals.incrementAndGet()
                safeLogI("[STT_IGNORED] blank/noise model=$sttName count=$blankCount raw=\"$rawText\" $debugNote")
                if (blankCount >= MAX_CONSECUTIVE_BLANK_FINALS) {
                    val reason = "POCO STT returned no transcript for $blankCount caller utterances"
                    safeLogE("$reason; handing off to Offline Message Taker")
                    _events.tryEmit(EngineEvent.Error(reason))
                }
            }
            return
        }
        if (isFinal) {
            consecutiveBlankFinals.set(0)
            safeLogI("[STT_FINAL] model=$sttName norm=\"$normalized\" raw=\"$rawText\" $debugNote")
        }
        _events.tryEmit(EngineEvent.CallerTranscript(normalized, isFinal))

        if (!isFinal) {
            // Instant rule check on partial STT frames for hard Tier-1 scam protection
            val dm = dialog ?: return
            val partialDecision = dm.onTranscript(normalized, isFinal = false, nowMs())
            if (partialDecision is PocoOfflineDialogManager.Decision.ReplyAndEnd && partialDecision.isScam) {
                emitRuleDecision(partialDecision, dm, sttMs = sttMs, llmMs = 0L, turnStartMs = turnStartMs, uttDurationMs = uttDurationMs)
            }
            return
        }

        val turnNumber = callerTurnCount.incrementAndGet()
        val contextSnapshot = synchronized(recentHistory) {
            recentHistory.joinToString(" | ").also {
                if (normalized.isNotBlank()) {
                    if (recentHistory.size >= MAX_HISTORY_LINES) recentHistory.removeFirst()
                    recentHistory.addLast("Caller: $normalized")
                }
            }
        }

        val llm = localLlmEngine
        val cfg = activeConfig
        if (llm != null && cfg != null && llm.isAvailable()) {
            scope.launch {
                val tLlm0 = nowMs()
                val llmRes = llm.generateCallTurn(
                    callerText = normalized,
                    recentContext = contextSnapshot,
                    ownerName = cfg.ownerName,
                    greetingMode = cfg.greetingMode,
                    language = cfg.language
                )
                val llmMs = (nowMs() - tLlm0).coerceAtLeast(0L)
                if (closed.get()) return@launch
                if (llmRes != null) {
                    applyLocalLlmResult(llmRes, normalized, cfg, sttMs = sttMs, llmMs = llmMs, turnStartMs = turnStartMs, uttDurationMs = uttDurationMs, turnNumber = turnNumber)
                } else {
                    safeLogI("[LLM_FALLBACK] Using rule-based PocoOfflineDialogManager for: $normalized (llmAttemptMs=$llmMs)")
                    evaluateRuleDialog(normalized, sttMs = sttMs, llmMs = llmMs, turnStartMs = turnStartMs, uttDurationMs = uttDurationMs)
                }
            }
        } else {
            evaluateRuleDialog(normalized, sttMs = sttMs, llmMs = 0L, turnStartMs = turnStartMs, uttDurationMs = uttDurationMs)
        }
    }

    private fun applyLocalLlmResult(
        res: PocoLocalLlmEngine.LlmTurnResult,
        callerText: String,
        cfg: SessionConfig,
        sttMs: Long,
        llmMs: Long,
        turnStartMs: Long,
        uttDurationMs: Long,
        turnNumber: Int
    ) {
        val hasSuggestions = res.suggestions.isNotEmpty()
        val summary = "${res.category.displayLabel}: ${callerText.take(120)}"
        emitCategoryTool(res.category, summary, keepSuggestions = hasSuggestions)
        if (res.scam) {
            emitScamTool("Local LLM detected scam indicators")
        }
        if (hasSuggestions) {
            _events.tryEmit(EngineEvent.SuggestedReplies(res.suggestions))
        }
        if (autoReplyEnabledProvider()) {
            val endAfter = shouldAllowAutoEndCall(res.category, res.scam, res.endCall, turnNumber)
            if (res.endCall && !endAfter) {
                safeLogI("[TURN1_GUARD] Suppressed auto end_call on turn=$turnNumber category=${res.category}")
            }
            val ttsLang = if (PocoReplyLanguagePolicy.containsTamilUnicode(res.reply)) {
                SpeechLanguage.TAMIL
            } else {
                SpeechLanguage.ENGLISH_IN
            }
            sendModelTurn(res.reply)
            emitSpokenReply(
                replyText = res.reply,
                language = ttsLang,
                endAfter = endAfter,
                endReason = if (res.scam) "Scam blocked by POCO Local LLM" else "POCO Local LLM screening complete",
                sttMs = sttMs,
                llmMs = llmMs,
                turnStartMs = turnStartMs,
                uttDurationMs = uttDurationMs,
                path = "LLM"
            )
        } else {
            safeLogI("[LLM_COPILOT] Auto-Reply OFF: sttMs=$sttMs llmMs=$llmMs totalMs=${(nowMs() - turnStartMs).coerceAtLeast(0L)} chips=${res.suggestions.size}")
        }
    }

    private fun evaluateRuleDialog(
        normalized: String,
        sttMs: Long,
        llmMs: Long,
        turnStartMs: Long,
        uttDurationMs: Long
    ) {
        val dm = dialog ?: return
        val decision = dm.onTranscript(normalized, isFinal = true, nowMs())
        emitRuleDecision(decision, dm, sttMs = sttMs, llmMs = llmMs, turnStartMs = turnStartMs, uttDurationMs = uttDurationMs)
    }

    private fun emitRuleDecision(
        decision: PocoOfflineDialogManager.Decision,
        dm: PocoOfflineDialogManager,
        sttMs: Long,
        llmMs: Long,
        turnStartMs: Long,
        uttDurationMs: Long
    ) {
        when (decision) {
            PocoOfflineDialogManager.Decision.ContinueListening,
            PocoOfflineDialogManager.Decision.PauseForScamCheck -> Unit

            is PocoOfflineDialogManager.Decision.PromptAndContinue -> {
                emitCategoryTool(decision.category, dm.buildSummary(), keepSuggestions = false)
                if (decision.isScamAlert) {
                    emitScamTool("Suspicious offline request detected")
                }
                if (autoReplyEnabledProvider()) {
                    emitSpokenReply(decision.replyText, decision.language, endAfter = false, endReason = "", sttMs = sttMs, llmMs = llmMs, turnStartMs = turnStartMs, uttDurationMs = uttDurationMs, path = "RULES")
                }
            }

            is PocoOfflineDialogManager.Decision.EnterMessageRecording -> {
                emitCategoryTool(decision.category, decision.summary, keepSuggestions = false)
                if (autoReplyEnabledProvider()) {
                    emitSpokenReply(decision.replyText, decision.language, endAfter = false, endReason = "", sttMs = sttMs, llmMs = llmMs, turnStartMs = turnStartMs, uttDurationMs = uttDurationMs, path = "RULES")
                }
            }

            is PocoOfflineDialogManager.Decision.ReplyAndEnd -> {
                emitCategoryTool(decision.category, decision.summary, keepSuggestions = false)
                if (decision.isScam) {
                    emitScamTool(decision.reason)
                }
                if (autoReplyEnabledProvider()) {
                    emitSpokenReply(decision.replyText, decision.language, endAfter = true, endReason = decision.reason, sttMs = sttMs, llmMs = llmMs, turnStartMs = turnStartMs, uttDurationMs = uttDurationMs, path = "RULES")
                }
            }
        }
    }

    private fun emitCategoryTool(
        category: CallCategory,
        summary: String,
        keepSuggestions: Boolean
    ) {
        _events.tryEmit(
            EngineEvent.ToolCall(
                callId = "offline-cat-${nowMs()}",
                name = "classify_call",
                args = JSONObject()
                    .put("category", category.wireValue)
                    .put("summary", summary)
                    .put("keep_suggestions", keepSuggestions)
            )
        )
    }

    private fun emitScamTool(reason: String) {
        _events.tryEmit(
            EngineEvent.ToolCall(
                callId = "offline-scam-${nowMs()}",
                name = "flag_scam",
                args = JSONObject().put("reason", reason)
            )
        )
    }

    private fun emitSpokenReply(
        replyText: String,
        language: SpeechLanguage,
        endAfter: Boolean,
        endReason: String,
        sttMs: Long = 0L,
        llmMs: Long = 0L,
        turnStartMs: Long = nowMs(),
        uttDurationMs: Long = 0L,
        path: String = "RULES"
    ) {
        if (replyText.isBlank() || !autoReplyEnabledProvider()) return
        _events.tryEmit(EngineEvent.JarvisTranscript(replyText, isFinal = true))
        scope.launch {
            val tTts0 = nowMs()
            val pcm = ttsSynthesizer(replyText, language)
            val ttsMs = (nowMs() - tTts0).coerceAtLeast(0L)
            val totalMs = (nowMs() - turnStartMs).coerceAtLeast(0L)
            safeLogI(
                "[TURN_TIMING] sttMs=$sttMs llmMs=$llmMs ttsMs=$ttsMs totalMs=$totalMs path=$path uttMs=$uttDurationMs chars=${replyText.length}"
            )
            if (!closed.get() && pcm != null && pcm.isNotEmpty() && autoReplyEnabledProvider()) {
                _events.tryEmit(EngineEvent.AudioOut(pcm))
                _events.tryEmit(EngineEvent.TurnComplete)
            }
            if (endAfter && !closed.get() && autoReplyEnabledProvider()) {
                _events.tryEmit(
                    EngineEvent.ToolCall(
                        callId = "offline-end-${nowMs()}",
                        name = "end_call",
                        args = JSONObject().put("reason", endReason.ifBlank { "Offline screening complete" })
                    )
                )
            }
        }
    }

    private fun safeLogI(message: String) {
        runCatching { Log.i(TAG, message) }
    }

    private fun safeLogE(message: String, t: Throwable? = null) {
        runCatching { Log.e(TAG, message, t) }
    }

    companion object {
        private const val TAG = "PocoOfflineBrainEngine"
        private const val MAX_HISTORY_LINES = 6
        private const val MAX_CONSECUTIVE_BLANK_FINALS = 2
        const val DEFAULT_POST_GREETING_COOLDOWN_MS = 500L

        fun shouldAllowAutoEndCall(
            category: CallCategory,
            scam: Boolean,
            requestedEndCall: Boolean,
            callerTurnCount: Int
        ): Boolean {
            if (!requestedEndCall) return false
            if (scam) return true
            return callerTurnCount > 1
        }
    }
}
