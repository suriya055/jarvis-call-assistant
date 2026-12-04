package com.surya.jarvis.call

import com.surya.jarvis.cloud.EngineEvent
import com.surya.jarvis.cloud.LiveSpeechEngine
import com.surya.jarvis.cloud.SessionConfig
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

class GeminiSetupPreflight {

    enum class Outcome {
        CONNECTED,
        INVALID_MODEL,
        INVALID_KEY,
        NO_NETWORK,
        TIMEOUT,
        REJECTED,
        CLOSED
    }

    data class Result(
        val outcome: Outcome,
        val detail: String = "",
        val completedAtMs: Long = 0L
    ) {
        val isConnected: Boolean
            get() = outcome == Outcome.CONNECTED

        fun message(): String = when (outcome) {
            Outcome.CONNECTED -> "connected"
            Outcome.INVALID_MODEL -> "invalid model"
            Outcome.INVALID_KEY -> "invalid key"
            Outcome.NO_NETWORK -> "no network"
            Outcome.TIMEOUT -> "timeout"
            Outcome.REJECTED -> "server rejected setup"
            Outcome.CLOSED -> "connection closed"
        } + detail.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
    }

    suspend fun await(
        engine: LiveSpeechEngine,
        config: SessionConfig,
        timeoutMs: Long
    ): Result {
        val event = withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
            coroutineScope {
                val setupEvent = async(start = CoroutineStart.UNDISPATCHED) {
                    engine.events.first {
                        it == EngineEvent.Connected || it is EngineEvent.Error || it is EngineEvent.Closed
                    }
                }
                engine.connect(config)
                setupEvent.await()
            }
        }

        if (event == null) {
            engine.close("Gemini setup preflight timed out")
            return Result(Outcome.TIMEOUT, completedAtMs = monotonicNowMs())
        }
        if (event == EngineEvent.Connected) {
            return Result(Outcome.CONNECTED, completedAtMs = monotonicNowMs())
        }

        val detail = when (event) {
            is EngineEvent.Error -> event.message
            is EngineEvent.Closed -> event.reason
            else -> ""
        }.redactCredentials()
        engine.close("Gemini setup preflight failed")
        return Result(classify(detail), detail, monotonicNowMs())
    }

    fun noNetwork(): Result = Result(Outcome.NO_NETWORK)

    private fun classify(detail: String): Outcome {
        val normalized = detail.lowercase()
        return when {
            "api key" in normalized || "invalid key" in normalized ||
                "unauthorized" in normalized || "unauthenticated" in normalized ||
                Regex("""\b(401|403)\b""").containsMatchIn(normalized) -> Outcome.INVALID_KEY
            ("model" in normalized && (
                "not found" in normalized || "invalid" in normalized ||
                    "unsupported" in normalized || "unknown" in normalized
                )) || Regex("""\b404\b""").containsMatchIn(normalized) -> Outcome.INVALID_MODEL
            "unable to resolve host" in normalized || "network is unreachable" in normalized ||
                "failed to connect" in normalized || "no network" in normalized -> Outcome.NO_NETWORK
            normalized.startsWith("code=") -> Outcome.CLOSED
            else -> Outcome.REJECTED
        }
    }

    private fun String.redactCredentials(): String =
        replace(Regex("""AIza[0-9A-Za-z_-]{20,}"""), "[redacted key]")
            .replace(Regex("""(?i)(key=)[^&\s]+"""), "$1[redacted]")
            .take(240)

    private fun monotonicNowMs(): Long = System.nanoTime() / 1_000_000L

    companion object {
        fun applyIfConnected(
            result: Result,
            isRinging: Boolean,
            onAnswer: () -> Unit,
            onMuteAndStart: () -> Unit
        ): Boolean {
            if (!result.isConnected) return false
            if (isRinging) onAnswer()
            onMuteAndStart()
            return true
        }
    }
}
