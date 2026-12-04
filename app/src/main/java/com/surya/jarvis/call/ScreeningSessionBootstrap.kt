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
        reduceGeminiThinking: Boolean = true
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
        reduceGeminiThinking = reduceGeminiThinking
    )

    fun start(
        scope: CoroutineScope,
        engine: LiveSpeechEngine,
        config: SessionConfig,
        greetingText: String,
        onEvent: (EngineEvent) -> Unit
    ): Job {
        val greetingSeeded = AtomicBoolean(false)
        val eventJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            engine.events.collect { event ->
                when (event) {
                    EngineEvent.ConnectionRetrying -> greetingSeeded.set(false)
                    EngineEvent.Connected -> {
                        if (greetingText.isNotBlank() && greetingSeeded.compareAndSet(false, true)) {
                            engine.sendModelTurn(greetingText)
                        }
                    }
                    else -> Unit
                }
                onEvent(event)
            }
        }
        engine.connect(config)
        return eventJob
    }
}
