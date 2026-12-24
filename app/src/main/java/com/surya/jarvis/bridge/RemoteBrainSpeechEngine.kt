package com.surya.jarvis.bridge

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.surya.jarvis.cloud.AudioSendStats
import com.surya.jarvis.cloud.EngineEvent
import com.surya.jarvis.cloud.LiveSpeechEngine
import com.surya.jarvis.cloud.SessionConfig
import com.surya.jarvis.shared.audio.AudioFrame
import com.surya.jarvis.shared.audio.AudioFrameCodec
import com.surya.jarvis.shared.audio.AudioStreamType
import com.surya.jarvis.shared.audio.BoundedAudioFrameQueue
import com.surya.jarvis.shared.audio.PcmChunkFramer
import com.surya.jarvis.shared.model.BrainTranscriptSpeaker
import com.surya.jarvis.shared.model.RemoteCommandType
import com.surya.jarvis.shared.protocol.BridgeControlMessage
import com.surya.jarvis.shared.protocol.ProtocolConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * LiveSpeechEngine implementation running on the Redmi 7A bridge that delegates screening
 * intelligence over LAN WebSocket to the POCO Brain Server.
 */
class RemoteBrainSpeechEngine(
    private val context: Context,
    private val client: PersistentBridgeClient = JarvisBridgeRuntime.client(context),
    private val callerNumberMasked: String = "",
    private val callerDisplay: String = "Unknown",
    private val coldConnectTimeoutMs: Long = ProtocolConstants.COLD_CONNECT_TIMEOUT_MS,
    private val brainReadyTimeoutMs: Long = ProtocolConstants.BRAIN_READY_TIMEOUT_MS,
    private val connectRetryBudgetMs: Long = coldConnectTimeoutMs,
    private val retryBackoffMs: Long = 250L
) : LiveSpeechEngine {

    override val isCloudEngine: Boolean = true

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 64)
    override val events: Flow<EngineEvent> = _events.asSharedFlow()

    private val callId: String = "call-${UUID.randomUUID()}"
    private val active = AtomicBoolean(false)
    private val brainReady = AtomicBoolean(false)
    private val connectingPhase = AtomicBoolean(false)
    private val uplinkSeq = AtomicLong(0L)
    private val lastFrameSentMs = AtomicLong(0L)
    private val sendFailures = AtomicLong(0L)
    private val pcmFramer = PcmChunkFramer()
    private val recentCallerAudio = BoundedAudioFrameQueue<ByteArray>(ProtocolConstants.AUDIO_QUEUE_CAPACITY_FRAMES)

    private var eventCollectorJob: Job? = null
    private var connectJob: Job? = null

    override fun connect(config: SessionConfig) {
        if (!active.compareAndSet(false, true)) return
        brainReady.set(false)
        connectingPhase.set(true)
        uplinkSeq.set(0L)
        pcmFramer.clear()
        recentCallerAudio.clear()
        client.acquireCallLocks()

        connectJob = scope.launch {
            try {
                startBridgeCollection()
                val authRes = connectWithRetry()
                connectingPhase.set(false)
                if (authRes.isFailure) {
                    val msg = authRes.exceptionOrNull()?.message ?: "POCO Brain unreachable"
                    failSession(msg)
                    return@launch
                }

                val startSent = client.sendControl(
                    BridgeControlMessage.CallStart(
                        callId = callId,
                        callerNumberMasked = callerNumberMasked,
                        callerDisplay = callerDisplay,
                        greetingMode = config.greetingMode,
                        language = config.language,
                        customMissionText = config.customMissionText,
                        preRenderedGreetingPlayed = false
                    )
                )
                Log.i(TAG, "[ENGINE_TX] CALL_START sent=$startSent callId=$callId mode=${config.greetingMode} lang=${config.language}")
                if (!startSent) {
                    failSession("Failed to send CALL_START to POCO")
                    return@launch
                }

                val readyOk = awaitBrainReady(brainReadyTimeoutMs)
                if (!readyOk && active.get()) {
                    failSession("POCO Brain timed out waiting for BRAIN_READY (${brainReadyTimeoutMs}ms)")
                }
            } finally {
                connectingPhase.set(false)
            }
        }
    }

    private suspend fun connectWithRetry(): Result<BridgeControlMessage.AuthOk> {
        val budgetMs = connectRetryBudgetMs.coerceAtLeast(coldConnectTimeoutMs).coerceAtLeast(200L)
        val deadline = SystemClock.elapsedRealtime() + budgetMs
        var lastResult: Result<BridgeControlMessage.AuthOk> = Result.failure(IllegalStateException("POCO Brain unreachable"))
        var attempt = 0
        while (active.get()) {
            attempt++
            val remainingMs = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            if (attempt > 1 && remainingMs <= 0L) break
            val sliceTimeoutMs = minOf(coldConnectTimeoutMs, maxOf(remainingMs, 250L))
            val res = client.ensureConnected(timeoutMs = sliceTimeoutMs)
            if (res.isSuccess) return res
            lastResult = res
            val errMsg = res.exceptionOrNull()?.message.orEmpty()
            if (!isTransientConnectFailure(errMsg)) return res
            val afterAttemptRemaining = deadline - SystemClock.elapsedRealtime()
            if (afterAttemptRemaining <= 40L) break
            val sleepMs = minOf(retryBackoffMs, afterAttemptRemaining)
            Log.i(TAG, "Transient POCO connect failure (attempt=$attempt, retrying in ${sleepMs}ms): $errMsg")
            kotlinx.coroutines.delay(sleepMs)
        }
        return lastResult
    }

    private fun startBridgeCollection() {
        eventCollectorJob?.cancel()
        eventCollectorJob = scope.launch {
            client.events.collect { ev ->
                if (!active.get()) return@collect
                when (ev) {
                    is PersistentBridgeClient.BridgeEvent.Audio -> {
                        if (ev.frame.streamType == AudioStreamType.BRAIN_TO_CALLER) {
                            _events.tryEmit(EngineEvent.AudioOut(ev.frame.pcm16kLe, ProtocolConstants.SAMPLE_RATE_HZ))
                        }
                    }
                    is PersistentBridgeClient.BridgeEvent.Control -> handleControl(ev.message)
                    is PersistentBridgeClient.BridgeEvent.Disconnected -> {
                        if (!connectingPhase.get()) {
                            failSession("POCO link lost: ${ev.reason}")
                        }
                    }
                    is PersistentBridgeClient.BridgeEvent.Authenticated -> Unit
                }
            }
        }
    }

    private suspend fun awaitBrainReady(timeoutMs: Long): Boolean {
        val started = SystemClock.elapsedRealtime()
        while (active.get() && !brainReady.get()) {
            if (SystemClock.elapsedRealtime() - started >= timeoutMs) return false
            kotlinx.coroutines.delay(25L)
        }
        return brainReady.get()
    }

    private fun handleControl(msg: BridgeControlMessage) {
        when (msg) {
            is BridgeControlMessage.BrainReady -> {
                if (msg.callId != callId) return
                Log.i(TAG, "BRAIN_READY received for callId=$callId engine=${msg.engine}")
                if (brainReady.compareAndSet(false, true)) {
                    _events.tryEmit(EngineEvent.Connected)
                }
            }
            is BridgeControlMessage.BrainFailed -> {
                if (msg.callId != callId) return
                Log.w(TAG, "BRAIN_FAILED callId=$callId reason=${msg.reason} detail=${msg.detail}")
                failSession("POCO Brain failed (${msg.reason}): ${msg.detail}".trim())
            }
            is BridgeControlMessage.CallEnd -> {
                if (msg.callId != callId) return
                _events.tryEmit(EngineEvent.Closed(msg.reason.ifBlank { "Ended by POCO" }))
            }
            is BridgeControlMessage.BargeInInterrupt -> {
                if (msg.callId != callId) return
                Log.i(TAG, "[ENGINE_EMIT] Interrupted callId=$callId")
                _events.tryEmit(EngineEvent.Interrupted)
            }
            is BridgeControlMessage.TranscriptUpdate -> {
                if (msg.callId != callId) return
                Log.i(TAG, "[ENGINE_EMIT] Transcript speaker=${msg.speaker} final=${msg.isFinal}")
                val event = when (msg.speaker) {
                    BrainTranscriptSpeaker.CALLER -> EngineEvent.CallerTranscript(msg.text, msg.isFinal)
                    BrainTranscriptSpeaker.JARVIS -> EngineEvent.JarvisTranscript(msg.text, msg.isFinal)
                }
                _events.tryEmit(event)
            }
            is BridgeControlMessage.ScreeningStateUpdate -> {
                if (msg.callId != callId) return
                if (msg.scamFlagged) {
                    _events.tryEmit(
                        EngineEvent.ToolCall(
                            callId = "remote-scam-${SystemClock.elapsedRealtime()}",
                            name = "flag_scam",
                            args = JSONObject()
                                .put("reason", msg.scamReason)
                                .put("category", msg.category.wireValue)
                        )
                    )
                } else {
                    _events.tryEmit(
                        EngineEvent.ToolCall(
                            callId = "remote-state-${SystemClock.elapsedRealtime()}",
                            name = "classify_call",
                            args = JSONObject()
                                .put("category", msg.category.wireValue)
                                .put("summary", msg.summary)
                        )
                    )
                }
            }
            is BridgeControlMessage.RemoteCommand -> {
                if (msg.callId != callId) return
                Log.i(TAG, "REMOTE_COMMAND received command=${msg.command} callId=$callId")
                when (msg.command) {
                    RemoteCommandType.HANG_UP -> _events.tryEmit(
                        EngineEvent.ToolCall(
                            callId = "remote-hangup-${SystemClock.elapsedRealtime()}",
                            name = "end_call",
                            args = JSONObject()
                                .put("reason", msg.argText.ifBlank { "POCO remote hangup" })
                                .put("immediate", true)
                        )
                    )
                    RemoteCommandType.FLAG_SCAM -> _events.tryEmit(
                        EngineEvent.ToolCall(
                            callId = "remote-flag-scam-${SystemClock.elapsedRealtime()}",
                            name = "flag_scam",
                            args = JSONObject().put("reason", msg.argText.ifBlank { "Flagged from POCO remote" })
                        )
                    )
                    RemoteCommandType.SILENCE_JARVIS -> _events.tryEmit(EngineEvent.Interrupted)
                    RemoteCommandType.SWITCH_MODE -> _events.tryEmit(
                        EngineEvent.ToolCall(
                            callId = "remote-switch-${SystemClock.elapsedRealtime()}",
                            name = "switch_mode",
                            args = JSONObject().put("greetingMode", msg.greetingMode?.name.orEmpty())
                        )
                    )
                    RemoteCommandType.SAY_TEXT -> Unit
                }
            }
            else -> Unit
        }
    }

    private fun failSession(reason: String) {
        if (!active.get()) return
        Log.w(TAG, reason)
        _events.tryEmit(EngineEvent.Error(reason))
    }

    override fun recordCallerAudioFrame(pcm16k: ByteArray, length: Int) {
        if (length <= 0) return
        val slice = pcm16k.copyOfRange(0, minOf(length, pcm16k.size))
        recentCallerAudio.enqueue(slice)
    }

    override fun replayBufferedCallerAudio() {
        while (true) {
            val chunk = recentCallerAudio.poll() ?: break
            sendAudio(chunk, chunk.size)
        }
    }

    fun notifyGreetingPlayed(played: Boolean, greetingText: String) {
        if (!active.get()) return
        val sent = client.sendControl(
            BridgeControlMessage.GreetingPlayed(
                callId = callId,
                played = played,
                greetingText = greetingText
            )
        )
        Log.i(TAG, "[ENGINE_TX] GREETING_PLAYED played=$played sent=$sent callId=$callId")
    }

    override fun sendModelTurn(text: String) {
        if (!active.get() || text.isBlank()) return
        // Seed silent model context when pre-rendered greeting played without triggering TTS
        client.sendControl(
            BridgeControlMessage.GreetingPlayed(
                callId = callId,
                played = true,
                greetingText = text
            )
        )
    }

    override fun sendAudio(pcm16k: ByteArray, length: Int) {
        sendAudioAndReport(pcm16k, length)
    }

    override fun sendAudioAndReport(pcm16k: ByteArray, length: Int): Boolean {
        if (!active.get() || !brainReady.get() || length <= 0) return false
        val safeLen = minOf(length, pcm16k.size)
        val frames = pcmFramer.push(pcm16k, 0, safeLen)
        var allHealthy = true
        for (pcm640 in frames) {
            val seq = uplinkSeq.getAndIncrement()
            val packet = AudioFrameCodec.encode(
                AudioFrame(
                    streamType = AudioStreamType.CALLER_TO_BRAIN,
                    sequenceNumber = seq,
                    timestampElapsedMs = SystemClock.elapsedRealtime(),
                    pcm16kLe = pcm640,
                    endOfTurnHint = false
                )
            )
            if (!client.enqueueAudioPacket(packet)) {
                allHealthy = false
            }
            lastFrameSentMs.set(SystemClock.elapsedRealtime())
        }
        return allHealthy
    }

    override fun sendText(text: String) {
        if (!active.get() || text.isBlank()) return
        client.sendControl(
            BridgeControlMessage.TranscriptUpdate(
                callId = callId,
                speaker = BrainTranscriptSpeaker.CALLER,
                text = text,
                isFinal = true
            )
        )
    }

    override fun sendToolResponse(callId: String, name: String, resultJson: JSONObject): Boolean = true

    override fun audioSendStats(): AudioSendStats = AudioSendStats(
        queueSizeBytes = client.queuedOutboundFrames().toLong() * ProtocolConstants.AUDIO_FRAME_PCM_BYTES,
        lastFrameSentElapsedMs = lastFrameSentMs.get().takeIf { it > 0L },
        sendFailures = sendFailures.get() + client.droppedOutboundFrames()
    )

    override fun interrupt() {
        if (!active.get()) return
        client.clearOutboundAudio()
        client.sendControl(BridgeControlMessage.BargeInInterrupt(callId = callId))
    }

    override fun close(reason: String) {
        if (active.compareAndSet(true, false)) {
            if (client.isAuthenticated()) {
                client.sendControl(BridgeControlMessage.CallEnd(callId = callId, reason = reason))
            }
            client.releaseCallLocks()
            _events.tryEmit(EngineEvent.Closed(reason))
        }
        brainReady.set(false)
        pcmFramer.clear()
        recentCallerAudio.clear()
        connectJob?.cancel()
        eventCollectorJob?.cancel()
        scope.cancel()
    }

    companion object {
        private const val TAG = "RemoteBrainSpeechEngine"

        internal fun isTransientConnectFailure(message: String): Boolean {
            val m = message.lowercase()
            if ("not paired" in m || "rejected" in m || "unauthorized" in m || "invalid" in m) return false
            return "failed to connect" in m ||
                "econnrefused" in m ||
                "ehostunreach" in m ||
                "enetunreach" in m ||
                "unreachable" in m ||
                "timeout" in m ||
                "timed out" in m
        }
    }
}

/**
 * Shared process-wide bridge client instance for Redmi 7A so the LAN WebSocket survives across calls.
 */
object JarvisBridgeRuntime {
    @Volatile
    private var instance: PersistentBridgeClient? = null

    fun client(context: Context): PersistentBridgeClient {
        instance?.let { return it }
        return synchronized(this) {
            instance ?: PersistentBridgeClient(context.applicationContext).also { instance = it }
        }
    }
}
