package com.surya.jarvis.cloud

import android.os.SystemClock
import android.util.Base64
import android.util.Log
import com.surya.jarvis.audio.StreamingPcm16Resampler
import com.surya.jarvis.call.PhoneNumberMask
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
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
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
    private val serverMessageCount = java.util.concurrent.atomic.AtomicLong(0L)
    private val lastAudioFrameSentElapsedMs = java.util.concurrent.atomic.AtomicLong(-1L)
    private val lastAudioQueueSizeBytes = java.util.concurrent.atomic.AtomicLong(0L)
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
        serverMessageCount.set(0L)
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
        setupCompleteGate.reset()
        connectedEventSent.set(false)
        outputResampler.reset()

        val request = Request.Builder()
            .url(GeminiLiveProtocol.buildUrl(config.apiKey))
            .build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (!isCurrentAttempt(ws, attemptId)) return
                Log.i(TAG, "Gemini Live WebSocket opened")
                val setupMsg = GeminiLiveProtocol.buildSetupJson(
                    config.copy(resumptionHandle = resumptionHandle)
                )
                ws.send(setupMsg)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (isCurrentAttempt(ws, attemptId)) handleServerText(text, ws, attemptId)
            }

            override fun onMessage(ws: WebSocket, bytes: okio.ByteString) {
                if (isCurrentAttempt(ws, attemptId)) handleServerText(bytes.utf8(), ws, attemptId)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (!isCurrentAttempt(ws, attemptId)) return
                val msg = PhoneNumberMask.maskText(
                    "Gemini Live socket failure (${response?.code}): ${t.message}"
                )
                if (tryThinkingFallback(ws, attemptId, msg, setupRejected = response != null)) return
                Log.e(TAG, msg)
                _events.tryEmit(EngineEvent.Error(msg, t))
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (!isCurrentAttempt(ws, attemptId)) return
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
        val ws = webSocket ?: return false
        val accepted = ws.send(GeminiLiveProtocol.buildAudioChunkJson(pcm16k, length))
        if (accepted) {
            lastAudioFrameSentElapsedMs.set(SystemClock.elapsedRealtime())
            lastAudioQueueSizeBytes.set(ws.queueSize())
        }
        return accepted
    }

    override fun onCallerUtteranceForwarded() {
        val config = latestConfig ?: return
        if (!GeminiThinkingPolicy.shouldAddConfig(config)) return
        if (!firstUtteranceCheckScheduled.compareAndSet(false, true)) return

        val messageCountAtUtterance = serverMessageCount.get()
        val attemptId = activeAttemptId
        stalledUtteranceJob = fallbackScope.launch {
            delay(GeminiThinkingPolicy.STALLED_UTTERANCE_WINDOW_MS)
            if (
                serverMessageCount.get() == messageCountAtUtterance &&
                isCurrentAttemptId(attemptId) &&
                GeminiThinkingPolicy.shouldFallbackForStalledUtterance(
                    config = latestConfig ?: config,
                    audioForwarded = true,
                    elapsedMs = SystemClock.elapsedRealtime() - connectStartedAtMs,
                    serverMessageReceived = false,
                    alreadyAttempted = thinkingFallbackAttempted.get()
                )
            ) {
                retryWithoutThinking("no server message within 8s after caller utterance")
            }
        }
    }

    override fun sendText(text: String) {
        val ws = webSocket ?: return
        ws.send(GeminiLiveProtocol.buildTextTurnJson(text))
    }

    override fun sendModelTurn(text: String) {
        val ws = webSocket ?: return
        val message = GeminiLiveProtocol.buildModelTurnJson(text)
        if (!setupCompleteGate.runIfReady { ws.send(message) }) {
            Log.w(TAG, "Ignoring model history turn before setupComplete")
        }
    }

    override fun sendToolResponse(callId: String, name: String, resultJson: JSONObject): Boolean {
        val ws = webSocket ?: return false
        return ws.send(GeminiLiveProtocol.buildToolResponseJson(callId, name, resultJson))
    }

    override fun audioSendStats(): AudioSendStats = AudioSendStats(
        queueSizeBytes = webSocket?.queueSize() ?: lastAudioQueueSizeBytes.get(),
        lastFrameSentElapsedMs = lastAudioFrameSentElapsedMs.get().takeIf { it >= 0L }
    )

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
            serverMessageCount.incrementAndGet()
            val keys = JSONObject(raw).keys().asSequence().toList().joinToString(",")
            Log.d(TAG, "Server message keys=[$keys] len=${raw.length}")
            val messageTypes = GeminiLiveProtocol.serverMessageTypes(raw)
            val receivedAtElapsedMs = SystemClock.elapsedRealtime()
            val receivedAtWallMs = System.currentTimeMillis()
            messageTypes.forEach { type ->
                Log.i(TAG, "SERVER_EVENT ts=$receivedAtWallMs TYPE=$type")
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
            Log.e(TAG, "Error parsing Gemini Live message: ${PhoneNumberMask.maskText(e.message.orEmpty())}")
            _events.tryEmit(EngineEvent.Error("Parse error: ${e.message}", e))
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
                "VAD start=${config.startOfSpeechSensitivity} prefixPaddingMs=${config.prefixPaddingMs} " +
                "silenceDurationMs=${config.endSilenceMs} " +
                "end=${config.endOfSpeechSensitivity ?: "DEFAULT"} " +
                "systemInstruction=${PhoneNumberMask.maskText(systemInstruction)}"
        )
    }

    companion object {
        private const val TAG = "JarvisGeminiLive"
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
