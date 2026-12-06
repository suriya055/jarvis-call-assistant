package com.surya.jarvis.offline

import android.os.Debug
import android.os.SystemClock
import com.surya.jarvis.audio.AudioConfig
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Pure-Kotlin benchmark metrics and Word Error Rate (WER) calculation for Stage 2 STT evaluation.
 */
object SttAccuracy {

    fun normalizeWords(text: String): List<String> =
        text.lowercase()
            .replace(Regex("""[^a-z0-9\u0b80-\u0bff\s]+"""), " ")
            .trim()
            .split(Regex("""\s+"""))
            .filter { it.isNotEmpty() }

    fun wordErrorRate(reference: String, hypothesis: String): Double {
        val ref = normalizeWords(reference)
        val hyp = normalizeWords(hypothesis)
        if (ref.isEmpty()) return if (hyp.isEmpty()) 0.0 else 1.0

        val prev = IntArray(hyp.size + 1) { it }
        val curr = IntArray(hyp.size + 1)
        for (i in 1..ref.size) {
            curr[0] = i
            for (j in 1..hyp.size) {
                val cost = if (ref[i - 1] == hyp[j - 1]) 0 else 1
                curr[j] = min(
                    min(curr[j - 1] + 1, prev[j] + 1),
                    prev[j - 1] + cost
                )
            }
            System.arraycopy(curr, 0, prev, 0, curr.size)
        }
        return prev[hyp.size].toDouble() / ref.size.toDouble()
    }
}

data class SttFixture(
    val label: String,
    val samples16k: ShortArray,
    val referenceText: String
)

data class SttSampleResult(
    val label: String,
    val audioDurationMs: Long,
    val decodeMs: Long,
    val finalizeMs: Long,
    val firstPartialAudioMs: Long?,
    val rtf: Double,
    val wer: Double,
    val transcript: String
)

data class SttEngineBenchmarkReport(
    val engineName: String,
    val initMs: Long,
    val pssBeforeKb: Int,
    val pssAfterLoadKb: Int,
    val pssPeakKb: Int,
    val avgRtf: Double,
    val avgFinalizeMs: Long,
    val avgWer: Double,
    val samples: List<SttSampleResult>
)

object SttBenchmarkRunner {

    fun run(
        engine: StreamingSttEngine,
        modelDir: File,
        fixtures: List<SttFixture>,
        memoryReaderKb: () -> Int = ::readProcessPssKb,
        nowMs: () -> Long = SystemClock::elapsedRealtime
    ): SttEngineBenchmarkReport {
        val pssBefore = memoryReaderKb()
        val initStart = nowMs()
        engine.init(modelDir)
        val initMs = (nowMs() - initStart).coerceAtLeast(0L)
        val pssAfterLoad = memoryReaderKb()
        var pssPeak = maxOf(pssBefore, pssAfterLoad)

        val results = mutableListOf<SttSampleResult>()
        try {
            for (fixture in fixtures) {
                engine.resetStream()
                val audioDurationMs = (fixture.samples16k.size * 1_000L) / AudioConfig.SAMPLE_RATE_HZ
                val pcmBytes = ByteArray(fixture.samples16k.size * 2)
                ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
                    .asShortBuffer()
                    .put(fixture.samples16k)

                var offset = 0
                var decodeTotalMs = 0L
                var firstPartialAudioMs: Long? = null
                val assembledParts = StringBuilder()

                while (offset < pcmBytes.size) {
                    val chunkBytes = minOf(AudioConfig.FRAME_BYTES_16K_MONO, pcmBytes.size - offset)
                    val chunk = pcmBytes.copyOfRange(offset, offset + chunkBytes)
                    val chunkAudioMs = ((offset + chunkBytes) / 2L * 1_000L) / AudioConfig.SAMPLE_RATE_HZ

                    val t0 = nowMs()
                    val update = engine.acceptPcm16k(chunk, chunk.size)
                    decodeTotalMs += (nowMs() - t0).coerceAtLeast(0L)

                    if (update != null && update.text.isNotBlank()) {
                        if (firstPartialAudioMs == null) {
                            firstPartialAudioMs = chunkAudioMs
                        }
                        if (update.isEndpoint) {
                            if (assembledParts.isNotEmpty()) assembledParts.append(' ')
                            assembledParts.append(update.text.trim())
                        }
                    }
                    offset += chunkBytes
                }

                val finStart = nowMs()
                val tail = engine.finalizeUtterance().trim()
                val finalizeMs = (nowMs() - finStart).coerceAtLeast(0L)
                decodeTotalMs += finalizeMs

                if (tail.isNotEmpty()) {
                    if (assembledParts.isNotEmpty()) assembledParts.append(' ')
                    assembledParts.append(tail)
                }
                val finalTranscript = assembledParts.toString().trim()
                pssPeak = maxOf(pssPeak, memoryReaderKb())

                val rtf = if (audioDurationMs > 0L) decodeTotalMs.toDouble() / audioDurationMs.toDouble() else 0.0
                val wer = SttAccuracy.wordErrorRate(fixture.referenceText, finalTranscript)
                results += SttSampleResult(
                    label = fixture.label,
                    audioDurationMs = audioDurationMs,
                    decodeMs = decodeTotalMs,
                    finalizeMs = finalizeMs,
                    firstPartialAudioMs = firstPartialAudioMs,
                    rtf = rtf,
                    wer = wer,
                    transcript = finalTranscript
                )
            }
        } finally {
            engine.release()
        }

        val avgRtf = if (results.isEmpty()) 0.0 else results.map { it.rtf }.average()
        val avgFinalize = if (results.isEmpty()) 0L else results.map { it.finalizeMs }.average().toLong()
        val avgWer = if (results.isEmpty()) 0.0 else results.map { it.wer }.average()

        return SttEngineBenchmarkReport(
            engineName = engine.name,
            initMs = initMs,
            pssBeforeKb = pssBefore,
            pssAfterLoadKb = pssAfterLoad,
            pssPeakKb = pssPeak,
            avgRtf = avgRtf,
            avgFinalizeMs = avgFinalize,
            avgWer = avgWer,
            samples = results
        )
    }

    private fun readProcessPssKb(): Int {
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        return info.totalPss
    }
}
