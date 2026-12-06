package com.surya.jarvis.security

import com.surya.jarvis.call.PhoneNumberMask
import org.json.JSONObject
import java.io.File

class TranscriptDebugStore(
    val file: File,
    private val encryptLine: ((String) -> String)? = null
) {

    @Synchronized
    fun append(enabled: Boolean, speaker: String, text: String, timestampMs: Long): Boolean {
        if (!enabled || text.isBlank()) return false
        file.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs()) {
                throw IllegalStateException("Could not create private transcript directory")
            }
        }
        val entry = JSONObject()
            .put("timestampMs", timestampMs)
            .put("speaker", speaker)
            .put("text", PhoneNumberMask.maskText(text))
            .toString()
        val line = encryptLine?.invoke(entry) ?: entry
        file.appendText("$line\n", Charsets.UTF_8)
        return true
    }

    @Synchronized
    fun clear() {
        if (file.exists() && !file.delete()) {
            throw IllegalStateException("Could not clear private transcript log")
        }
    }
}
