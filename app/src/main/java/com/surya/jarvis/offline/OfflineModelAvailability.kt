package com.surya.jarvis.offline

import android.content.Context
import com.surya.jarvis.security.ModelIntegrityVerifier
import java.io.File

/**
 * Checks whether a verified Sherpa-ONNX offline STT model is present and intact in app storage.
 * Prefers custom Jarvis Whisper-Tiny INT8 when installed, falling back to Zipformer EN-20M.
 */
object OfflineModelAvailability {

    const val WHISPER_MODEL_SUBDIR = "stt_models/jarvis-whisper-tiny"
    const val ZIPFORMER_MODEL_SUBDIR = "stt_models/sherpa-zipformer-en-20m"

    enum class EngineKind {
        WHISPER_TINY,
        ZIPFORMER_EN_20M
    }

    data class Status(
        val ready: Boolean,
        val detail: String,
        val modelDir: File,
        val engineKind: EngineKind? = null
    )

    fun resolve(
        filesDir: File,
        whisperManifest: Map<String, String> = SttModelManifests.JARVIS_WHISPER_TINY_INT8,
        zipformerManifest: Map<String, String> = SttModelManifests.SHERPA_ZIPFORMER_EN_20M_INT8
    ): Status {
        val whisperDir = File(filesDir, WHISPER_MODEL_SUBDIR)
        val whisperResult = ModelIntegrityVerifier.verify(whisperDir, whisperManifest)
        if (whisperResult.ok) {
            return Status(
                ready = true,
                detail = "READY (Jarvis Whisper-Tiny INT8, ${whisperResult.verifiedFiles} files SHA-256 verified)",
                modelDir = whisperDir,
                engineKind = EngineKind.WHISPER_TINY
            )
        }

        val zipformerDir = File(filesDir, ZIPFORMER_MODEL_SUBDIR)
        val zipResult = ModelIntegrityVerifier.verify(zipformerDir, zipformerManifest)
        if (zipResult.ok) {
            return Status(
                ready = true,
                detail = "READY (Sherpa Zipformer EN-20M int8 fallback, ${zipResult.verifiedFiles} files SHA-256 verified)",
                modelDir = zipformerDir,
                engineKind = EngineKind.ZIPFORMER_EN_20M
            )
        }

        return Status(
            ready = false,
            detail = "UNAVAILABLE (Whisper: ${whisperResult.failureReason ?: "not installed"}; " +
                "Zipformer: ${zipResult.failureReason ?: "not installed"}) — fallback to Message Taker",
            modelDir = whisperDir,
            engineKind = null
        )
    }

    fun check(context: Context): Status = resolve(context.applicationContext.filesDir)

    fun createSttEngine(kind: EngineKind?, numThreads: Int = 2): StreamingSttEngine =
        when (kind) {
            EngineKind.ZIPFORMER_EN_20M -> SherpaOnnxSttEngine(numThreads = numThreads)
            EngineKind.WHISPER_TINY, null -> SherpaWhisperSttEngine(numThreads = numThreads)
        }
}
