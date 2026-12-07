package com.surya.jarvis.security

import com.surya.jarvis.audio.AudioConfig
import com.surya.jarvis.audio.WavCodec
import com.surya.jarvis.call.PhoneNumberMask
import org.json.JSONObject
import java.io.File

/**
 * Persists offline caller voice messages as Android-Keystore-encrypted 16 kHz mono WAV files
 * alongside encrypted metadata with masked phone numbers.
 */
class EncryptedMessageStore(
    private val directory: File,
    private val cipher: MessageCipher = KeystoreMessageCipher,
    private val maxMessages: Int = DEFAULT_MAX_MESSAGES,
    private val maxTotalAudioBytes: Long = DEFAULT_MAX_TOTAL_AUDIO_BYTES,
    private val maxMessagePcmBytes: Int = DEFAULT_MAX_MESSAGE_PCM_BYTES,
    private val pairedCallLogsDir: File? = null
) {

    interface MessageCipher {
        fun encrypt(plaintext: ByteArray): ByteArray
        fun decrypt(ciphertext: ByteArray): ByteArray?
    }

    object KeystoreMessageCipher : MessageCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray = KeystoreCrypto.encryptBytes(plaintext)
        override fun decrypt(ciphertext: ByteArray): ByteArray? = KeystoreCrypto.decryptBytes(ciphertext)
    }

    data class SavedMessage(
        val id: String,
        val timestampMs: Long,
        val maskedNumber: String,
        val durationMs: Long,
        val mode: String,
        val language: String,
        val audioFileName: String
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("timestampMs", timestampMs)
            .put("maskedNumber", maskedNumber)
            .put("durationMs", durationMs)
            .put("mode", mode)
            .put("language", language)
            .put("audioFileName", audioFileName)

        companion object {
            fun fromJson(obj: JSONObject): SavedMessage = SavedMessage(
                id = obj.getString("id"),
                timestampMs = obj.getLong("timestampMs"),
                maskedNumber = obj.optString("maskedNumber", "Unknown"),
                durationMs = obj.optLong("durationMs", 0L),
                mode = obj.optString("mode", "DEFAULT"),
                language = obj.optString("language", "AUTO"),
                audioFileName = obj.getString("audioFileName")
            )
        }
    }

    @Synchronized
    fun saveMessage(
        pcm16kLe: ByteArray,
        callerNumber: String,
        timestampMs: Long,
        mode: String,
        language: String
    ): SavedMessage {
        if (!directory.exists() && !directory.mkdirs()) {
            throw IllegalStateException("Could not create encrypted message directory")
        }
        val cappedLen = minOf(pcm16kLe.size, maxMessagePcmBytes)
        val evenBytes = cappedLen - (cappedLen % 2)
        val boundedPcm = if (evenBytes == pcm16kLe.size) pcm16kLe else pcm16kLe.copyOf(evenBytes)
        val durationMs = (evenBytes / 2L * 1_000L) / AudioConfig.SAMPLE_RATE_HZ
        val id = "msg_${timestampMs}"
        val audioFileName = "$id.wav.enc"
        val metaFileName = "$id.meta.enc"

        val wavBytes = WavCodec.encodePcm16LeWavBytes(boundedPcm)
        File(directory, audioFileName).writeBytes(cipher.encrypt(wavBytes))

        val masked = PhoneNumberMask.maskNumber(callerNumber).ifBlank { "Unknown" }
        val meta = SavedMessage(
            id = id,
            timestampMs = timestampMs,
            maskedNumber = masked,
            durationMs = durationMs,
            mode = mode,
            language = language,
            audioFileName = audioFileName
        )
        File(directory, metaFileName).writeBytes(
            cipher.encrypt(meta.toJson().toString().toByteArray(Charsets.UTF_8))
        )
        pruneOldestIfNeeded()
        return meta
    }

    @Synchronized
    fun listMessages(): List<SavedMessage> {
        if (!directory.exists()) return emptyList()
        return directory.listFiles { _, name -> name.endsWith(".meta.enc") }
            ?.sortedByDescending { it.name }
            ?.mapNotNull { file ->
                val plain = cipher.decrypt(file.readBytes()) ?: return@mapNotNull null
                try {
                    SavedMessage.fromJson(JSONObject(String(plain, Charsets.UTF_8)))
                } catch (_: Exception) {
                    null
                }
            }
            .orEmpty()
    }

    @Synchronized
    fun readDecryptedWavBytes(audioFileName: String): ByteArray? {
        val safeName = File(audioFileName).name
        if (safeName != audioFileName || !safeName.endsWith(".wav.enc")) return null
        val target = File(directory, safeName)
        if (!target.exists()) return null
        return cipher.decrypt(target.readBytes())
    }

    @Synchronized
    fun deleteByAudioFileName(audioFileName: String, prunePairedLog: Boolean = true): Boolean {
        val safeName = File(audioFileName).name
        if (safeName != audioFileName || !safeName.endsWith(".wav.enc")) return false
        val audioDeleted = File(directory, safeName).delete()
        val metaDeleted = File(directory, safeName.removeSuffix(".wav.enc") + ".meta.enc").delete()
        if (prunePairedLog && pairedCallLogsDir != null) {
            EncryptedCallLogStore(pairedCallLogsDir, cipher = cipher).deleteRecordsByAudioFileNames(setOf(safeName))
        }
        return audioDeleted || metaDeleted
    }

    @Synchronized
    fun clearAll() {
        if (!directory.exists()) return
        directory.listFiles()?.forEach { it.delete() }
    }

    private fun pruneOldestIfNeeded() {
        val metaFiles = directory.listFiles { _, name -> name.endsWith(".meta.enc") }
            ?.sortedByDescending { it.name }
            ?: return
        val prunedAudioNames = LinkedHashSet<String>()
        var cumulativeBytes = 0L
        var keptCount = 0

        for (meta in metaFiles) {
            val audioName = meta.name.removeSuffix(".meta.enc") + ".wav.enc"
            val audioFile = File(directory, audioName)
            val audioBytes = if (audioFile.exists()) audioFile.length() else 0L
            val withinCount = keptCount < maxMessages
            val withinBytes = keptCount == 0 || (cumulativeBytes + audioBytes <= maxTotalAudioBytes)
            if (withinCount && withinBytes) {
                keptCount++
                cumulativeBytes += audioBytes
            } else {
                meta.delete()
                audioFile.delete()
                prunedAudioNames += audioName
            }
        }

        if (prunedAudioNames.isNotEmpty() && pairedCallLogsDir != null) {
            EncryptedCallLogStore(pairedCallLogsDir, cipher = cipher).deleteRecordsByAudioFileNames(prunedAudioNames)
        }
    }

    companion object {
        const val MAX_MESSAGE_SECONDS = 90
        const val DEFAULT_MAX_MESSAGE_PCM_BYTES = AudioConfig.SAMPLE_RATE_HZ * 2 * MAX_MESSAGE_SECONDS // 2,880,000 B
        const val DEFAULT_MAX_TOTAL_AUDIO_BYTES = 100L * 1024L * 1024L // 100 MB
        const val DEFAULT_MAX_MESSAGES = 200
    }
}
