package com.surya.jarvis.cloud

import android.util.Base64
import android.util.Log
import com.surya.jarvis.audio.StreamingPcm16Resampler
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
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

    @Volatile
    private var resumptionHandle: String? = null

    private val outputResampler = StreamingPcm16Resampler(24_000, 16_000)
    private val setupCompleteGate = SetupCompleteGate()

    override fun connect(config: SessionConfig) {
        close("Reconnecting")
        setupCompleteGate.reset()
        outputResampler.reset()
        latestConfig = config
        resumptionHandle = config.resumptionHandle
        logSessionConfig(config)

        if (config.apiKey.isBlank()) {
            _events.tryEmit(EngineEvent.Error("Gemini API key is empty"))
            return
        }

        val request = Request.Builder()
            .url(GeminiLiveProtocol.buildUrl(config.apiKey))
            .build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                Log.i(TAG, "Gemini Live WebSocket opened")
                val setupMsg = GeminiLiveProtocol.buildSetupJson(
                    config.copy(resumptionHandle = resumptionHandle)
                )
                ws.send(setupMsg)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleServerText(text)
            }

            override fun onMessage(ws: WebSocket, bytes: okio.ByteString) {
                handleServerText(bytes.utf8())
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                val msg = "Gemini Live socket failure (${response?.code}): ${t.message}"
                Log.e(TAG, msg, t)
                _events.tryEmit(EngineEvent.Error(msg, t))
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "Gemini Live WebSocket closed: $code $reason")
                _events.tryEmit(EngineEvent.Closed("code=$code $reason"))
            }
        })
    }

    override fun sendAudio(pcm16k: ByteArray, length: Int) {
        val ws = webSocket ?: return
        ws.send(GeminiLiveProtocol.buildAudioChunkJson(pcm16k, length))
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

    override fun sendToolResponse(callId: String, name: String, resultJson: JSONObject) {
        val ws = webSocket ?: return
        ws.send(GeminiLiveProtocol.buildToolResponseJson(callId, name, resultJson))
    }

    override fun interrupt() {
        // Server VAD handles audio barge-in automatically; client audio playback is already flushed locally.
        Log.i(TAG, "GeminiLiveEngine.interrupt() signaled")
    }

    override fun close(reason: String) {
        val ws = webSocket
        webSocket = null
        ws?.close(1000, reason)
    }

    private fun handleServerText(raw: String) {
        try {
            val keys = JSONObject(raw).keys().asSequence().toList().joinToString(",")
            Log.d(TAG, "Server message keys=[$keys] len=${raw.length}")
            logSimulatorServerContent(raw)
            val parsed = GeminiLiveProtocol.parseServerMessage(
                raw,
                base64Decoder = { b64 -> Base64.decode(b64, Base64.DEFAULT) },
                streamingResampler = outputResampler
            )
            for (ev in parsed) {
                if (ev == EngineEvent.Connected) {
                    setupCompleteGate.markComplete()
                }
                if (ev is EngineEvent.SessionResumptionUpdate && ev.resumable) {
                    resumptionHandle = ev.handle
                }
                _events.tryEmit(ev)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing Gemini Live message", e)
            _events.tryEmit(EngineEvent.Error("Parse error: ${e.message}", e))
        }
    }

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
                "systemInstruction=$systemInstruction"
        )
    }

    private fun logSimulatorServerContent(raw: String) {
        if (latestConfig?.simulatorDiagnostics != true) return
        val diagnosticJson = GeminiLiveProtocol.simulatorDiagnosticJson(raw)
        if (diagnosticJson.isEmpty()) return
        diagnosticJson.chunked(SIMULATOR_LOG_CHUNK_SIZE).forEachIndexed { index, chunk ->
            Log.d(TAG, "SIMULATOR_SERVER_CONTENT_JSON[$index]=$chunk")
        }
    }

    companion object {
        private const val TAG = "JarvisGeminiLive"
        private const val SIMULATOR_LOG_CHUNK_SIZE = 3_000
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

    fun runIfReady(send: () -> Unit): Boolean {
        if (!complete.get()) return false
        send()
        return true
    }
}
