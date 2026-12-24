package com.surya.jarvis.call

import com.surya.jarvis.cloud.EngineEvent
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.LiveSpeechEngine
import com.surya.jarvis.cloud.SessionConfig
import com.surya.jarvis.cloud.SpeechLanguage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import java.util.concurrent.atomic.AtomicBoolean

object ScreeningSessionBootstrap {

    fun buildConfig(
        apiKey: String,
        modelId: String,
        ownerName: String,
        language: SpeechLanguage,
        greetingMode: GreetingMode,
        voiceName: String,
        customMissionText: String,
        simulatorDiagnostics: Boolean = false,
        reduceGeminiThinking: Boolean = true,
        endSilenceMs: Int = 600,
        startOfSpeechSensitivity: String = "LOW",
        prefixPaddingMs: Int = 120,
        endOfSpeechSensitivity: String? = null,
        halfDuplexGateEnabled: Boolean = false
    ): SessionConfig = SessionConfig(
        apiKey = apiKey,
        modelId = modelId,
        ownerName = ownerName,
        language = language,
        greetingMode = greetingMode,
        voiceName = voiceName,
        customMissionText = customMissionText,
        textOnlyMode = false,
        simulatorDiagnostics = simulatorDiagnostics,
        reduceGeminiThinking = reduceGeminiThinking,
        endSilenceMs = endSilenceMs,
        startOfSpeechSensitivity = startOfSpeechSensitivity,
        prefixPaddingMs = prefixPaddingMs,
        endOfSpeechSensitivity = endOfSpeechSensitivity,
        halfDuplexGateEnabled = halfDuplexGateEnabled
    )

    fun start(
        scope: CoroutineScope,
        engine: LiveSpeechEngine,
        config: SessionConfig,
        greetingText: String,
        onEvent: (EngineEvent) -> Unit
    ): Job {
        val eventJob = collectEvents(scope, engine, greetingText, onEvent)
        engine.connect(config)
        return eventJob
    }

    fun startConnected(
        scope: CoroutineScope,
        engine: LiveSpeechEngine,
        greetingText: String,
        onEvent: (EngineEvent) -> Unit
    ): Job {
        val eventJob = collectEvents(scope, engine, greetingText, onEvent)
        dispatchConnected(engine, greetingText, onEvent)
        return eventJob
    }

    private fun collectEvents(
        scope: CoroutineScope,
        engine: LiveSpeechEngine,
        greetingText: String,
        onEvent: (EngineEvent) -> Unit
    ): Job {
        val greetingSeeded = AtomicBoolean(false)
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            engine.events.collect { event ->
                when (event) {
                    EngineEvent.ConnectionRetrying -> greetingSeeded.set(false)
                    EngineEvent.Connected -> {
                        if (greetingText.isNotBlank() &&
                            engine !is com.surya.jarvis.bridge.RemoteBrainSpeechEngine &&
                            greetingSeeded.compareAndSet(false, true)
                        ) {
                            engine.sendModelTurn(greetingText)
                        }
                        engine.replayBufferedCallerAudio()
                    }
                    else -> Unit
                }
                onEvent(event)
            }
        }
    }

    private fun dispatchConnected(
        engine: LiveSpeechEngine,
        greetingText: String,
        onEvent: (EngineEvent) -> Unit
    ) {
        if (greetingText.isNotBlank() && engine !is com.surya.jarvis.bridge.RemoteBrainSpeechEngine) {
            engine.sendModelTurn(greetingText)
        }
        engine.replayBufferedCallerAudio()
        onEvent(EngineEvent.Connected)
    }
}
