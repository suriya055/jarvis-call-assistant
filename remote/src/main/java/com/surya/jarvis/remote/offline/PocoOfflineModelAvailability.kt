package com.surya.jarvis.remote.offline

import android.content.Context
import com.surya.jarvis.shared.model.SpeechLanguage
import java.io.File

/**
 * Resolves verified Sherpa-ONNX offline STT models on POCO across BOTH:
 * 1) Internal `context.filesDir/stt_models/`
 * 2) App external files `context.getExternalFilesDir(null)/stt_models/`
 *    (allows direct `adb push` into `/sdcard/Android/data/com.surya.jarvis.remote/files/stt_models/`
 *    without root or `run-as` on locked HyperOS Android 16 release builds).
 */
object PocoOfflineModelAvailability {

    const val WHISPER_SMALL_MODEL_SUBDIR = "stt_models/sherpa-onnx-whisper-small"
    const val WHISPER_MODEL_SUBDIR = "stt_models/jarvis-whisper-tiny"
    const val ZIPFORMER_MODEL_SUBDIR = "stt_models/sherpa-zipformer-en-20m"
    const val DEFAULT_STT_THREADS = 2
    const val DEFAULT_WHISPER_SMALL_THREADS = 4

    enum class EngineKind {
        WHISPER_SMALL,
        WHISPER_TINY,
        ZIPFORMER_EN_20M
    }

    data class Status(
        val ready: Boolean,
        val detail: String,
        val modelDir: File,
        val engineKind: EngineKind? = null
    )

    fun candidateRoots(context: Context): List<File> {
        val appCtx = context.applicationContext
        return listOfNotNull(appCtx.filesDir, appCtx.getExternalFilesDir(null)).distinctBy { it.absolutePath }
    }

    /**
     * Ensures app-owned `stt_models/<model>` directories exist in internal and external app files
     * so subsequent `adb push` into existing app-owned directories stays readable by this UID
     * on locked Android 16 scoped storage.
     */
    fun ensureModelDirectories(context: Context) {
        for (root in candidateRoots(context)) {
            runCatching { File(root, WHISPER_SMALL_MODEL_SUBDIR).mkdirs() }
            runCatching { File(root, WHISPER_MODEL_SUBDIR).mkdirs() }
            runCatching { File(root, ZIPFORMER_MODEL_SUBDIR).mkdirs() }
        }
    }

    fun resolveAcrossRoots(
        roots: List<File>,
        whisperSmallManifest: Map<String, String> = PocoSttModelManifests.SHERPA_WHISPER_SMALL_INT8,
        whisperManifest: Map<String, String> = PocoSttModelManifests.JARVIS_WHISPER_TINY_INT8,
        zipformerManifest: Map<String, String> = PocoSttModelManifests.SHERPA_ZIPFORMER_EN_20M_INT8
    ): Status {
        var lastFailure = "not installed"
        // 1. Prefer Whisper-Small INT8 (strongest multilingual / Tamil-Tanglish STT)
        for (root in roots) {
            val smallDir = File(root, WHISPER_SMALL_MODEL_SUBDIR)
            val res = PocoModelIntegrityVerifier.verify(smallDir, whisperSmallManifest)
            if (res.ok) {
                return Status(
                    ready = true,
                    detail = "READY: Whisper-Small INT8 (${res.verifiedFiles} files verified)",
                    modelDir = smallDir,
                    engineKind = EngineKind.WHISPER_SMALL
                )
            }
            if (smallDir.exists()) {
                lastFailure = "Whisper-Small: ${res.failureReason}"
            }
        }
        // 2. Fallback to Jarvis Whisper-Tiny INT8
        for (root in roots) {
            val whisperDir = File(root, WHISPER_MODEL_SUBDIR)
            val res = PocoModelIntegrityVerifier.verify(whisperDir, whisperManifest)
            if (res.ok) {
                return Status(
                    ready = true,
                    detail = "READY: Jarvis Whisper-Tiny INT8 (${res.verifiedFiles} files verified)",
                    modelDir = whisperDir,
                    engineKind = EngineKind.WHISPER_TINY
                )
            }
            if (whisperDir.exists()) {
                lastFailure = "Whisper-Tiny: ${res.failureReason}"
            }
        }
        // 3. Fallback to Zipformer EN-20M INT8
        for (root in roots) {
            val zipDir = File(root, ZIPFORMER_MODEL_SUBDIR)
            val res = PocoModelIntegrityVerifier.verify(zipDir, zipformerManifest)
            if (res.ok) {
                return Status(
                    ready = true,
                    detail = "READY: Zipformer EN-20M INT8 (${res.verifiedFiles} files verified)",
                    modelDir = zipDir,
                    engineKind = EngineKind.ZIPFORMER_EN_20M
                )
            }
            if (zipDir.exists()) {
                lastFailure = "Zipformer: ${res.failureReason}"
            }
        }
        val primaryRoot = roots.firstOrNull() ?: File(".")
        return Status(
            ready = false,
            detail = "MISSING ($lastFailure). Push models to external stt_models/",
            modelDir = File(primaryRoot, WHISPER_SMALL_MODEL_SUBDIR),
            engineKind = null
        )
    }

    fun resolve(
        filesDir: File,
        whisperManifest: Map<String, String> = PocoSttModelManifests.JARVIS_WHISPER_TINY_INT8,
        zipformerManifest: Map<String, String> = PocoSttModelManifests.SHERPA_ZIPFORMER_EN_20M_INT8,
        whisperSmallManifest: Map<String, String> = PocoSttModelManifests.SHERPA_WHISPER_SMALL_INT8
    ): Status = resolveAcrossRoots(listOf(filesDir), whisperSmallManifest, whisperManifest, zipformerManifest)

    fun check(context: Context): Status = resolveAcrossRoots(candidateRoots(context))

    /**
     * Copies any verified model folder from app external storage (or public Download/stt_models
     * if accessible) into internal `filesDir/stt_models/` so it persists reliably.
     */
    fun importVerifiedModelsToInternal(context: Context): Status {
        val appCtx = context.applicationContext
        val internalRoot = appCtx.filesDir
        val sourceRoots = buildList {
            appCtx.getExternalFilesDir(null)?.let { add(it) }
            add(File("/sdcard/Download"))
            add(File("/sdcard"))
        }

        val candidates = listOf(
            WHISPER_SMALL_MODEL_SUBDIR to PocoSttModelManifests.SHERPA_WHISPER_SMALL_INT8,
            WHISPER_MODEL_SUBDIR to PocoSttModelManifests.JARVIS_WHISPER_TINY_INT8,
            ZIPFORMER_MODEL_SUBDIR to PocoSttModelManifests.SHERPA_ZIPFORMER_EN_20M_INT8
        )
        for (srcRoot in sourceRoots) {
            for ((subdir, manifest) in candidates) {
                val srcDir = File(srcRoot, subdir)
                val checkSrc = PocoModelIntegrityVerifier.verify(srcDir, manifest)
                if (!checkSrc.ok) continue
                val dstDir = File(internalRoot, subdir)
                dstDir.mkdirs()
                manifest.keys.forEach { rel ->
                    val srcFile = File(srcDir, rel)
                    val dstFile = File(dstDir, rel)
                    srcFile.copyTo(dstFile, overwrite = true)
                }
                val verifiedDst = PocoModelIntegrityVerifier.verify(dstDir, manifest)
                if (verifiedDst.ok) {
                    return check(appCtx)
                }
            }
        }
        return check(appCtx)
    }

    fun whisperLanguageFor(language: SpeechLanguage): String = when (language) {
        SpeechLanguage.ENGLISH_IN -> "en"
        SpeechLanguage.AUTO,
        SpeechLanguage.TAMIL,
        SpeechLanguage.TANGLISH -> ""
    }

    fun createSttEngine(
        kind: EngineKind?,
        numThreads: Int = DEFAULT_STT_THREADS,
        language: String = ""
    ): PocoStreamingSttEngine = when (kind) {
        EngineKind.ZIPFORMER_EN_20M -> PocoZipformerSttEngine(numThreads = numThreads)
        EngineKind.WHISPER_SMALL -> PocoWhisperSttEngine(
            numThreads = maxOf(numThreads, DEFAULT_WHISPER_SMALL_THREADS),
            language = language,
            modelPrefix = "small-",
            expectedManifest = PocoSttModelManifests.SHERPA_WHISPER_SMALL_INT8
        )
        EngineKind.WHISPER_TINY, null -> PocoWhisperSttEngine(
            numThreads = numThreads,
            language = language
        )
    }
}
