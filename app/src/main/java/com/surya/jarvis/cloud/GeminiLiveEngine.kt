package com.surya.jarvis.cloud

import android.os.SystemClock
import android.util.Base64
import android.util.Log
import com.surya.jarvis.audio.StreamingPcm16Resampler
import com.surya.jarvis.call.PhoneNumberMask
import com.surya.jarvis.security.CredentialRedactor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.TimeUnit

/**
 * OkHttp WebSocket client for Gemini Live API (BidiGenerateContent).
 * Supports session resumption, ~600ms server VAD, tool calls, and 24kHz -> 16kHz output resampling.
 */
class GeminiLiveEngine(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
) : LiveSpeechEngine {

    private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 128)
    override val events: Flow<EngineEvent> = _events.asSharedFlow()

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var latestConfig: SessionConfig? = null

    val isThinkingConfigActive: Boolean
        get() = latestConfig?.let(GeminiThinkingPolicy::shouldAddConfig) == true

    @Volatile
    private var resumptionHandle: String? = null

    private val outputResampler = StreamingPcm16Resampler(24_000, 16_000)
    private val setupCompleteGate = SetupCompleteGate()
    private val connectedEventSent = AtomicBoolean(false)
    private val thinkingFallbackAttempted = AtomicBoolean(false)
    private val firstUtteranceCheckScheduled = AtomicBoolean(false)
    private val nonSetupServerMessageCount = AtomicLong(0L)
    private val lastAudioFrameSentElapsedMs = java.util.concurrent.atomic.AtomicLong(-1L)
    private val lastAudioQueueSizeBytes = java.util.concurrent.atomic.AtomicLong(0L)
    private val sendFailureCount = AtomicLong(0L)
    private val replayBuffer = RecentCallerAudioBuffer()
    private val replayBufferedAudioPending = AtomicBoolean(false)
    private val networkRttHealthy = AtomicBoolean(false)
    private val lastNetworkRttElapsedMs = AtomicLong(-1L)
    private val fallbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var stalledUtteranceJob: Job? = null

    @Volatile
    private var connectStartedAtMs: Long = 0L

    @Volatile
    private var activeAttemptId: Long = 0L

    override fun connect(config: SessionConfig) {
        close("Reconnecting")
        latestConfig = config
        resumptionHandle = config.resumptionHandle
        connectStartedAtMs = SystemClock.elapsedRealtime()
        thinkingFallbackAttempted.set(false)
        firstUtteranceCheckScheduled.set(false)
        nonSetupServerMessageCount.set(0L)
        replayBuffer.clear()
        replayBufferedAudioPending.set(false)
        networkRttHealthy.set(false)
        lastNetworkRttElapsedMs.set(-1L)
        stalledUtteranceJob?.cancel()
        logSessionConfig(config)

        if (config.apiKey.isBlank()) {
            _events.tryEmit(EngineEvent.Error("Gemini API key is empty"))
            return
        }

        openConnection(config)
    }

    private fun openConnection(config: SessionConfig) {
        val previous = webSocket
        webSocket = null
        activeAttemptId += 1
        val attemptId = activeAttemptId
        previous?.cancel()
        lastAudioQueueSizeBytes.set(0L)
        setupCompleteGate.reset()
        connectedEventSent.set(false)
        outputResampler.reset()

        val request = Request.Builder()
            .url(GeminiLiveProtocol.buildUrl(config.apiKey))
            .build()
        val timing = ConnectTiming(SystemClock.elapsedRealtime())
        activeConnectTiming = timing
        val timedClient = client.newBuilder()
            .eventListenerFactory { TimingEventListener(timing) }
            .build()

        webSocket = timedClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (!isCurrentAttempt(ws, attemptId)) return
                Log.i(TAG, "Gemini Live WebSocket opened")
                timing.wsOpenedAtMs = SystemClock.elapsedRealtime()
                logConnectTiming(timing, "websocket_open", timing.wsOpenedAtMs)
                val setupMsg = GeminiLiveProtocol.buildSetupJson(
                    config.copy(resumptionHandle = resumptionHandle)
                )
                sendTracked(ws, setupMsg)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (isCurrentAttempt(ws, attemptId)) handleServerText(text, ws, attemptId)
            }

            override fun onMessage(ws: WebSocket, bytes: okio.ByteString) {
                if (isCurrentAttempt(ws, attemptId)) handleServerText(bytes.utf8(), ws, attemptId)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (!isCurrentAttempt(ws, attemptId)) return
                logConnectTiming(timing, "failure", SystemClock.elapsedRealtime())
                val msg = CredentialRedactor.redact(
                    PhoneNumberMask.maskText(
                        "Gemini Live socket failure (${response?.code}): ${t.message}"
                    )
                )
                if (tryThinkingFallback(ws, attemptId, msg, setupRejected = response != null)) return
                Log.e(TAG, msg)
                _events.tryEmit(EngineEvent.Error(msg, t))
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (!isCurrentAttempt(ws, attemptId)) return
                logConnectTiming(timing, "websocket_closed", SystemClock.elapsedRealtime())
                val msg = "code=$code $reason"
                if (tryThinkingFallback(ws, attemptId, msg, setupRejected = false)) return
                webSocket = null
                Log.i(TAG, "Gemini Live WebSocket closed: $code ${PhoneNumberMask.maskText(reason)}")
                _events.tryEmit(EngineEvent.Closed(msg))
            }
        })
    }

    override fun sendAudio(pcm16k: ByteArray, length: Int) {
        sendAudioAndReport(pcm16k, length)
    }

    override fun sendAudioAndReport(pcm16k: ByteArray, length: Int): Boolean {
        val safeLength = length.coerceIn(0, pcm16k.size)
        val ws = webSocket
        if (ws == null) {
            replayBuffer.add(SystemClock.elapsedRealtime(), pcm16k, safeLength)
            return false
        }
        return sendAudioFrame(ws, pcm16k, safeLength, recordForReplay = true)
    }

    override fun onCallerUtteranceForwarded() {
        val config = latestConfig ?: return
        if (!GeminiThinkingPolicy.shouldAddConfig(config)) return
        if (!firstUtteranceCheckScheduled.compareAndSet(false, true)) return

        val messageCountAtUtterance = nonSetupServerMessageCount.get()
        val attemptId = activeAttemptId
        val utteranceStartedAtMs = SystemClock.elapsedRealtime()
        stalledUtteranceJob = fallbackScope.launch {
            delay(GeminiThinkingPolicy.STALLED_UTTERANCE_WINDOW_MS)
            val now = SystemClock.elapsedRealtime()
            val queueEmpty = audioSendStats().queueSizeBytes == 0L
            val rttHealthy = networkRttHealthy.get() &&
                now - lastNetworkRttElapsedMs.get() <= NETWORK_RTT_MAX_AGE_MS
            val serverMessageReceived = nonSetupServerMessageCount.get() != messageCountAtUtterance
            val shouldFallback = isCurrentAttemptId(attemptId) &&
                GeminiThinkingPolicy.shouldFallbackForStalledUtterance(
                    config = latestConfig ?: config,
                    audioForwarded = true,
                    elapsedMs = now - utteranceStartedAtMs,
                    serverMessageReceived = serverMessageReceived,
                    alreadyAttempted = thinkingFallbackAttempted.get(),
                    sendQueueEmpty = queueEmpty,
                    networkHealthy = rttHealthy
                )
            if (shouldFallback) {
                retryWithoutThinking("no server message within 8s after caller utterance")
            }
        }
    }

    override fun sendText(text: String) {
        val ws = webSocket ?: return
        sendTracked(ws, GeminiLiveProtocol.buildTextTurnJson(text))
    }

    override fun sendModelTurn(text: String) {
        val ws = webSocket ?: return
        val message = GeminiLiveProtocol.buildModelTurnJson(text)
        if (!setupCompleteGate.runIfReady { sendTracked(ws, message) }) {
            Log.w(TAG, "Ignoring model history turn before setupComplete")
        }
    }

    override fun sendToolResponse(callId: String, name: String, resultJson: JSONObject): Boolean {
        val ws = webSocket ?: return false
        return sendTracked(ws, GeminiLiveProtocol.buildToolResponseJson(callId, name, resultJson))
    }

    override fun audioSendStats(): AudioSendStats = AudioSendStats(
        queueSizeBytes = webSocket?.queueSize() ?: lastAudioQueueSizeBytes.get(),
        lastFrameSentElapsedMs = lastAudioFrameSentElapsedMs.get().takeIf { it >= 0L },
        sendFailures = sendFailureCount.get()
    )

    override fun onNetworkRttResult(healthy: Boolean, rttMs: Long?) {
        networkRttHealthy.set(healthy)
        lastNetworkRttElapsedMs.set(SystemClock.elapsedRealtime())
    }

    override fun recordCallerAudioFrame(pcm16k: ByteArray, length: Int) {
        replayBuffer.add(SystemClock.elapsedRealtime(), pcm16k, length.coerceIn(0, pcm16k.size))
    }

    override fun replayBufferedCallerAudio() {
        if (!replayBufferedAudioPending.compareAndSet(true, false)) return
        val snapshot = replayBuffer.snapshot(SystemClock.elapsedRealtime())
        var accepted = 0
        val ws = webSocket
        if (ws != null && setupCompleteGate.isComplete()) {
            snapshot.frames.forEach { frame ->
                if (sendAudioFrame(ws, frame, frame.size, recordForReplay = false)) accepted++
            }
        }
        Log.w(
            TAG,
            "Reconnect audio replay framesSent=$accepted framesAvailable=${snapshot.frames.size} " +
                "framesOlderThan5s=${snapshot.droppedOlderFrameCount}"
        )
    }

    override fun interrupt() {
        // Server VAD handles audio barge-in automatically; client audio playback is already flushed locally.
        Log.i(TAG, "GeminiLiveEngine.interrupt() signaled")
    }

    override fun close(reason: String) {
        stalledUtteranceJob?.cancel()
        val ws = webSocket
        webSocket = null
        activeAttemptId += 1
        ws?.close(1000, reason)
    }

    private fun handleServerText(raw: String, ws: WebSocket, attemptId: Long) {
        try {
            val isSetupComplete = JSONObject(raw).has("setupComplete")
            if (!isSetupComplete) nonSetupServerMessageCount.incrementAndGet()
            val keys = JSONObject(raw).keys().asSequence().toList().joinToString(",")
            Log.d(TAG, "Server message keys=[$keys] len=${raw.length}")
            val messageTypes = GeminiLiveProtocol.serverMessageTypes(raw)
            val receivedAtElapsedMs = SystemClock.elapsedRealtime()
            val receivedAtWallMs = System.currentTimeMillis()
            messageTypes.forEach { type ->
                Log.i(TAG, "SERVER_EVENT ts=$receivedAtWallMs TYPE=$type")
            }
            if (isSetupComplete) {
                activeConnectTiming?.let {
                    logConnectTiming(it, "setup_complete", receivedAtElapsedMs)
                }
            }
            _events.tryEmit(EngineEvent.ServerMessageTypes(receivedAtElapsedMs, messageTypes))
            val parsed = GeminiLiveProtocol.parseServerMessage(
                raw,
                base64Decoder = { b64 -> Base64.decode(b64, Base64.DEFAULT) },
                streamingResampler = outputResampler
            )
            val serverError = parsed.filterIsInstance<EngineEvent.Error>().firstOrNull()
            if (
                serverError != null &&
                tryThinkingFallback(
                    ws,
                    attemptId,
                    serverError.message,
                    setupRejected = !setupCompleteGate.isComplete()
                )
            ) {
                return
            }
            for (ev in parsed) {
                if (ev == EngineEvent.Connected) {
                    if (!connectedEventSent.compareAndSet(false, true)) continue
                    setupCompleteGate.markComplete()
                }
                if (ev is EngineEvent.SessionResumptionUpdate && ev.resumable) {
                    resumptionHandle = ev.handle
                }
                _events.tryEmit(ev)
            }
        } catch (e: Exception) {
            if (!isCurrentAttempt(ws, attemptId)) return
            Log.e(
                TAG,
                "Error parsing Gemini Live message: ${CredentialRedactor.redact(PhoneNumberMask.maskText(e.message.orEmpty()))}"
            )
            _events.tryEmit(EngineEvent.Error("Parse error: ${CredentialRedactor.redact(e.message.orEmpty())}", e))
        }
    }

    private fun isCurrentAttempt(ws: WebSocket, attemptId: Long): Boolean =
        activeAttemptId == attemptId && webSocket === ws

    private fun tryThinkingFallback(
        ws: WebSocket,
        attemptId: Long,
        reason: String,
        setupRejected: Boolean
    ): Boolean {
        if (!isCurrentAttempt(ws, attemptId)) return false
        val config = latestConfig ?: return false
        val elapsedMs = SystemClock.elapsedRealtime() - connectStartedAtMs
        if (
            !GeminiThinkingPolicy.shouldFallback(
                config = config,
                setupRejected = setupRejected,
                elapsedMs = elapsedMs,
                alreadyAttempted = thinkingFallbackAttempted.get()
            )
        ) {
            return false
        }
        return retryWithoutThinking("setup rejected/closed after ${elapsedMs}ms: $reason")
    }

    private fun retryWithoutThinking(reason: String): Boolean {
        val config = latestConfig ?: return false
        if (!thinkingFallbackAttempted.compareAndSet(false, true)) return false
        Log.w(
            TAG,
            "Reduce Gemini thinking fallback; reconnecting once without thinkingConfig " +
                "(reason=${PhoneNumberMask.maskText(reason)})"
        )
        val fallbackConfig = config.copy(reduceGeminiThinking = false)
        latestConfig = fallbackConfig
        resumptionHandle = null
        replayBufferedAudioPending.set(true)
        logSessionConfig(fallbackConfig)
        _events.tryEmit(EngineEvent.ConnectionRetrying)
        openConnection(fallbackConfig)
        return true
    }

    private fun isCurrentAttemptId(attemptId: Long): Boolean =
        activeAttemptId == attemptId && webSocket != null

    private fun logSessionConfig(config: SessionConfig) {
        val resolvedLanguage = when (config.language) {
            SpeechLanguage.AUTO -> "ENGLISH_IN until first caller utterance"
            else -> config.language.name
        }
        val systemInstruction = PromptBuilder.buildSystemPrompt(
            ownerName = config.ownerName,
            mode = config.greetingMode,
            language = config.language,
            customMissionText = config.customMissionText
        )
        Log.i(
            TAG,
            "Session config: language=${config.language} resolvedLanguage=$resolvedLanguage " +
                "voice=${config.voiceName} mode=${config.greetingMode} " +
                "reduceGeminiThinking=${GeminiThinkingPolicy.shouldAddConfig(config)} " +
                "halfDuplexGate=${config.halfDuplexGateEnabled} " +
                "VAD start=${config.startOfSpeechSensitivity} prefixPaddingMs=${config.prefixPaddingMs} " +
                "silenceDurationMs=${config.endSilenceMs} " +
                "end=${config.endOfSpeechSensitivity ?: "DEFAULT"} " +
                "systemInstruction=${PhoneNumberMask.maskText(systemInstruction)}"
        )
    }

    companion object {
        private const val TAG = "JarvisGeminiLive"
        private const val NETWORK_RTT_MAX_AGE_MS = 5_000L
    }

    private fun sendTracked(ws: WebSocket, message: String): Boolean {
        val accepted = ws.send(message)
        if (!accepted) sendFailureCount.incrementAndGet()
        return accepted
    }

    private fun sendAudioFrame(
        ws: WebSocket,
        pcm16k: ByteArray,
        length: Int,
        recordForReplay: Boolean
    ): Boolean {
        if (recordForReplay) replayBuffer.add(SystemClock.elapsedRealtime(), pcm16k, length)
        val queuedBytes = ws.queueSize()
        if (!com.surya.jarvis.call.WebSocketBackpressurePolicy.shouldEnqueueAudioFrame(queuedBytes)) {
            lastAudioQueueSizeBytes.set(queuedBytes)
            sendFailureCount.incrementAndGet()
            return false
        }
        val accepted = sendTracked(ws, GeminiLiveProtocol.buildAudioChunkJson(pcm16k, length))
        if (accepted) {
            lastAudioFrameSentElapsedMs.set(SystemClock.elapsedRealtime())
            lastAudioQueueSizeBytes.set(ws.queueSize())
        }
        return accepted
    }

    @Volatile
    private var activeConnectTiming: ConnectTiming? = null

    private fun logConnectTiming(timing: ConnectTiming, stage: String, timestampMs: Long) {
        Log.i(
            TAG,
            "CONNECT_TIMING stage=$stage elapsedMs=${(timestampMs - timing.startedAtMs).coerceAtLeast(0L)} " +
                "dnsMs=${timing.duration(timing.dnsStartedAtMs, timing.dnsEndedAtMs)} " +
                "tcpMs=${timing.duration(timing.connectStartedAtMs, timing.tlsStartedAtMs.takeIf { it >= 0L } ?: timing.connectEndedAtMs)} " +
                "tlsMs=${timing.duration(timing.tlsStartedAtMs, timing.tlsEndedAtMs)} " +
                "wsUpgradeMs=${timing.duration(timing.connectEndedAtMs, timing.responseHeadersEndedAtMs)} " +
                "setupCompleteMs=${if (timing.wsOpenedAtMs >= 0L && stage == "setup_complete") (timestampMs - timing.wsOpenedAtMs).coerceAtLeast(0L) else -1L}"
        )
    }

    private class ConnectTiming(val startedAtMs: Long) {
        @Volatile var dnsStartedAtMs = -1L
        @Volatile var dnsEndedAtMs = -1L
        @Volatile var connectStartedAtMs = -1L
        @Volatile var connectEndedAtMs = -1L
        @Volatile var tlsStartedAtMs = -1L
        @Volatile var tlsEndedAtMs = -1L
        @Volatile var responseHeadersEndedAtMs = -1L
        @Volatile var wsOpenedAtMs = -1L
        fun duration(start: Long, end: Long): Long =
            if (start < 0L || end < start) -1L else end - start
    }

    private class TimingEventListener(private val timing: ConnectTiming) : EventListener() {
        override fun dnsStart(call: Call, domainName: String) {
            timing.dnsStartedAtMs = SystemClock.elapsedRealtime()
        }

        override fun dnsEnd(
            call: Call,
            domainName: String,
            inetAddressList: List<java.net.InetAddress>
        ) {
            timing.dnsEndedAtMs = SystemClock.elapsedRealtime()
        }

        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            timing.connectStartedAtMs = SystemClock.elapsedRealtime()
        }

        override fun secureConnectStart(call: Call) {
            timing.tlsStartedAtMs = SystemClock.elapsedRealtime()
        }

        override fun secureConnectEnd(call: Call, handshake: Handshake?) {
            timing.tlsEndedAtMs = SystemClock.elapsedRealtime()
        }

        override fun connectEnd(
            call: Call,
            inetSocketAddress: InetSocketAddress,
            proxy: Proxy,
            protocol: Protocol?
        ) {
            timing.connectEndedAtMs = SystemClock.elapsedRealtime()
        }

        override fun responseHeadersEnd(call: Call, response: Response) {
            timing.responseHeadersEndedAtMs = SystemClock.elapsedRealtime()
        }
    }
}

internal class SetupCompleteGate {
    private val complete = AtomicBoolean(false)

    fun reset() {
        complete.set(false)
    }

    fun markComplete() {
        complete.set(true)
    }

    fun isComplete(): Boolean = complete.get()

    fun runIfReady(send: () -> Unit): Boolean {
        if (!complete.get()) return false
        send()
        return true
    }
}
