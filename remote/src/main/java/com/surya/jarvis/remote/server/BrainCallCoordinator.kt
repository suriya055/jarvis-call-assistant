package com.surya.jarvis.remote.server

import android.os.SystemClock
import android.util.Log
import com.surya.jarvis.remote.audio.PocoTtsSynthesizer
import com.surya.jarvis.remote.cloud.EngineEvent
import com.surya.jarvis.remote.cloud.LiveSpeechEngine
import com.surya.jarvis.remote.cloud.SessionConfig
import com.surya.jarvis.remote.cloud.SuggestedReplyGenerator
import com.surya.jarvis.remote.offline.PocoReplyLanguagePolicy
import com.surya.jarvis.shared.audio.AudioFrame
import com.surya.jarvis.shared.audio.AudioFrameCodec
import com.surya.jarvis.shared.audio.AudioStreamType
import com.surya.jarvis.shared.audio.PcmChunkFramer
import com.surya.jarvis.shared.model.BrainTranscriptSpeaker
import com.surya.jarvis.shared.model.CallCategory
import com.surya.jarvis.shared.model.GreetingMode
import com.surya.jarvis.shared.model.RemoteCommandType
import com.surya.jarvis.shared.model.SpeechLanguage
import com.surya.jarvis.shared.protocol.BridgeControlMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates live call sessions received from the Redmi telephony bridge against POCO's 100% local
 * AI Brain (Whisper-Tiny/Zipformer STT + Local GGUF LLM / rule fallback + POCO TTS), Push-to-Talk
 * mic relay, Copilot Auto-Reply gating, Suggested Reply Chips, and encrypted POCO call history.
 */
class BrainCallCoordinator(
    private val configProvider: () -> BrainSettingsSnapshot,
    private val serverSendControl: (BridgeControlMessage) -> Boolean,
    private val serverEnqueueAudio: (ByteArray) -> Boolean,
    private val serverClearAudio: () -> Unit,
    private val onCallLocksChanged: (active: Boolean) -> Unit,
    private val engineFactory: () -> LiveSpeechEngine,
    private val elapsedMsProvider: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClockMsProvider: () -> Long = { System.currentTimeMillis() },
    private val ttsSynthesizer: suspend (text: String, language: SpeechLanguage) -> ByteArray? = { _, _ -> null },
    private val monitorAudioSink: (pcm16kLe: ByteArray) -> Unit = {},
    private val monitorToggleCallback: (enabled: Boolean) -> Unit = {},
    private val chipRefresher: suspend (
        callerTranscript: String,
        recentContext: String,
        mode: GreetingMode,
        category: CallCategory,
        language: SpeechLanguage
    ) -> List<String> = { _, _, mode, category, lang ->
        SuggestedReplyGenerator.defaultChipsFor(category, mode, lang)
    },
    private val onCallHistoryRecorded: (RecordedCallSummary) -> Unit = {}
) : BrainWebSocketServer.Listener {

    data class BrainSettingsSnapshot(
        val ownerName: String,
        val language: SpeechLanguage,
        val greetingMode: GreetingMode,
        val customMissionText: String,
        val vadSilenceDurationMs: Int,
        val autoReplyEnabled: Boolean = true,
        val ttsOutputGain: Float = 1.00f
    )

    data class TranscriptEntry(
        val speaker: BrainTranscriptSpeaker,
        val text: String,
        val isFinal: Boolean
    )

    data class RecordedCallSummary(
        val timestampMs: Long,
        val callId: String,
        val callerDisplay: String,
        val callerNumberMasked: String,
        val engineUsed: String,
        val category: CallCategory,
        val scamFlagged: Boolean,
        val scamReason: String,
        val outcome: String,
        val summary: String,
        val durationSec: Long,
        val transcriptLines: List<String>
    )

    data class ActiveCallUi(
        val callId: String,
        val callerNumberMasked: String,
        val callerDisplay: String,
        val greetingMode: GreetingMode,
        val language: SpeechLanguage,
        val engineState: String,
        val activeEngineTag: String = "POCO_OFFLINE",
        val startedAtElapsedMs: Long = 0L,
        val category: CallCategory = CallCategory.UNKNOWN,
        val scamFlagged: Boolean = false,
        val scamReason: String = "",
        val summary: String = "",
        val transcripts: List<TranscriptEntry> = emptyList(),
        val suggestedReplies: List<String> = emptyList()
    )

    data class BrainUiState(
        val serverRunning: Boolean = false,
        val listenPort: Int = 0,
        val localIps: List<String> = emptyList(),
        val pairedClientName: String = "",
        val clientConnected: Boolean = false,
        val brainReady: Boolean = false,
        val offlineModelReady: Boolean = false,
        val offlineModelDetail: String = "Checking offline STT...",
        val llmReady: Boolean = false,
        val llmDetail: String = "LLM: Not installed — using rule-based fallback",
        val autoReplyEnabled: Boolean = true,
        val listenEnabled: Boolean = false,
        val pttActive: Boolean = false,
        val activePin: String? = null,
        val pinExpiresAtMs: Long = 0L,
        val statusMessage: String = "Stopped",
        val activeCall: ActiveCallUi? = null
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _uiState = MutableStateFlow(
        BrainUiState(
            autoReplyEnabled = configProvider().autoReplyEnabled
        )
    )
    val uiState: StateFlow<BrainUiState> = _uiState.asStateFlow()

    private val downlinkFramer = PcmChunkFramer()
    private val downlinkSeq = AtomicLong(0L)

    @Volatile
    private var activeEngine: LiveSpeechEngine? = null
    @Volatile
    private var pttFramesSentCount: Long = 0L
    @Volatile
    private var greetingSeededForCallId: String? = null

    private var activeEventJob: Job? = null
    private var ttsStreamJob: Job? = null
    private var pendingAutoHangupJob: Job? = null
    private var chipRefreshJob: Job? = null

    @Volatile
    private var lastTtsDurationMs: Long = 0L
    @Volatile
    private var lastTtsStartedAtMs: Long = 0L

    fun updateEnvironment(
        serverRunning: Boolean,
        port: Int,
        localIps: List<String>,
        pairedClientName: String,
        offlineModelReady: Boolean = _uiState.value.offlineModelReady,
        offlineModelDetail: String = _uiState.value.offlineModelDetail,
        llmReady: Boolean = _uiState.value.llmReady,
        llmDetail: String = _uiState.value.llmDetail,
        autoReplyEnabled: Boolean = _uiState.value.autoReplyEnabled,
        statusMessage: String? = null
    ) {
        _uiState.update { cur ->
            cur.copy(
                serverRunning = serverRunning,
                listenPort = port,
                localIps = localIps,
                pairedClientName = pairedClientName,
                brainReady = offlineModelReady,
                offlineModelReady = offlineModelReady,
                offlineModelDetail = offlineModelDetail,
                llmReady = llmReady,
                llmDetail = llmDetail,
                autoReplyEnabled = autoReplyEnabled,
                statusMessage = statusMessage ?: cur.statusMessage
            )
        }
    }

    fun setAutoReplyEnabled(enabled: Boolean) {
        val was = _uiState.value.autoReplyEnabled
        safeLogI("[COORD_CMD] setAutoReplyEnabled $was -> $enabled")
        _uiState.update { it.copy(autoReplyEnabled = enabled) }
        if (was && !enabled) {
            downlinkFramer.clear()
            serverClearAudio()
            activeEngine?.interrupt()
            _uiState.value.activeCall?.callId?.let { callId ->
                serverSendControl(BridgeControlMessage.BargeInInterrupt(callId))
            }
        }
    }

    fun setListenEnabled(enabled: Boolean) {
        safeLogI("[COORD_CMD] setListenEnabled -> $enabled")
        val pttNow = _uiState.value.pttActive
        monitorToggleCallback(enabled && !pttNow)
        _uiState.update { it.copy(listenEnabled = enabled) }
    }

    fun updatePinState(pin: String?, expiresAtMs: Long) {
        _uiState.update { it.copy(activePin = pin, pinExpiresAtMs = expiresAtMs) }
    }

    fun startPtt(): Boolean {
        val currentCall = _uiState.value.activeCall ?: run {
            safeLogI("[PTT] startPtt ignored: no activeCall")
            return false
        }
        if (_uiState.value.pttActive) return true
        safeLogI("[PTT] startPtt callId=${currentCall.callId}")
        pttFramesSentCount = 0L
        ttsStreamJob?.cancel()
        downlinkFramer.clear()
        serverClearAudio()
        activeEngine?.interrupt()
        monitorToggleCallback(false)
        _uiState.update { it.copy(pttActive = true) }
        serverSendControl(BridgeControlMessage.BargeInInterrupt(currentCall.callId))
        return true
    }

    fun sendPttAudioFrame(pcm640: ByteArray): Boolean {
        if (!_uiState.value.pttActive || _uiState.value.activeCall == null) return false
        val pkt = AudioFrameCodec.encode(
            AudioFrame(
                streamType = AudioStreamType.BRAIN_TO_CALLER,
                sequenceNumber = downlinkSeq.getAndIncrement(),
                timestampElapsedMs = elapsedMsProvider(),
                pcm16kLe = pcm640,
                endOfTurnHint = false
            )
        )
        val enqueued = serverEnqueueAudio(pkt)
        if (enqueued) pttFramesSentCount++
        return enqueued
    }

    fun stopPtt() {
        val wasPtt = _uiState.value.pttActive
        if (!wasPtt) return
        val currentCall = _uiState.value.activeCall
        safeLogI("[PTT] stopPtt callId=${currentCall?.callId} framesSent=$pttFramesSentCount")
        val endHintPkt = AudioFrameCodec.encode(
            AudioFrame(
                streamType = AudioStreamType.BRAIN_TO_CALLER,
                sequenceNumber = downlinkSeq.getAndIncrement(),
                timestampElapsedMs = elapsedMsProvider(),
                pcm16kLe = ByteArray(com.surya.jarvis.shared.protocol.ProtocolConstants.AUDIO_FRAME_PCM_BYTES),
                endOfTurnHint = true
            )
        )
        serverEnqueueAudio(endHintPkt)
        _uiState.update { it.copy(pttActive = false) }
        monitorToggleCallback(_uiState.value.listenEnabled)
        if (currentCall != null && pttFramesSentCount > 0L) {
            appendTranscript(currentCall.callId, BrainTranscriptSpeaker.JARVIS, "[Spoken live via PTT]", isFinal = true)
            activeEngine?.sendModelTurn("[OWNER_SPOKE_VIA_PTT]")
        }
        pttFramesSentCount = 0L
    }

    override fun onServerStarted(boundPort: Int) {
        _uiState.update {
            it.copy(
                serverRunning = true,
                listenPort = boundPort,
                statusMessage = "Listening on port $boundPort"
            )
        }
    }

    override fun onClientAuthenticated(clientId: String, clientName: String) {
        _uiState.update {
            it.copy(
                clientConnected = true,
                pairedClientName = clientName,
                activePin = null,
                pinExpiresAtMs = 0L,
                statusMessage = "Connected: $clientName"
            )
        }
    }

    override fun onClientDisconnected(clientId: String, reason: String) {
        endActiveCallSession("Bridge disconnected: $reason", notifyBridge = false)
        _uiState.update {
            it.copy(
                clientConnected = false,
                statusMessage = "Redmi offline ($reason)"
            )
        }
    }

    override fun onServerError(error: String) {
        _uiState.update { it.copy(statusMessage = "Server error: $error") }
    }

    override fun onControlMessage(clientId: String, msg: BridgeControlMessage) {
        when (msg) {
            is BridgeControlMessage.CallStart -> handleCallStart(msg)
            is BridgeControlMessage.GreetingPlayed -> handleGreetingPlayed(msg)
            is BridgeControlMessage.CallEnd -> endActiveCallSession(msg.reason.ifBlank { "Ended by Redmi" }, notifyBridge = false)
            is BridgeControlMessage.BargeInInterrupt -> {
                safeLogI("[COORD_RX] BARGE_IN_INTERRUPT callId=${msg.callId}")
                if (_uiState.value.pttActive) return
                ttsStreamJob?.cancel()
                downlinkFramer.clear()
                serverClearAudio()
                activeEngine?.interrupt()
            }
            is BridgeControlMessage.RemoteCommand -> {
                if (msg.command == RemoteCommandType.SAY_TEXT && msg.argText.isNotBlank()) {
                    activeEngine?.sendModelTurn(msg.argText)
                }
            }
            is BridgeControlMessage.TranscriptUpdate -> {
                if (msg.speaker == BrainTranscriptSpeaker.CALLER && msg.text.isNotBlank()) {
                    appendTranscript(msg.callId, BrainTranscriptSpeaker.CALLER, msg.text, msg.isFinal)
                    if (msg.isFinal) {
                        scheduleSuggestedReplyRefresh(msg.callId, msg.text)
                    }
                    activeEngine?.sendText(msg.text)
                }
            }
            else -> Unit
        }
    }

    override fun onAudioFrame(clientId: String, frame: AudioFrame) {
        val currentCall = _uiState.value.activeCall ?: return
        if (frame.streamType == AudioStreamType.CALLER_TO_BRAIN) {
            if (_uiState.value.listenEnabled && !_uiState.value.pttActive) {
                monitorAudioSink(frame.pcm16kLe)
            }
            if (currentCall.engineState == "ACTIVE") {
                activeEngine?.sendAudio(frame.pcm16kLe, frame.pcm16kLe.size)
            }
        }
    }

    private fun handleGreetingPlayed(msg: BridgeControlMessage.GreetingPlayed) {
        val current = _uiState.value.activeCall ?: return
        if (current.callId != msg.callId) return
        safeLogI("[COORD_RX] GREETING_PLAYED callId=${msg.callId} played=${msg.played}")
        if (msg.played) {
            if (greetingSeededForCallId == msg.callId) return
            greetingSeededForCallId = msg.callId
            if (msg.greetingText.isNotBlank()) {
                appendTranscript(msg.callId, BrainTranscriptSpeaker.JARVIS, msg.greetingText, isFinal = true)
                activeEngine?.sendModelTurn(msg.greetingText)
            }
        } else if (_uiState.value.autoReplyEnabled && !_uiState.value.pttActive) {
            activeEngine?.sendText("[CALL_CONNECTED] Local greeting failed; greet the caller concisely now.")
        }
    }

    private fun handleCallStart(start: BridgeControlMessage.CallStart) {
        endActiveCallSession("Superseded by new call", notifyBridge = false)

        val settings = configProvider()
        val engineTag = if (_uiState.value.llmReady) "POCO_LLM" else "POCO_OFFLINE"
        safeLogI(
            "[CALL_START] callId=${start.callId} caller=${start.callerDisplay} " +
                "engine=$engineTag sttReady=${_uiState.value.offlineModelReady} llmReady=${_uiState.value.llmReady} " +
                "autoReply=${_uiState.value.autoReplyEnabled}"
        )

        onCallLocksChanged(true)
        greetingSeededForCallId = null
        downlinkSeq.set(0L)
        downlinkFramer.clear()
        serverClearAudio()

        val replyLanguage = PocoReplyLanguagePolicy.resolveReplyLanguage(settings.language)
        val sttLanguageHint = if (settings.language != SpeechLanguage.AUTO) {
            settings.language
        } else {
            start.language
        }
        val initialChips = SuggestedReplyGenerator.defaultChipsFor(
            CallCategory.UNKNOWN,
            start.greetingMode,
            replyLanguage
        )
        val initialCall = ActiveCallUi(
            callId = start.callId,
            callerNumberMasked = start.callerNumberMasked,
            callerDisplay = start.callerDisplay.ifBlank { "Unknown" },
            greetingMode = start.greetingMode,
            language = replyLanguage,
            engineState = "CONNECTING",
            activeEngineTag = engineTag,
            startedAtElapsedMs = elapsedMsProvider(),
            suggestedReplies = initialChips
        )
        _uiState.update {
            it.copy(
                activeCall = initialCall,
                statusMessage = "Starting POCO Local Brain for ${initialCall.callerDisplay}"
            )
        }

        val sessionConfig = SessionConfig(
            ownerName = settings.ownerName,
            language = replyLanguage,
            greetingMode = start.greetingMode,
            customMissionText = start.customMissionText.ifBlank { settings.customMissionText },
            endSilenceMs = settings.vadSilenceDurationMs,
            sttLanguageHint = sttLanguageHint
        )
        val engine = engineFactory()
        activeEventJob?.cancel()
        activeEngine = engine
        activeEventJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            engine.events.collect { ev ->
                handleEngineEvent(start.callId, engineTag, ev)
            }
        }
        engine.connect(sessionConfig)
    }

    private fun handleEngineEvent(callId: String, engineTag: String, ev: EngineEvent) {
        val current = _uiState.value.activeCall ?: return
        if (current.callId != callId) return
        val autoReply = _uiState.value.autoReplyEnabled
        val pttNow = _uiState.value.pttActive

        when (ev) {
            EngineEvent.Connected -> {
                safeLogI("[ENGINE_CONNECTED] callId=$callId engine=$engineTag")
                _uiState.update { st ->
                    val c = st.activeCall ?: return@update st
                    if (c.callId != callId) return@update st
                    st.copy(
                        activeCall = c.copy(engineState = "ACTIVE", activeEngineTag = engineTag),
                        statusMessage = "Local screening active · $engineTag (${c.callerDisplay})"
                    )
                }
                serverSendControl(
                    BridgeControlMessage.BrainReady(
                        callId = callId,
                        engine = engineTag
                    )
                )
            }
            is EngineEvent.AudioOut -> {
                if (!autoReply || pttNow) return
                streamPcmBytesAsync(callId, ev.pcm16k, label = "AUTO_REPLY")
            }
            is EngineEvent.CallerTranscript -> {
                appendTranscript(callId, BrainTranscriptSpeaker.CALLER, ev.text, ev.isFinal)
                serverSendControl(
                    BridgeControlMessage.TranscriptUpdate(
                        callId = callId,
                        speaker = BrainTranscriptSpeaker.CALLER,
                        text = ev.text,
                        isFinal = ev.isFinal
                    )
                )
                if (ev.isFinal && !_uiState.value.llmReady) {
                    scheduleSuggestedReplyRefresh(callId, ev.text)
                }
            }
            is EngineEvent.SuggestedReplies -> {
                if (ev.suggestions.isNotEmpty()) {
                    chipRefreshJob?.cancel()
                    _uiState.update { st ->
                        val c = st.activeCall ?: return@update st
                        if (c.callId != callId) return@update st
                        st.copy(activeCall = c.copy(suggestedReplies = ev.suggestions))
                    }
                }
            }
            is EngineEvent.JarvisTranscript -> {
                if (!autoReply || pttNow) return
                appendTranscript(callId, BrainTranscriptSpeaker.JARVIS, ev.text, ev.isFinal)
                serverSendControl(
                    BridgeControlMessage.TranscriptUpdate(
                        callId = callId,
                        speaker = BrainTranscriptSpeaker.JARVIS,
                        text = ev.text,
                        isFinal = ev.isFinal
                    )
                )
            }
            is EngineEvent.ToolCall -> handleEngineToolCall(callId, ev, autoReply && !pttNow)
            EngineEvent.Interrupted -> {
                if (!autoReply || pttNow) return
                downlinkFramer.clear()
                serverClearAudio()
                serverSendControl(BridgeControlMessage.BargeInInterrupt(callId))
            }
            EngineEvent.TurnComplete -> {
                if (!autoReply || pttNow) return
                if (ttsStreamJob?.isActive != true) {
                    downlinkFramer.flushPadded()?.let { tail ->
                        val packet = AudioFrameCodec.encode(
                            AudioFrame(
                                streamType = AudioStreamType.BRAIN_TO_CALLER,
                                sequenceNumber = downlinkSeq.getAndIncrement(),
                                timestampElapsedMs = elapsedMsProvider(),
                                pcm16kLe = tail,
                                endOfTurnHint = true
                            )
                        )
                        serverEnqueueAudio(packet)
                    }
                }
            }
            is EngineEvent.Error -> {
                serverSendControl(
                    BridgeControlMessage.BrainFailed(
                        callId = callId,
                        reason = "POCO_OFFLINE_ERROR",
                        detail = ev.message
                    )
                )
                endActiveCallSession("$engineTag error: ${ev.message}", notifyBridge = false)
            }
            is EngineEvent.Closed -> {
                endActiveCallSession("$engineTag closed: ${ev.reason}", notifyBridge = false)
            }
        }
    }

    private fun handleEngineToolCall(callId: String, ev: EngineEvent.ToolCall, allowAutoEnd: Boolean) {
        when (ev.name) {
            "classify_call" -> {
                val category = CallCategory.fromWire(ev.args.optString("category", "unknown"))
                val summary = ev.args.optString("summary", "")
                val keepSuggestions = ev.args.optBoolean("keep_suggestions", false)
                val lang = _uiState.value.activeCall?.language ?: SpeechLanguage.AUTO
                val mode = _uiState.value.activeCall?.greetingMode ?: GreetingMode.DEFAULT
                _uiState.update { st ->
                    val c = st.activeCall ?: return@update st
                    st.copy(
                        activeCall = c.copy(
                            category = category,
                            summary = summary,
                            suggestedReplies = if (keepSuggestions && c.suggestedReplies.isNotEmpty()) {
                                c.suggestedReplies
                            } else {
                                SuggestedReplyGenerator.defaultChipsFor(category, mode, lang)
                            }
                        )
                    )
                }
                serverSendControl(
                    BridgeControlMessage.ScreeningStateUpdate(
                        callId = callId,
                        category = category,
                        scamFlagged = _uiState.value.activeCall?.scamFlagged == true,
                        scamReason = _uiState.value.activeCall?.scamReason.orEmpty(),
                        summary = summary
                    )
                )
                activeEngine?.sendToolResponse(ev.callId, ev.name, JSONObject().put("ok", true))
            }
            "flag_scam" -> {
                val reason = ev.args.optString("reason", "Suspicious financial/OTP request")
                val lang = _uiState.value.activeCall?.language ?: SpeechLanguage.AUTO
                val mode = _uiState.value.activeCall?.greetingMode ?: GreetingMode.DEFAULT
                _uiState.update { st ->
                    val c = st.activeCall ?: return@update st
                    st.copy(
                        activeCall = c.copy(
                            category = CallCategory.SCAM,
                            scamFlagged = true,
                            scamReason = reason,
                            suggestedReplies = SuggestedReplyGenerator.defaultChipsFor(CallCategory.SCAM, mode, lang)
                        )
                    )
                }
                serverSendControl(
                    BridgeControlMessage.ScreeningStateUpdate(
                        callId = callId,
                        category = CallCategory.SCAM,
                        scamFlagged = true,
                        scamReason = reason
                    )
                )
                activeEngine?.sendToolResponse(ev.callId, ev.name, JSONObject().put("flagged", true))
            }
            "end_call" -> {
                activeEngine?.sendToolResponse(ev.callId, ev.name, JSONObject().put("ended", allowAutoEnd))
                if (!allowAutoEnd) {
                    safeLogI("[COPILOT_GATE] Suppressed autonomous AI end_call")
                    return
                }
                val reason = ev.args.optString("reason", "Screening finished")
                pendingAutoHangupJob?.cancel()
                val streamJob = ttsStreamJob
                val ttsDurMs = lastTtsDurationMs
                val ttsStartMs = lastTtsStartedAtMs
                pendingAutoHangupJob = scope.launch {
                    runCatching { streamJob?.join() }
                    val elapsed = (elapsedMsProvider() - ttsStartMs).coerceAtLeast(0L)
                    val remainingPlaybackMs = (ttsDurMs - elapsed).coerceAtLeast(0L)
                    val drainTailMs = if (ttsDurMs > 0L) {
                        (remainingPlaybackMs + 600L).coerceIn(600L, 6_000L)
                    } else {
                        0L
                    }
                    if (drainTailMs > 0L) {
                        safeLogI("[AUTO_HANGUP_WAIT] Waiting ${drainTailMs}ms for Redmi playback drain (ttsDurMs=$ttsDurMs) callId=$callId")
                        delay(drainTailMs)
                    }
                    val active = _uiState.value
                    if (active.activeCall?.callId != callId || !active.autoReplyEnabled || active.pttActive) {
                        safeLogI("[AUTO_HANGUP_WAIT] Cancelled before HANG_UP callId=$callId")
                        return@launch
                    }
                    serverSendControl(
                        BridgeControlMessage.RemoteCommand(
                            callId = callId,
                            command = RemoteCommandType.HANG_UP,
                            argText = reason
                        )
                    )
                }
            }
            else -> {
                activeEngine?.sendToolResponse(ev.callId, ev.name, JSONObject().put("ok", true))
            }
        }
    }

    private fun scheduleSuggestedReplyRefresh(callId: String, latestCallerText: String) {
        val currentCall = _uiState.value.activeCall ?: return
        val recentCtx = currentCall.transcripts.takeLast(6).joinToString(" | ") { "${it.speaker.name}: ${it.text}" }
        chipRefreshJob?.cancel()
        chipRefreshJob = scope.launch {
            val refreshed = chipRefresher(
                latestCallerText,
                recentCtx,
                currentCall.greetingMode,
                currentCall.category,
                currentCall.language
            )
            if (refreshed.isNotEmpty()) {
                _uiState.update { st ->
                    val c = st.activeCall ?: return@update st
                    if (c.callId != callId) return@update st
                    st.copy(activeCall = c.copy(suggestedReplies = refreshed))
                }
            }
        }
    }

    private fun streamPcmBytesAsync(callId: String, pcm16k: ByteArray, label: String) {
        pendingAutoHangupJob?.cancel()
        pendingAutoHangupJob = null
        ttsStreamJob?.cancel()
        downlinkFramer.clear()
        lastTtsDurationMs = (pcm16k.size / 32L).coerceAtLeast(0L)
        lastTtsStartedAtMs = elapsedMsProvider()
        ttsStreamJob = scope.launch {
            enqueuePacedPcmFrames(callId, pcm16k, label)
        }
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.enqueuePacedPcmFrames(
        callId: String,
        pcm16k: ByteArray,
        label: String
    ) {
        val gain = PocoTtsSynthesizer.clampOutputGain(configProvider().ttsOutputGain)
        val scaledPcm = PocoTtsSynthesizer.applyPcm16Gain(pcm16k, gain)
        val framer = PcmChunkFramer()
        val frames = framer.push(scaledPcm).toMutableList()
        framer.flushPadded()?.let { frames.add(it) }
        if (frames.isEmpty()) return
        safeLogI("[TTS_STREAM] Streaming ${frames.size} 20ms frames (${scaledPcm.size}B, gain=${"%.2f".format(gain)}) for $label callId=$callId")
        for (idx in frames.indices) {
            if (!isActive || _uiState.value.activeCall?.callId != callId) return
            val isLast = idx == frames.lastIndex
            val pkt = AudioFrameCodec.encode(
                AudioFrame(
                    streamType = AudioStreamType.BRAIN_TO_CALLER,
                    sequenceNumber = downlinkSeq.getAndIncrement(),
                    timestampElapsedMs = elapsedMsProvider(),
                    pcm16kLe = frames[idx],
                    endOfTurnHint = isLast
                )
            )
            serverEnqueueAudio(pkt)
            if (idx >= 4 && !isLast) {
                delay(18L)
            }
        }
    }

    fun sendRemoteHangUp(): Boolean {
        val callId = _uiState.value.activeCall?.callId ?: run {
            safeLogI("[COORD_CMD] HANG_UP ignored: no activeCall")
            return false
        }
        safeLogI("[COORD_CMD] HANG_UP callId=$callId")
        stopPtt()
        pendingAutoHangupJob?.cancel()
        pendingAutoHangupJob = null
        ttsStreamJob?.cancel()
        downlinkFramer.clear()
        serverClearAudio()
        val sent = serverSendControl(
            BridgeControlMessage.RemoteCommand(
                callId = callId,
                command = RemoteCommandType.HANG_UP,
                argText = "Hung up from POCO controller"
            )
        )
        scope.launch {
            delay(180L)
            endActiveCallSession("Remote hangup requested", notifyBridge = false)
        }
        return sent
    }

    fun sendSilenceJarvis(): Boolean {
        val callId = _uiState.value.activeCall?.callId ?: run {
            safeLogI("[COORD_CMD] SILENCE_JARVIS ignored: no activeCall")
            return false
        }
        safeLogI("[COORD_CMD] SILENCE_JARVIS callId=$callId")
        stopPtt()
        pendingAutoHangupJob?.cancel()
        pendingAutoHangupJob = null
        ttsStreamJob?.cancel()
        downlinkFramer.clear()
        serverClearAudio()
        activeEngine?.interrupt()
        return serverSendControl(
            BridgeControlMessage.RemoteCommand(
                callId = callId,
                command = RemoteCommandType.SILENCE_JARVIS
            )
        )
    }

    fun sendQuickReply(text: String): Boolean {
        val clean = text.trim()
        val currentCall = _uiState.value.activeCall ?: run {
            safeLogI("[COORD_CMD] SAY_TEXT ignored: no activeCall")
            return false
        }
        val callId = currentCall.callId
        if (clean.isEmpty()) return false

        safeLogI("[COORD_CMD] SAY_TEXT callId=$callId chars=${clean.length}")
        stopPtt()
        ttsStreamJob?.cancel()
        downlinkFramer.clear()
        serverClearAudio()
        activeEngine?.interrupt()
        serverSendControl(BridgeControlMessage.BargeInInterrupt(callId))

        appendTranscript(callId, BrainTranscriptSpeaker.JARVIS, clean, isFinal = true)
        serverSendControl(
            BridgeControlMessage.TranscriptUpdate(
                callId = callId,
                speaker = BrainTranscriptSpeaker.JARVIS,
                text = clean,
                isFinal = true
            )
        )
        activeEngine?.sendModelTurn(clean)

        ttsStreamJob = scope.launch {
            val synthesizedPcm = ttsSynthesizer(clean, currentCall.language)
            if (!isActive || _uiState.value.activeCall?.callId != callId) return@launch
            if (synthesizedPcm != null && synthesizedPcm.isNotEmpty()) {
                enqueuePacedPcmFrames(callId, synthesizedPcm, label = "SAY_TEXT")
            } else {
                safeLogI("[TTS_STREAM] Local POCO TTS returned empty for SAY_TEXT")
            }
        }
        return true
    }

    fun sendSwitchMode(mode: GreetingMode): Boolean {
        val currentCall = _uiState.value.activeCall ?: run {
            safeLogI("[COORD_CMD] SWITCH_MODE ignored: no activeCall")
            return false
        }
        val callId = currentCall.callId
        safeLogI("[COORD_CMD] SWITCH_MODE callId=$callId mode=${mode.name}")
        _uiState.update { st ->
            val c = st.activeCall ?: return@update st
            st.copy(
                activeCall = c.copy(
                    greetingMode = mode,
                    suggestedReplies = SuggestedReplyGenerator.defaultChipsFor(c.category, mode, c.language)
                )
            )
        }
        val sent = serverSendControl(
            BridgeControlMessage.RemoteCommand(
                callId = callId,
                command = RemoteCommandType.SWITCH_MODE,
                greetingMode = mode
            )
        )
        activeEngine?.sendModelTurn("System note: Owner switched screening mode to ${mode.label}. Apply ${mode.label} rules going forward.")
        return sent
    }

    private fun appendTranscript(callId: String, speaker: BrainTranscriptSpeaker, text: String, isFinal: Boolean) {
        if (text.isBlank()) return
        _uiState.update { st ->
            val c = st.activeCall ?: return@update st
            if (c.callId != callId) return@update st
            val updated = c.transcripts.toMutableList()
            val lastIdx = updated.lastIndex
            if (lastIdx >= 0 && updated[lastIdx].speaker == speaker && !updated[lastIdx].isFinal) {
                updated[lastIdx] = TranscriptEntry(speaker, text.trim(), isFinal)
            } else {
                updated += TranscriptEntry(speaker, text.trim(), isFinal)
            }
            st.copy(activeCall = c.copy(transcripts = updated.takeLast(60)))
        }
    }

    fun endActiveCallSession(reason: String, notifyBridge: Boolean = false) {
        stopPtt()
        val current = _uiState.value.activeCall
        ttsStreamJob?.cancel()
        pendingAutoHangupJob?.cancel()
        pendingAutoHangupJob = null
        lastTtsDurationMs = 0L
        ttsStreamJob = null
        chipRefreshJob?.cancel()
        chipRefreshJob = null
        activeEventJob?.cancel()
        activeEventJob = null
        activeEngine?.close(reason)
        activeEngine = null
        downlinkFramer.clear()
        serverClearAudio()
        onCallLocksChanged(false)
        if (notifyBridge && current != null) {
            serverSendControl(BridgeControlMessage.CallEnd(current.callId, reason))
        }
        if (current != null) {
            val durationSec = ((elapsedMsProvider() - current.startedAtElapsedMs).coerceAtLeast(0L)) / 1_000L
            val transcriptLines = current.transcripts.map { entry ->
                val who = if (entry.speaker == BrainTranscriptSpeaker.CALLER) "Caller" else "Jarvis"
                "$who: ${entry.text}"
            }
            runCatching {
                onCallHistoryRecorded(
                    RecordedCallSummary(
                        timestampMs = wallClockMsProvider(),
                        callId = current.callId,
                        callerDisplay = current.callerDisplay,
                        callerNumberMasked = current.callerNumberMasked,
                        engineUsed = current.activeEngineTag,
                        category = current.category,
                        scamFlagged = current.scamFlagged,
                        scamReason = current.scamReason,
                        outcome = reason,
                        summary = current.summary,
                        durationSec = durationSec,
                        transcriptLines = transcriptLines
                    )
                )
            }
            _uiState.update {
                it.copy(
                    activeCall = null,
                    pttActive = false,
                    statusMessage = if (it.clientConnected) "Connected: ${it.pairedClientName}" else reason
                )
            }
        }
    }

    private fun safeLogI(msg: String) {
        runCatching { Log.i("BrainCallCoordinator", msg) }
    }
}
