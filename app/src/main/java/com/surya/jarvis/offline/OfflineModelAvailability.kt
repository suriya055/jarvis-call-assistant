package com.surya.jarvis.offline

import android.content.Context
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.data.ScreeningEngineMode
import com.surya.jarvis.security.ModelIntegrityVerifier
import java.io.File

/**
 * Checks whether a verified Sherpa-ONNX offline STT model is present and intact in app storage.
 * Prefers custom Jarvis Whisper-Tiny INT8 when installed, falling back to Zipformer EN-20M.
 */
object OfflineModelAvailability {

    const val WHISPER_MODEL_SUBDIR = "stt_models/jarvis-whisper-tiny"
    const val ZIPFORMER_MODEL_SUBDIR = "stt_models/sherpa-zipformer-en-20m"
    const val DEFAULT_STT_THREADS = 2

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

    fun hasVerifiedZipformer(
        filesDir: File,
        zipformerManifest: Map<String, String> = SttModelManifests.SHERPA_ZIPFORMER_EN_20M_INT8
    ): Boolean = ModelIntegrityVerifier.verify(File(filesDir, ZIPFORMER_MODEL_SUBDIR), zipformerManifest).ok

    fun check(context: Context): Status = resolve(context.applicationContext.filesDir)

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
    ): StreamingSttEngine =
        when (kind) {
            EngineKind.ZIPFORMER_EN_20M -> SherpaOnnxSttEngine(numThreads = numThreads)
            EngineKind.WHISPER_TINY, null -> SherpaWhisperSttEngine(
                numThreads = numThreads,
                language = language
            )
        }
}

/**
 * Policy governing when the heavy Whisper-tiny model may stay resident in RAM.
 * Loads only when offline screening mode is active for an actual call and unloads when idle
 * or under critical memory pressure (excluding TRIM_MEMORY_UI_HIDDEN = 20 during active calls).
 */
object OfflineModelLifecyclePolicy {

    enum class TrimAction {
        KEEP,
        UNLOAD_IDLE,
        UNLOAD_AND_FALLBACK
    }

    private const val TRIM_MEMORY_RUNNING_CRITICAL = 15
    private const val TRIM_MEMORY_COMPLETE = 80

    fun shouldLoadModel(
        engineMode: ScreeningEngineMode,
        hasActiveOrRingingCall: Boolean,
        networkAvailable: Boolean = true,
        hasApiKey: Boolean = true
    ): Boolean {
        if (!hasActiveOrRingingCall) return false
        return when (engineMode) {
            ScreeningEngineMode.OFFLINE_AI -> true
            ScreeningEngineMode.AUTO_HYBRID -> !networkAvailable || !hasApiKey
            ScreeningEngineMode.CLOUD_GEMINI,
            ScreeningEngineMode.OFFLINE_MESSAGE_ONLY -> false
        }
    }

    fun onMemoryTrim(
        trimLevel: Int,
        isScreeningActive: Boolean,
        hasLoadedModel: Boolean
    ): TrimAction {
        if (!hasLoadedModel) return TrimAction.KEEP
        if (!isScreeningActive) return TrimAction.UNLOAD_IDLE
        return if (trimLevel == TRIM_MEMORY_RUNNING_CRITICAL || trimLevel >= TRIM_MEMORY_COMPLETE) {
            TrimAction.UNLOAD_AND_FALLBACK
        } else {
            TrimAction.KEEP
        }
    }
}
