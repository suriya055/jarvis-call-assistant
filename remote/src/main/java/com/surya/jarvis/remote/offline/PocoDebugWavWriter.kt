package com.surya.jarvis.remote.offline

import com.surya.jarvis.shared.protocol.ProtocolConstants
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Rolling debug WAV dumper that writes the last N VAD-segmented caller utterances
 * (`16 kHz mono PCM16 LE`) into `debug_stt/` so real PSTN audio quality and VAD cuts
 * can be audited alongside `[STT_FINAL]` logs.
 */
class PocoDebugWavWriter(
    private val debugDir: File?,
    private val maxFilesToKeep: Int = DEFAULT_MAX_FILES,
    private val nowWallMs: () -> Long = { System.currentTimeMillis() }
) {

    data class SavedUtterance(
        val fileName: String,
        val durationMs: Long,
        val rms: Double,
        val peak: Int
    )

    private val seq = AtomicInteger(0)

    fun saveUtterance(pcm16kLe: ByteArray): SavedUtterance {
        val sampleCount = pcm16kLe.size / 2
        val durationMs = (sampleCount * 1_000L) / ProtocolConstants.SAMPLE_RATE_HZ
        val (rms, peak) = computeStats(pcm16kLe, sampleCount)
        val dir = debugDir ?: return SavedUtterance("none", durationMs, rms, peak)

        return runCatching {
            if (!dir.exists()) dir.mkdirs()
            val idx = seq.incrementAndGet()
            val name = "utt_${nowWallMs()}_$idx.wav"
            val target = File(dir, name)
            target.writeBytes(wrapAsPcm16kWav(pcm16kLe))
            pruneOldFiles(dir)
            SavedUtterance(name, durationMs, rms, peak)
        }.getOrElse {
            SavedUtterance("write_err", durationMs, rms, peak)
        }
    }

    private fun pruneOldFiles(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".wav") } ?: return
        if (files.size <= maxFilesToKeep) return
        val sorted = files.sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
        val excess = sorted.size - maxFilesToKeep
        for (i in 0 until excess) {
            runCatching { sorted[i].delete() }
        }
    }

    companion object {
        const val DEBUG_STT_SUBDIR = "debug_stt"
        const val DEFAULT_MAX_FILES = 3

        fun wrapAsPcm16kWav(pcm16kLe: ByteArray): ByteArray {
            val dataSize = pcm16kLe.size
            val out = ByteArray(44 + dataSize)
            val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("RIFF".toByteArray(Charsets.US_ASCII))
            buf.putInt(36 + dataSize)
            buf.put("WAVE".toByteArray(Charsets.US_ASCII))
            buf.put("fmt ".toByteArray(Charsets.US_ASCII))
            buf.putInt(16)
            buf.putShort(1)
            buf.putShort(1)
            buf.putInt(ProtocolConstants.SAMPLE_RATE_HZ)
            buf.putInt(ProtocolConstants.SAMPLE_RATE_HZ * 2)
            buf.putShort(2)
            buf.putShort(16)
            buf.put("data".toByteArray(Charsets.US_ASCII))
            buf.putInt(dataSize)
            System.arraycopy(pcm16kLe, 0, out, 44, dataSize)
            return out
        }

        private fun computeStats(pcm16Le: ByteArray, sampleCount: Int): Pair<Double, Int> {
            if (sampleCount <= 0) return 0.0 to 0
            val sb = ByteBuffer.wrap(pcm16Le, 0, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var sumSq = 0.0
            var peak = 0
            for (i in 0 until sampleCount) {
                val s = sb.get(i).toInt()
                val a = abs(s)
                if (a > peak) peak = a
                sumSq += s.toDouble() * s.toDouble()
            }
            return sqrt(sumSq / sampleCount.toDouble()) to peak
        }
    }
}
