package com.surya.jarvis.remote.offline

import com.surya.jarvis.shared.protocol.ProtocolConstants
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Adaptive-noise-floor energy VAD operating on 16 kHz mono PCM16 frames for POCO offline STT.
 */
class PocoEnergyVad(
    private val sampleRateHz: Int = ProtocolConstants.SAMPLE_RATE_HZ,
    private val minSpeechMs: Long = 340L,
    private val endSilenceMs: Long = 750L,
    private val maxUtteranceMs: Long = 12_000L,
    initialNoiseFloorRms: Double = 120.0,
    private val minNoiseFloorRms: Double = 60.0,
    private val maxNoiseFloorRms: Double = 2_500.0,
    private val startRatio: Double = 2.6,
    private val keepRatio: Double = 2.0,
    private val minSpeechThresholdRms: Double = 260.0
) {

    enum class State { SILENCE, MAYBE_SPEECH, SPEAKING }
    enum class Event { NONE, SPEECH_STARTED, SPEECH_FRAME, UTTERANCE_COMPLETE }

    data class VadDecision(
        val state: State,
        val event: Event,
        val isSpeechActive: Boolean,
        val utterancePcm: ByteArray? = null
    )

    var noiseFloorRms: Double = initialNoiseFloorRms.coerceIn(minNoiseFloorRms, maxNoiseFloorRms)
        private set

    var state: State = State.SILENCE
        private set

    private var candidateSpeechMs: Long = 0L
    private var totalUtteranceMs: Long = 0L
    private var trailingSilenceMs: Long = 0L
    private val preRollFrames = ArrayDeque<ByteArray>()
    private val utteranceBuffer = ByteArrayOutputStream()

    fun reset(initialFloor: Double = 120.0) {
        noiseFloorRms = initialFloor.coerceIn(minNoiseFloorRms, maxNoiseFloorRms)
        resetKeepFloor()
    }

    fun processFrame(pcm16Le: ByteArray, length: Int = pcm16Le.size): VadDecision {
        val sampleCount = (length.coerceAtMost(pcm16Le.size)) / 2
        if (sampleCount <= 0) {
            return VadDecision(state, Event.NONE, state == State.SPEAKING)
        }

        val frameMs = max(1L, (sampleCount * 1000L) / sampleRateHz)
        val frameRms = computeRms(pcm16Le, sampleCount)
        val startThreshold = max(minSpeechThresholdRms, noiseFloorRms * startRatio)
        val keepThreshold = max(minSpeechThresholdRms * 0.8, noiseFloorRms * keepRatio)

        return when (state) {
            State.SILENCE -> {
                if (frameRms >= startThreshold) {
                    state = State.MAYBE_SPEECH
                    candidateSpeechMs = frameMs
                    trailingSilenceMs = 0L
                    utteranceBuffer.reset()
                    var preRollMs = 0L
                    for (pre in preRollFrames) {
                        utteranceBuffer.write(pre, 0, pre.size)
                        preRollMs += max(1L, ((pre.size / 2) * 1000L) / sampleRateHz)
                    }
                    preRollFrames.clear()
                    totalUtteranceMs = preRollMs + frameMs
                    utteranceBuffer.write(pcm16Le, 0, sampleCount * 2)
                    VadDecision(state, Event.NONE, false)
                } else {
                    adaptNoiseFloor(frameRms)
                    appendPreRoll(pcm16Le, sampleCount * 2)
                    VadDecision(state, Event.NONE, false)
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
                        VadDecision(state, Event.SPEECH_STARTED, true)
                    } else {
                        VadDecision(state, Event.NONE, false)
                    }
                } else {
                    adaptNoiseFloor(frameRms)
                    resetKeepFloor()
                    VadDecision(state, Event.NONE, false)
                }
            }

            State.SPEAKING -> {
                totalUtteranceMs += frameMs
                utteranceBuffer.write(pcm16Le, 0, sampleCount * 2)

                if (totalUtteranceMs >= maxUtteranceMs) {
                    val bytes = utteranceBuffer.toByteArray()
                    resetKeepFloor()
                    return VadDecision(State.SILENCE, Event.UTTERANCE_COMPLETE, false, bytes)
                }

                if (frameRms >= keepThreshold) {
                    trailingSilenceMs = 0L
                    VadDecision(state, Event.SPEECH_FRAME, true)
                } else {
                    trailingSilenceMs += frameMs
                    if (trailingSilenceMs >= endSilenceMs) {
                        val bytes = utteranceBuffer.toByteArray()
                        resetKeepFloor()
                        VadDecision(State.SILENCE, Event.UTTERANCE_COMPLETE, false, bytes)
                    } else {
                        VadDecision(state, Event.SPEECH_FRAME, true)
                    }
                }
            }
        }
    }

    private fun adaptNoiseFloor(frameRms: Double) {
        val alpha = if (frameRms > noiseFloorRms) 0.08 else 0.18
        noiseFloorRms = ((1.0 - alpha) * noiseFloorRms + alpha * frameRms)
            .coerceIn(minNoiseFloorRms, maxNoiseFloorRms)
    }

    private fun appendPreRoll(pcm16Le: ByteArray, byteCount: Int) {
        if (preRollFrames.size >= PRE_ROLL_FRAME_COUNT) {
            preRollFrames.removeFirst()
        }
        preRollFrames.addLast(pcm16Le.copyOf(byteCount))
    }

    private fun resetKeepFloor() {
        state = State.SILENCE
        candidateSpeechMs = 0L
        totalUtteranceMs = 0L
        trailingSilenceMs = 0L
        preRollFrames.clear()
        utteranceBuffer.reset()
    }

    companion object {
        private const val PRE_ROLL_FRAME_COUNT = 5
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
    }
}
