package com.surya.jarvis.remote.security

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Stores screened call logs & transcripts locally on POCO encrypted with Android Keystore AES-GCM.
 */
class EncryptedRemoteCallLogStore(
    private val directory: File,
    private val cipher: RemoteLogCipher = KeystoreRemoteLogCipher,
    private val maxRecords: Int = DEFAULT_MAX_RECORDS
) {

    interface RemoteLogCipher {
        fun encrypt(plain: ByteArray): ByteArray
        fun decrypt(cipherBytes: ByteArray): ByteArray?
    }

    object KeystoreRemoteLogCipher : RemoteLogCipher {
        override fun encrypt(plain: ByteArray): ByteArray = KeystoreCrypto.encryptBytes(plain)
        override fun decrypt(cipherBytes: ByteArray): ByteArray? = KeystoreCrypto.decryptBytes(cipherBytes)
    }

    data class ScreenedRemoteCallRecord(
        val id: String,
        val timestampMs: Long,
        val callId: String,
        val callerDisplay: String,
        val callerNumberMasked: String,
        val engineUsed: String,
        val category: String,
        val categoryLabel: String,
        val scamFlagged: Boolean,
        val scamReason: String,
        val outcome: String,
        val summary: String,
        val durationSec: Long,
        val transcriptLines: List<String>
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("timestampMs", timestampMs)
            .put("callId", callId)
            .put("callerDisplay", callerDisplay)
            .put("callerNumberMasked", callerNumberMasked)
            .put("engineUsed", engineUsed)
            .put("category", category)
            .put("categoryLabel", categoryLabel)
            .put("scamFlagged", scamFlagged)
            .put("scamReason", scamReason)
            .put("outcome", outcome)
            .put("summary", summary)
            .put("durationSec", durationSec)
            .put("transcriptLines", JSONArray(transcriptLines))

        companion object {
            fun fromJson(obj: JSONObject): ScreenedRemoteCallRecord {
                val arr = obj.optJSONArray("transcriptLines")
                val lines = buildList {
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            add(arr.optString(i, ""))
                        }
                    }
                }
                return ScreenedRemoteCallRecord(
                    id = obj.getString("id"),
                    timestampMs = obj.optLong("timestampMs", 0L),
                    callId = obj.optString("callId", ""),
                    callerDisplay = obj.optString("callerDisplay", "Unknown"),
                    callerNumberMasked = obj.optString("callerNumberMasked", "Unknown"),
                    engineUsed = obj.optString("engineUsed", "AUTO_HYBRID"),
                    category = obj.optString("category", "UNKNOWN"),
                    categoryLabel = obj.optString("categoryLabel", "Screening"),
                    scamFlagged = obj.optBoolean("scamFlagged", false),
                    scamReason = obj.optString("scamReason", ""),
                    outcome = obj.optString("outcome", "Completed"),
                    summary = obj.optString("summary", ""),
                    durationSec = obj.optLong("durationSec", 0L),
                    transcriptLines = lines
                )
            }
        }
    }

    @Synchronized
    fun saveRecord(
        timestampMs: Long,
        callId: String,
        callerDisplay: String,
        callerNumberMasked: String,
        engineUsed: String,
        category: String,
        categoryLabel: String,
        scamFlagged: Boolean,
        scamReason: String,
        outcome: String,
        summary: String,
        durationSec: Long,
        transcriptLines: List<String>
    ): ScreenedRemoteCallRecord {
        if (!directory.exists() && !directory.mkdirs()) {
            throw IllegalStateException("Could not create remote call log directory")
        }
        val uniqueSuffix = UUID.randomUUID().toString().take(6)
        val id = "rcall_${timestampMs}_$uniqueSuffix"
        val record = ScreenedRemoteCallRecord(
            id = id,
            timestampMs = timestampMs,
            callId = callId,
            callerDisplay = callerDisplay.ifBlank { "Unknown" },
            callerNumberMasked = callerNumberMasked.ifBlank { "Unknown" },
            engineUsed = engineUsed,
            category = category,
            categoryLabel = categoryLabel,
            scamFlagged = scamFlagged,
            scamReason = scamReason,
            outcome = outcome,
            summary = summary,
            durationSec = durationSec.coerceAtLeast(0L),
            transcriptLines = transcriptLines
        )
        val encrypted = cipher.encrypt(record.toJson().toString().toByteArray(Charsets.UTF_8))
        File(directory, "$id.rcall.enc").writeBytes(encrypted)
        pruneOldestIfNeeded()
        return record
    }

    @Synchronized
    fun listRecords(): List<ScreenedRemoteCallRecord> {
        if (!directory.exists()) return emptyList()
        return directory.listFiles { _, name -> name.endsWith(".rcall.enc") }
            ?.sortedByDescending { it.name }
            ?.mapNotNull { file ->
                val plain = cipher.decrypt(file.readBytes()) ?: return@mapNotNull null
                try {
                    ScreenedRemoteCallRecord.fromJson(JSONObject(String(plain, Charsets.UTF_8)))
                } catch (_: Exception) {
                    null
                }
            }
            .orEmpty()
    }

    @Synchronized
    fun clearAll() {
        if (!directory.exists()) return
        directory.listFiles { _, name -> name.endsWith(".rcall.enc") }?.forEach { it.delete() }
    }

    private fun pruneOldestIfNeeded() {
        val files = directory.listFiles { _, name -> name.endsWith(".rcall.enc") }
            ?.sortedByDescending { it.name }
            ?: return
        if (files.size <= maxRecords) return
        files.drop(maxRecords).forEach { it.delete() }
    }

    companion object {
        const val DEFAULT_MAX_RECORDS = 100

        fun defaultForContext(context: Context): EncryptedRemoteCallLogStore =
            EncryptedRemoteCallLogStore(File(context.applicationContext.filesDir, "remote_call_logs"))
    }
}
