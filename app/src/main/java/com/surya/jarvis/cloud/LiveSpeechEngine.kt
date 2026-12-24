package com.surya.jarvis.cloud

import kotlinx.coroutines.flow.Flow
import org.json.JSONObject

typealias CallCategory = com.surya.jarvis.shared.model.CallCategory
typealias GreetingMode = com.surya.jarvis.shared.model.GreetingMode
typealias SpeechLanguage = com.surya.jarvis.shared.model.SpeechLanguage

data class SessionConfig(
    val apiKey: String,
    val modelId: String,
    val ownerName: String,
    val language: SpeechLanguage,
    val greetingMode: GreetingMode,
    val voiceName: String = "Charon",
    val customMissionText: String = "",
    val textOnlyMode: Boolean = false,
    val simulatorDiagnostics: Boolean = false,
    val reduceGeminiThinking: Boolean = false,
    val endSilenceMs: Int = 600,
    val startOfSpeechSensitivity: String = "LOW",
    val prefixPaddingMs: Int = 120,
    val endOfSpeechSensitivity: String? = null,
    val halfDuplexGateEnabled: Boolean = false,
    val resumptionHandle: String? = null
)

data class AudioSendStats(
    val queueSizeBytes: Long,
    val lastFrameSentElapsedMs: Long?,
    val sendFailures: Long = 0L
)

sealed class EngineEvent {
    data object Connected : EngineEvent()
    data object ConnectionRetrying : EngineEvent()
    data class AudioOut(val pcm16k: ByteArray, val sampleRateHz: Int = 16_000) : EngineEvent()
    data class CallerTranscript(val text: String, val isFinal: Boolean) : EngineEvent()
    data class JarvisTranscript(val text: String, val isFinal: Boolean) : EngineEvent()
    data class ToolCall(val callId: String, val name: String, val args: JSONObject) : EngineEvent()
    data object TurnComplete : EngineEvent()
    data object Interrupted : EngineEvent()
    data class SessionResumptionUpdate(val handle: String, val resumable: Boolean) : EngineEvent()
    data class ServerMessageTypes(val timestampElapsedMs: Long, val types: List<String>) : EngineEvent()
    data class Error(val message: String, val cause: Throwable? = null) : EngineEvent()
    data class Closed(val reason: String) : EngineEvent()
}

interface LiveSpeechEngine {
    val isCloudEngine: Boolean get() = true
    val events: Flow<EngineEvent>
    fun connect(config: SessionConfig)
    fun sendModelTurn(text: String)
    fun sendAudio(pcm16k: ByteArray, length: Int = pcm16k.size)
    fun sendAudioAndReport(pcm16k: ByteArray, length: Int = pcm16k.size): Boolean {
        sendAudio(pcm16k, length)
        return true
    }
    fun onCallerUtteranceForwarded() = Unit
    fun onNetworkRttResult(healthy: Boolean, rttMs: Long?) = Unit
    fun recordCallerAudioFrame(pcm16k: ByteArray, length: Int = pcm16k.size) = Unit
    fun replayBufferedCallerAudio() = Unit
    fun sendText(text: String)
    fun sendToolResponse(
        callId: String,
        name: String,
        resultJson: JSONObject = JSONObject().put("ok", true)
    ): Boolean
    fun audioSendStats(): AudioSendStats = AudioSendStats(0L, null)
    fun interrupt()
    fun close(reason: String = "Client closed")
}
