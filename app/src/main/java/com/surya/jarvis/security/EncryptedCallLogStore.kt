package com.surya.jarvis.security

import com.surya.jarvis.call.PhoneNumberMask
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Stores screened call logs, summaries, and transcripts encrypted with Android Keystore AES-GCM.
 */
class EncryptedCallLogStore(
    private val directory: File,
    private val cipher: EncryptedMessageStore.MessageCipher = EncryptedMessageStore.KeystoreMessageCipher,
    private val maxRecords: Int = DEFAULT_MAX_RECORDS,
    private val pairedMessagesDir: File? = null
) {

    data class ScreenedCallRecord(
        val id: String,
        val timestampMs: Long,
        val maskedNumber: String,
        val contactName: String,
        val engineMode: String,
        val category: String,
        val categoryLabel: String,
        val scamFlagged: Boolean,
        val scamReason: String,
        val outcome: String,
        val summary: String,
        val transcriptLines: List<String>,
        val audioFileName: String? = null,
        val callerNumber: String = ""
    ) {
        fun visibleNumber(): String =
            callerNumber.trim().takeIf { it.isNotBlank() } ?: maskedNumber

        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("timestampMs", timestampMs)
            .put("maskedNumber", maskedNumber)
            .put("callerNumber", callerNumber)
            .put("contactName", contactName)
            .put("engineMode", engineMode)
            .put("category", category)
            .put("categoryLabel", categoryLabel)
            .put("scamFlagged", scamFlagged)
            .put("scamReason", scamReason)
            .put("outcome", outcome)
            .put("summary", summary)
            .put("transcriptLines", JSONArray(transcriptLines))
            .put("audioFileName", audioFileName ?: JSONObject.NULL)

        companion object {
            fun fromJson(obj: JSONObject): ScreenedCallRecord {
                val linesArr = obj.optJSONArray("transcriptLines")
                val lines = buildList {
                    if (linesArr != null) {
                        for (i in 0 until linesArr.length()) {
                            add(linesArr.optString(i))
                        }
                    }
                }
                return ScreenedCallRecord(
                    id = obj.getString("id"),
                    timestampMs = obj.getLong("timestampMs"),
                    maskedNumber = obj.optString("maskedNumber", "Unknown"),
                    contactName = obj.optString("contactName", ""),
                    engineMode = obj.optString("engineMode", "OFFLINE_AI"),
                    category = obj.optString("category", "UNKNOWN"),
                    categoryLabel = obj.optString("categoryLabel", "Screening"),
                    scamFlagged = obj.optBoolean("scamFlagged", false),
                    scamReason = obj.optString("scamReason", ""),
                    outcome = obj.optString("outcome", "Screened"),
                    summary = obj.optString("summary", ""),
                    transcriptLines = lines,
                    audioFileName = obj.optString("audioFileName", "").takeIf { it.isNotBlank() && it != "null" },
                    callerNumber = obj.optString("callerNumber", "").trim()
                )
            }
        }
    }

    @Synchronized
    fun saveRecord(
        timestampMs: Long,
        callerNumber: String,
        contactName: String,
        engineMode: String,
        category: String,
        categoryLabel: String,
        scamFlagged: Boolean,
        scamReason: String,
        outcome: String,
        summary: String,
        transcriptLines: List<String>,
        audioFileName: String? = null
    ): ScreenedCallRecord {
        if (!directory.exists() && !directory.mkdirs()) {
            throw IllegalStateException("Could not create encrypted call log directory")
        }
        val id = "call_$timestampMs"
        val cleanNumber = callerNumber.trim()
        val record = ScreenedCallRecord(
            id = id,
            timestampMs = timestampMs,
            maskedNumber = PhoneNumberMask.maskNumber(cleanNumber).ifBlank { "Unknown" },
            contactName = contactName,
            engineMode = engineMode,
            category = category,
            categoryLabel = categoryLabel,
            scamFlagged = scamFlagged,
            scamReason = scamReason,
            outcome = outcome,
            summary = summary,
            transcriptLines = transcriptLines,
            audioFileName = audioFileName,
            callerNumber = cleanNumber
        )
        val encrypted = cipher.encrypt(record.toJson().toString().toByteArray(Charsets.UTF_8))
        File(directory, "$id.call.enc").writeBytes(encrypted)
        pruneOldestIfNeeded()
        return record
    }

    @Synchronized
    fun listRecords(): List<ScreenedCallRecord> {
        if (!directory.exists()) return emptyList()
        return directory.listFiles { _, name -> name.endsWith(".call.enc") }
            ?.sortedByDescending { it.name }
            ?.mapNotNull { file ->
                val plain = cipher.decrypt(file.readBytes()) ?: return@mapNotNull null
                try {
                    ScreenedCallRecord.fromJson(JSONObject(String(plain, Charsets.UTF_8)))
                } catch (_: Exception) {
                    null
                }
            }
            .orEmpty()
    }

    @Synchronized
    fun deleteRecord(id: String): Boolean {
        val safeName = File("$id.call.enc").name
        if (safeName != "$id.call.enc") return false
        val target = File(directory, safeName)
        val audioFileName = readRecordAudioFileName(target)
        val deleted = target.delete()
        if (deleted && audioFileName != null && pairedMessagesDir != null) {
            EncryptedMessageStore(pairedMessagesDir, cipher = cipher).deleteByAudioFileName(audioFileName, prunePairedLog = false)
        }
        return deleted
    }

    @Synchronized
    fun deleteRecordsByAudioFileNames(audioFileNames: Set<String>): Int {
        if (audioFileNames.isEmpty() || !directory.exists()) return 0
        var removed = 0
        directory.listFiles { _, name -> name.endsWith(".call.enc") }?.forEach { file ->
            val audioName = readRecordAudioFileName(file)
            if (audioName != null && audioName in audioFileNames && file.delete()) {
                removed++
            }
        }
        return removed
    }

    @Synchronized
    fun clearAll() {
        if (!directory.exists()) return
        directory.listFiles()?.forEach { it.delete() }
    }

    private fun readRecordAudioFileName(file: File): String? {
        if (!file.exists()) return null
        val plain = cipher.decrypt(file.readBytes()) ?: return null
        return try {
            ScreenedCallRecord.fromJson(JSONObject(String(plain, Charsets.UTF_8))).audioFileName
        } catch (_: Exception) {
            null
        }
    }

    private fun pruneOldestIfNeeded() {
        val files = directory.listFiles { _, name -> name.endsWith(".call.enc") }
            ?.sortedByDescending { it.name }
            ?: return
        if (files.size <= maxRecords) return
        files.drop(maxRecords).forEach { file ->
            val audioFileName = readRecordAudioFileName(file)
            file.delete()
            if (audioFileName != null && pairedMessagesDir != null) {
                EncryptedMessageStore(pairedMessagesDir, cipher = cipher).deleteByAudioFileName(audioFileName, prunePairedLog = false)
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_RECORDS = 100
    }
}
