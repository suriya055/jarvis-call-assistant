package com.surya.jarvis.security

import java.io.File

/**
 * Deletes all app-stored caller data (call logs, encrypted voice messages, debug transcripts,
 * and diagnostic audio dumps) while keeping the Android Keystore key, offline STT model,
 * and user settings intact (the Keystore key is removed automatically on app uninstall).
 */
object AppCallerDataCleaner {

    data class CleanupResult(
        val deletedFiles: Int
    )

    private val CALLER_FILE_EXTENSIONS = setOf("wav", "pcm", "log", "enc")

    fun clearAllCallerData(filesDir: File, cacheDir: File? = null): CleanupResult {
        var count = 0

        val logsDir = File(filesDir, "call_logs")
        count += deleteDirectoryContents(logsDir)

        val msgsDir = File(filesDir, "messages")
        count += deleteDirectoryContents(msgsDir)

        val debugLog = File(filesDir, "debug-transcripts.log")
        if (debugLog.exists()) {
            TranscriptDebugStore(debugLog).clear()
            count++
        }

        val audioDump = File(filesDir, "audio_lab_capture.wav")
        if (audioDump.exists() && audioDump.delete()) count++

        count += deleteMatchingTopLevelFiles(filesDir)
        if (cacheDir != null) {
            count += deleteMatchingTopLevelFiles(cacheDir)
        }

        return CleanupResult(deletedFiles = count)
    }

    private fun deleteDirectoryContents(dir: File): Int {
        if (!dir.exists()) return 0
        var removed = 0
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.delete()) removed++
        }
        return removed
    }

    private fun deleteMatchingTopLevelFiles(dir: File): Int {
        if (!dir.exists()) return 0
        var removed = 0
        dir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val ext = file.extension.lowercase()
            if (ext in CALLER_FILE_EXTENSIONS && file.delete()) {
                removed++
            }
        }
        return removed
    }
}
