package com.surya.jarvis.offline

import android.content.Context
import com.surya.jarvis.security.ModelIntegrityVerifier
import java.io.File

/**
 * Checks whether the verified Sherpa-ONNX offline STT model is present and intact in app storage.
 */
object OfflineModelAvailability {

    data class Status(
        val ready: Boolean,
        val detail: String,
        val modelDir: File
    )

    fun check(context: Context): Status {
        val dir = File(context.applicationContext.filesDir, OfflineSpeechEngine.DEFAULT_MODEL_SUBDIR)
        val result = ModelIntegrityVerifier.verify(dir, SttModelManifests.SHERPA_ZIPFORMER_EN_20M_INT8)
        return if (result.ok) {
            Status(
                ready = true,
                detail = "READY (Sherpa Zipformer EN-20M int8, ${result.verifiedFiles} files SHA-256 verified)",
                modelDir = dir
            )
        } else {
            Status(
                ready = false,
                detail = "UNAVAILABLE (${result.failureReason ?: "not installed"}) — fallback to Message Taker",
                modelDir = dir
            )
        }
    }
}
