package com.surya.jarvis.remote.offline

import android.content.Context
import com.surya.jarvis.remote.audio.CharonSentenceBank
import java.io.File

/**
 * Discovers fast offline Piper VITS neural TTS models (`vits-piper-en_US-ryan-medium`)
 * and ensures both `charon_bank/` and `vits-piper-en_US-ryan-medium/` exist under BOTH:
 * 1) Internal `context.filesDir/tts_models/`
 * 2) App external files `context.getExternalFilesDir(null)/tts_models/`
 *    (allows direct `adb push` into `/sdcard/Android/data/com.surya.jarvis.remote/files/tts_models/`
 *    on locked Android 16 without APK bloat).
 */
object PocoTtsModelAvailability {

    const val TTS_MODELS_SUBDIR = "tts_models"
    const val PIPER_RYAN_SUBDIR = "tts_models/vits-piper-en_US-ryan-medium"
    const val DEFAULT_MIN_MODEL_BYTES = 10L * 1024L * 1024L

    data class Status(
        val ready: Boolean,
        val modelDir: File? = null,
        val modelFile: File? = null,
        val tokensFile: File? = null,
        val dataDir: File? = null,
        val lexiconPath: String = "",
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
            runCatching { File(root, PIPER_RYAN_SUBDIR).mkdirs() }
            runCatching { File(root, CharonSentenceBank.CHARON_BANK_SUBDIR).mkdirs() }
        }
    }

    fun check(context: Context): Status = resolveAcrossRoots(candidateRoots(context))

    fun resolveAcrossRoots(
        roots: List<File>,
        minModelBytes: Long = DEFAULT_MIN_MODEL_BYTES
    ): Status {
        val candidateDirs = buildList {
            for (root in roots) {
                val base = File(root, TTS_MODELS_SUBDIR)
                if (!base.exists() || !base.isDirectory) continue
                add(File(root, PIPER_RYAN_SUBDIR))
                base.listFiles()
                    ?.filter { it.isDirectory && it.name.contains("piper", ignoreCase = true) }
                    ?.sortedBy { it.name }
                    ?.forEach { add(it) }
            }
        }.distinctBy { it.absolutePath }

        var lastHint: String? = null
        for (dir in candidateDirs) {
            if (!dir.exists() || !dir.isDirectory) continue
            val modelFile = findPiperOnnxModel(dir)
            if (modelFile == null) {
                if (dir.listFiles()?.isNotEmpty() == true) {
                    lastHint = "${dir.name}: missing .onnx model"
                }
                continue
            }
            if (modelFile.length() < minModelBytes) {
                lastHint = "${dir.name}/${modelFile.name} too small (${modelFile.length()} B)"
                continue
            }
            val tokensFile = File(dir, "tokens.txt").takeIf { it.isFile && it.length() > 0L } ?: run {
                lastHint = "${dir.name}: missing tokens.txt"
                continue
            }
            val dataDir = File(dir, "espeak-ng-data").takeIf { it.isDirectory } ?: run {
                lastHint = "${dir.name}: missing espeak-ng-data/"
                continue
            }
            val lexicon = File(dir, "lexicon.txt").takeIf { it.isFile && it.length() > 0L }?.absolutePath.orEmpty()
            val sizeMb = (modelFile.length() / (1024L * 1024L)).coerceAtLeast(1L)
            return Status(
                ready = true,
                modelDir = dir,
                modelFile = modelFile,
                tokensFile = tokensFile,
                dataDir = dataDir,
                lexiconPath = lexicon,
                modelName = dir.name,
                sizeMb = sizeMb,
                detail = "Piper READY (${dir.name}, $sizeMb MB)"
            )
        }

        val detail = if (lastHint != null) {
            "Piper missing ($lastHint) — push to tts_models/"
        } else {
            "Piper not installed — push to tts_models/"
        }
        return Status(ready = false, detail = detail)
    }

    private fun findPiperOnnxModel(dir: File): File? {
        File(dir, "en_US-ryan-medium.onnx").takeIf { it.isFile }?.let { return it }
        File(dir, "model.int8.onnx").takeIf { it.isFile }?.let { return it }
        File(dir, "model.onnx").takeIf { it.isFile }?.let { return it }
        return dir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".onnx", ignoreCase = true) }
            ?.maxByOrNull { it.length() }
    }
}
