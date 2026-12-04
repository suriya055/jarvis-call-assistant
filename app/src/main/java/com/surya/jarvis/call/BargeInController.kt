package com.surya.jarvis.call

import com.surya.jarvis.audio.EnergyVad

/**
 * Coordinates caller barge-in interruption while Jarvis is speaking (< 300 ms target).
 * Tracks sustained caller speech frames during active playback and fires at most once per turn.
 */
class BargeInController(
    private val triggerConsecutiveMs: Long = 300L,
    private val playbackGraceMs: Long = 60L,
    private val maxAllowedLatencyMs: Long = 300L
) {

    enum class Action { NONE, INTERRUPT_JARVIS }

    data class BargeInResult(
        val action: Action,
        val accumulatedSpeechMs: Long,
        val elapsedPlaybackMs: Long,
        val detectionLatencyMs: Long?
    )

    @Volatile
    var isJarvisSpeaking: Boolean = false
        private set

    var hasTriggeredCurrentTurn: Boolean = false
        private set

    private var playbackElapsedMs: Long = 0L
    private var sustainedSpeechMs: Long = 0L
    private var speechOnsetElapsedMs: Long? = null

    fun onPlaybackStarted() {
        isJarvisSpeaking = true
        hasTriggeredCurrentTurn = false
        playbackElapsedMs = 0L
        sustainedSpeechMs = 0L
        speechOnsetElapsedMs = null
    }

    fun onPlaybackStopped() {
        isJarvisSpeaking = false
        hasTriggeredCurrentTurn = false
        playbackElapsedMs = 0L
        sustainedSpeechMs = 0L
        speechOnsetElapsedMs = null
    }

    /**
     * Feeds a caller frame / VAD result while Jarvis may be speaking.
     * Triggers INTERRUPT_JARVIS once sustained above-threshold caller speech reaches [triggerConsecutiveMs]
     * after the initial [playbackGraceMs] guard window.
     */
    fun onFrame(
        vadDecision: EnergyVad.VadDecision,
        frameMs: Long = 20L,
        minimumSpeechRms: Double = 0.0
    ): BargeInResult {
        if (!isJarvisSpeaking || hasTriggeredCurrentTurn) {
            return BargeInResult(
                action = Action.NONE,
                accumulatedSpeechMs = 0L,
                elapsedPlaybackMs = playbackElapsedMs,
                detectionLatencyMs = null
            )
        }

        playbackElapsedMs += frameMs
        if (playbackElapsedMs <= playbackGraceMs) {
            return BargeInResult(
                action = Action.NONE,
                accumulatedSpeechMs = 0L,
                elapsedPlaybackMs = playbackElapsedMs,
                detectionLatencyMs = null
            )
        }

        val frameAboveThreshold = vadDecision.frameRms >=
            maxOf(vadDecision.speechThresholdRms, minimumSpeechRms)

        if (frameAboveThreshold) {
            if (speechOnsetElapsedMs == null) {
                speechOnsetElapsedMs = playbackElapsedMs - frameMs
            }
            sustainedSpeechMs += frameMs
            if (sustainedSpeechMs >= triggerConsecutiveMs) {
                hasTriggeredCurrentTurn = true
                val latency = playbackElapsedMs - (speechOnsetElapsedMs ?: playbackElapsedMs)
                return BargeInResult(
                    action = Action.INTERRUPT_JARVIS,
                    accumulatedSpeechMs = sustainedSpeechMs,
                    elapsedPlaybackMs = playbackElapsedMs,
                    detectionLatencyMs = latency
                )
            }
        } else {
            sustainedSpeechMs = 0L
            speechOnsetElapsedMs = null
        }

        return BargeInResult(
            action = Action.NONE,
            accumulatedSpeechMs = sustainedSpeechMs,
            elapsedPlaybackMs = playbackElapsedMs,
            detectionLatencyMs = null
        )
    }

    /**
     * Convenience hook matching Gemini Live serverInterrupted event directly.
     */
    fun onServerInterrupted(): BargeInResult {
        if (!isJarvisSpeaking || hasTriggeredCurrentTurn) {
            return BargeInResult(Action.NONE, sustainedSpeechMs, playbackElapsedMs, null)
        }
        hasTriggeredCurrentTurn = true
        return BargeInResult(Action.INTERRUPT_JARVIS, sustainedSpeechMs, playbackElapsedMs, 0L)
    }

    fun isLatencyWithinBudget(latencyMs: Long): Boolean = latencyMs <= maxAllowedLatencyMs
}
