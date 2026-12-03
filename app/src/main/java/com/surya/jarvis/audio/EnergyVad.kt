package com.surya.jarvis.audio

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Adaptive-noise-floor energy VAD operating on 16 kHz mono PCM16 frames.
 * - Adapts noise floor only while not in active speech
 * - Requires >= [minSpeechMs] (250 ms) sustained speech to open an utterance
 * - Closes utterance after [endSilenceMs] (600 ms) trailing silence or at [maxUtteranceMs] (12 s)
 */
class EnergyVad(
    private val sampleRateHz: Int = 16_000,
    private val minSpeechMs: Long = 250L,
    private val endSilenceMs: Long = 600L,
    private val maxUtteranceMs: Long = 12_000L,
    initialNoiseFloorRms: Double = 120.0,
    private val minNoiseFloorRms: Double = 60.0,
    private val maxNoiseFloorRms: Double = 2_500.0,
    private val startRatio: Double = 2.6,
    private val keepRatio: Double = 2.0,
    private val minSpeechThresholdRms: Double = 240.0
) {

    enum class State { SILENCE, MAYBE_SPEECH, SPEAKING }
    enum class Event { NONE, SPEECH_STARTED, SPEECH_FRAME, UTTERANCE_COMPLETE }
    enum class EndReason { NONE, SILENCE_TIMEOUT, MAX_DURATION_CAP }

    data class VadDecision(
        val state: State,
        val event: Event,
        val endReason: EndReason,
        val isSpeechActive: Boolean,
        val frameRms: Double,
        val noiseFloorRms: Double,
        val speechThresholdRms: Double,
        val utteranceMs: Long,
        val utterancePcm: ByteArray? = null
    )

    var noiseFloorRms: Double = initialNoiseFloorRms.coerceIn(minNoiseFloorRms, maxNoiseFloorRms)
        private set

    var state: State = State.SILENCE
        private set

    private var candidateSpeechMs: Long = 0L
    private var totalUtteranceMs: Long = 0L
    private var trailingSilenceMs: Long = 0L
    private val utteranceBuffer = ByteArrayOutputStream()

    fun reset(initialFloor: Double = 120.0) {
        noiseFloorRms = initialFloor.coerceIn(minNoiseFloorRms, maxNoiseFloorRms)
        state = State.SILENCE
        candidateSpeechMs = 0L
        totalUtteranceMs = 0L
        trailingSilenceMs = 0L
        utteranceBuffer.reset()
    }

    fun processFrame(pcm16Le: ByteArray, length: Int = pcm16Le.size): VadDecision {
        val sampleCount = (length.coerceAtMost(pcm16Le.size)) / 2
        if (sampleCount <= 0) {
            return VadDecision(
                state = state,
                event = Event.NONE,
                endReason = EndReason.NONE,
                isSpeechActive = state == State.SPEAKING,
                frameRms = 0.0,
                noiseFloorRms = noiseFloorRms,
                speechThresholdRms = computeStartThreshold(),
                utteranceMs = totalUtteranceMs
            )
        }

        val frameMs = max(1L, (sampleCount * 1000L) / sampleRateHz)
        val frameRms = computeRms(pcm16Le, sampleCount)
        val startThreshold = computeStartThreshold()
        val keepThreshold = max(minSpeechThresholdRms * 0.8, noiseFloorRms * keepRatio)

        return when (state) {
            State.SILENCE -> {
                if (frameRms >= startThreshold) {
                    state = State.MAYBE_SPEECH
                    candidateSpeechMs = frameMs
                    totalUtteranceMs = frameMs
                    trailingSilenceMs = 0L
                    utteranceBuffer.reset()
                    utteranceBuffer.write(pcm16Le, 0, sampleCount * 2)
                    VadDecision(
                        state = state,
                        event = Event.NONE,
                        endReason = EndReason.NONE,
                        isSpeechActive = false,
                        frameRms = frameRms,
                        noiseFloorRms = noiseFloorRms,
                        speechThresholdRms = startThreshold,
                        utteranceMs = totalUtteranceMs
                    )
                } else {
                    adaptNoiseFloor(frameRms)
                    VadDecision(
                        state = state,
                        event = Event.NONE,
                        endReason = EndReason.NONE,
                        isSpeechActive = false,
                        frameRms = frameRms,
                        noiseFloorRms = noiseFloorRms,
                        speechThresholdRms = computeStartThreshold(),
                        utteranceMs = 0L
                    )
                }
            }

            State.MAYBE_SPEECH -> {
                if (frameRms >= keepThreshold) {
                    candidateSpeechMs += frameMs
                    totalUtteranceMs += frameMs
                    utteranceBuffer.write(pcm16Le, 0, sampleCount * 2)
                    if (candidateSpeechMs >= minSpeechMs) {
                        state = State.SPEAKING
                        trailingSilenceMs = 0L
                        VadDecision(
                            state = state,
                            event = Event.SPEECH_STARTED,
                            endReason = EndReason.NONE,
                            isSpeechActive = true,
                            frameRms = frameRms,
                            noiseFloorRms = noiseFloorRms,
                            speechThresholdRms = keepThreshold,
                            utteranceMs = totalUtteranceMs
                        )
                    } else {
                        VadDecision(
                            state = state,
                            event = Event.NONE,
                            endReason = EndReason.NONE,
                            isSpeechActive = false,
                            frameRms = frameRms,
                            noiseFloorRms = noiseFloorRms,
                            speechThresholdRms = keepThreshold,
                            utteranceMs = totalUtteranceMs
                        )
                    }
                } else {
                    // Transient noise spike shorter than minSpeechMs -> discard & return to silence
                    adaptNoiseFloor(frameRms)
                    resetKeepFloor()
                    VadDecision(
                        state = state,
                        event = Event.NONE,
                        endReason = EndReason.NONE,
                        isSpeechActive = false,
                        frameRms = frameRms,
                        noiseFloorRms = noiseFloorRms,
                        speechThresholdRms = computeStartThreshold(),
                        utteranceMs = 0L
                    )
                }
            }

            State.SPEAKING -> {
                totalUtteranceMs += frameMs
                utteranceBuffer.write(pcm16Le, 0, sampleCount * 2)

                if (totalUtteranceMs >= maxUtteranceMs) {
                    val bytes = utteranceBuffer.toByteArray()
                    val duration = totalUtteranceMs
                    resetKeepFloor()
                    return VadDecision(
                        state = State.SILENCE,
                        event = Event.UTTERANCE_COMPLETE,
                        endReason = EndReason.MAX_DURATION_CAP,
                        isSpeechActive = false,
                        frameRms = frameRms,
                        noiseFloorRms = noiseFloorRms,
                        speechThresholdRms = computeStartThreshold(),
                        utteranceMs = duration,
                        utterancePcm = bytes
                    )
                }

                if (frameRms >= keepThreshold) {
                    trailingSilenceMs = 0L
                    VadDecision(
                        state = state,
                        event = Event.SPEECH_FRAME,
                        endReason = EndReason.NONE,
                        isSpeechActive = true,
                        frameRms = frameRms,
                        noiseFloorRms = noiseFloorRms,
                        speechThresholdRms = keepThreshold,
                        utteranceMs = totalUtteranceMs
                    )
                } else {
                    trailingSilenceMs += frameMs
                    if (trailingSilenceMs >= endSilenceMs) {
                        val bytes = utteranceBuffer.toByteArray()
                        val duration = totalUtteranceMs
                        resetKeepFloor()
                        VadDecision(
                            state = State.SILENCE,
                            event = Event.UTTERANCE_COMPLETE,
                            endReason = EndReason.SILENCE_TIMEOUT,
                            isSpeechActive = false,
                            frameRms = frameRms,
                            noiseFloorRms = noiseFloorRms,
                            speechThresholdRms = computeStartThreshold(),
                            utteranceMs = duration,
                            utterancePcm = bytes
                        )
                    } else {
                        VadDecision(
                            state = state,
                            event = Event.SPEECH_FRAME,
                            endReason = EndReason.NONE,
                            isSpeechActive = true,
                            frameRms = frameRms,
                            noiseFloorRms = noiseFloorRms,
                            speechThresholdRms = keepThreshold,
                            utteranceMs = totalUtteranceMs
                        )
                    }
                }
            }
        }
    }

    private fun computeStartThreshold(): Double =
        max(minSpeechThresholdRms, noiseFloorRms * startRatio)

    private fun adaptNoiseFloor(frameRms: Double) {
        val alpha = if (frameRms > noiseFloorRms) 0.08 else 0.18
        noiseFloorRms = ((1.0 - alpha) * noiseFloorRms + alpha * frameRms)
            .coerceIn(minNoiseFloorRms, maxNoiseFloorRms)
    }

    private fun resetKeepFloor() {
        state = State.SILENCE
        candidateSpeechMs = 0L
        totalUtteranceMs = 0L
        trailingSilenceMs = 0L
        utteranceBuffer.reset()
    }

    companion object {
        fun computeRms(pcm16Le: ByteArray, sampleCount: Int = pcm16Le.size / 2): Double {
            if (sampleCount <= 0) return 0.0
            val bb = ByteBuffer.wrap(pcm16Le, 0, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
            var sumSq = 0.0
            for (i in 0 until sampleCount) {
                val s = bb.short.toDouble()
                sumSq += s * s
            }
            return sqrt(sumSq / sampleCount.toDouble())
        }

        fun shortsToLeBytes(samples: ShortArray): ByteArray {
            val out = ByteArray(samples.size * 2)
            ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)
            return out
        }
    }
}
