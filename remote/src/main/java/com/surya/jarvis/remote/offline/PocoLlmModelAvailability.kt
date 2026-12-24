package com.surya.jarvis.remote.offline

import android.content.Context
import java.io.File
import java.io.RandomAccessFile

/**
 * Discovers GGUF local LLM models across BOTH:
 * 1) Internal `context.filesDir/llm_models/`
 * 2) App external files `context.getExternalFilesDir(null)/llm_models/`
 *    so `.gguf` files can be pushed directly via `adb push` into
 *    `/sdcard/Android/data/com.surya.jarvis.remote/files/llm_models/` on locked Android 16.
 */
object PocoLlmModelAvailability {

    const val LLM_MODELS_SUBDIR = "llm_models"
    const val DEFAULT_MIN_GGUF_BYTES = 10L * 1024L * 1024L // 10 MB sanity floor
    private val GGUF_MAGIC = byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte())

    data class Status(
        val ready: Boolean,
        val modelFile: File? = null,
        val modelName: String = "",
        val sizeMb: Long = 0L,
        val detail: String
    )

    fun candidateRoots(context: Context): List<File> {
        val appCtx = context.applicationContext
        return listOfNotNull(appCtx.filesDir, appCtx.getExternalFilesDir(null)).distinctBy { it.absolutePath }
    }

    fun ensureModelDirectories(context: Context) {
        for (root in candidateRoots(context)) {
            runCatching { File(root, LLM_MODELS_SUBDIR).mkdirs() }
        }
    }

    fun check(context: Context): Status = resolveAcrossRoots(candidateRoots(context))

    fun listAllCandidates(
        context: Context,
        minBytes: Long = DEFAULT_MIN_GGUF_BYTES
    ): List<Status> = listAllAcrossRoots(candidateRoots(context), minBytes)

    fun listAllAcrossRoots(
        roots: List<File>,
        minBytes: Long = DEFAULT_MIN_GGUF_BYTES
    ): List<Status> {
        val valid = mutableListOf<File>()
        for (root in roots) {
            val dir = File(root, LLM_MODELS_SUBDIR)
            if (!dir.exists() || !dir.isDirectory) continue
            val files = dir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
            for (file in files) {
                if (!file.isFile || !file.name.endsWith(".gguf", ignoreCase = true)) continue
                if (file.length() < minBytes || !hasGgufMagic(file)) continue
                valid += file
            }
        }
        return valid
            .distinctBy { it.absolutePath }
            .sortedBy { preferenceScore(it.name) }
            .map { selected ->
                val sizeMb = (selected.length() / (1024L * 1024L)).coerceAtLeast(1L)
                Status(
                    ready = true,
                    modelFile = selected,
                    modelName = selected.name,
                    sizeMb = sizeMb,
                    detail = "LLM: READY (${selected.name}, $sizeMb MB)"
                )
            }
    }

    fun resolveAcrossRoots(
        roots: List<File>,
        minBytes: Long = DEFAULT_MIN_GGUF_BYTES
    ): Status {
        val validCandidates = mutableListOf<File>()
        var invalidHint: String? = null

        for (root in roots) {
            val dir = File(root, LLM_MODELS_SUBDIR)
            if (!dir.exists() || !dir.isDirectory) continue
            val files = dir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
            for (file in files) {
                if (!file.isFile || !file.name.endsWith(".gguf", ignoreCase = true)) continue
                if (file.length() < minBytes) {
                    invalidHint = "${file.name} too small (${file.length()} B)"
                    continue
                }
                if (!hasGgufMagic(file)) {
                    invalidHint = "${file.name} invalid GGUF header"
                    continue
                }
                validCandidates += file
            }
        }

        if (validCandidates.isNotEmpty()) {
            val selected = validCandidates.minByOrNull { preferenceScore(it.name) } ?: validCandidates.first()
            val sizeMb = (selected.length() / (1024L * 1024L)).coerceAtLeast(1L)
            return Status(
                ready = true,
                modelFile = selected,
                modelName = selected.name,
                sizeMb = sizeMb,
                detail = "LLM: READY (${selected.name}, $sizeMb MB)"
            )
        }

        val fallbackMsg = if (invalidHint != null) {
            "LLM: Not installed ($invalidHint) — using rule-based fallback"
        } else {
            "LLM: Not installed — using rule-based fallback"
        }
        return Status(
            ready = false,
            modelFile = null,
            modelName = "",
            sizeMb = 0L,
            detail = fallbackMsg
        )
    }

    private fun preferenceScore(fileName: String): Int {
        val lower = fileName.lowercase()
        return when {
            "jarvis-fast" in lower -> 0
            "qwen3-0.6b" in lower && "q4" in lower -> 1
            "qwen2.5-0.5b" in lower && "q4" in lower -> 2
            "0.5b" in lower || "0.6b" in lower -> 3
            "gemma-3-1b" in lower && "q4_k_m" in lower -> 4
            "qwen2.5-1.5b" in lower && "q4" in lower -> 5
            else -> 6
        }
    }

    fun hasGgufMagic(file: File): Boolean {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() < 4L) return false
                val hdr = ByteArray(4)
                raf.readFully(hdr)
                hdr.contentEquals(GGUF_MAGIC)
            }
        } catch (_: Throwable) {
            false
        }
    }
}
