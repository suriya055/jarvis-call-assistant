package com.surya.jarvis

import com.surya.jarvis.audio.WavCodec
import com.surya.jarvis.call.CallController
import com.surya.jarvis.cloud.CallCategory
import com.surya.jarvis.data.AppThemeMode
import com.surya.jarvis.security.AppCallerDataCleaner
import com.surya.jarvis.security.EncryptedCallLogStore
import com.surya.jarvis.security.EncryptedMessageStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class Milestone3StoreAndUiTest {

    private val xorCipher = object : EncryptedMessageStore.MessageCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray =
            ByteArray(plaintext.size) { i -> (plaintext[i].toInt() xor 0x3C).toByte() }

        override fun decrypt(ciphertext: ByteArray): ByteArray =
            ByteArray(ciphertext.size) { i -> (ciphertext[i].toInt() xor 0x3C).toByte() }
    }

    @Test
    fun encryptedCallLogStoreEncryptsRecordsMasksNumberAndEnforcesRetention() {
        val dir = Files.createTempDirectory("jarvis-call-log-test").toFile()
        try {
            val store = EncryptedCallLogStore(directory = dir, cipher = xorCipher, maxRecords = 2)
            store.saveRecord(
                timestampMs = 1000L,
                callerNumber = "+919876543210",
                contactName = "",
                engineMode = "OFFLINE_AI",
                category = "DELIVERY",
                categoryLabel = "Delivery",
                scamFlagged = false,
                scamReason = "",
                outcome = "Completed",
                summary = "Amazon courier outside",
                transcriptLines = listOf("Jarvis: Hello", "Caller: Amazon parcel")
            )
            store.saveRecord(
                timestampMs = 2000L,
                callerNumber = "9123456780",
                contactName = "Courier",
                engineMode = "OFFLINE_MESSAGE_ONLY",
                category = "UNKNOWN",
                categoryLabel = "Message",
                scamFlagged = false,
                scamReason = "",
                outcome = "Saved offline message",
                summary = "Offline voice message (4s)",
                transcriptLines = listOf("Jarvis: Greeting", "Caller: Audio message"),
                audioFileName = "msg_2000.wav.enc"
            )
            store.saveRecord(
                timestampMs = 3000L,
                callerNumber = "9988776655",
                contactName = "",
                engineMode = "OFFLINE_AI",
                category = "SCAM",
                categoryLabel = "Scam Suspected",
                scamFlagged = true,
                scamReason = "OTP request detected",
                outcome = "Warned & Ended",
                summary = "Caller asked for bank OTP",
                transcriptLines = listOf("Caller: Share OTP")
            )

            // Pruned oldest record file must be deleted on disk; kept file must not expose plaintext
            assertFalse(File(dir, "call_1000.call.enc").exists())
            val rawRecordBytes = File(dir, "call_3000.call.enc").readBytes()
            val rawAscii = String(rawRecordBytes, Charsets.UTF_8)
            assertFalse(rawAscii.contains("Share OTP"))
            assertFalse(rawAscii.contains("9988776655"))

            val records = store.listRecords()
            assertEquals(2, records.size)
            assertEquals("call_3000", records[0].id)
            assertEquals("******55", records[0].maskedNumber)
            assertTrue(records[0].scamFlagged)
            assertEquals("OTP request detected", records[0].scamReason)
            assertNull(records[0].audioFileName)

            assertEquals("call_2000", records[1].id)
            assertEquals("******80", records[1].maskedNumber)
            assertEquals("msg_2000.wav.enc", records[1].audioFileName)

            assertTrue(store.deleteRecord("call_3000"))
            assertFalse(store.deleteRecord("nonexistent"))
            assertEquals(1, store.listRecords().size)

            store.clearAll()
            assertTrue(store.listRecords().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun liveScreeningStateBufferUpdatesPartialLinesCapsHistoryAndResetsCleanly() {
        val buffer = CallController.LiveScreeningStateBuffer(maxLines = 3)

        // Blank transcript lines must be ignored
        assertFalse(
            buffer.upsertTranscript(
                CallController.LiveTranscriptLine(id = 1L, fromJarvis = false, text = "   ", isPartial = true)
            )
        )
        assertTrue(buffer.snapshot().liveTranscripts.isEmpty())

        // Partial bubble update replaces matching line ID instead of duplicating
        assertTrue(
            buffer.upsertTranscript(
                CallController.LiveTranscriptLine(id = 1L, fromJarvis = false, text = "Amazon del", isPartial = true)
            )
        )
        assertTrue(
            buffer.upsertTranscript(
                CallController.LiveTranscriptLine(id = 1L, fromJarvis = false, text = "Amazon delivery at gate", isPartial = false)
            )
        )
        assertEquals(1, buffer.snapshot().liveTranscripts.size)
        assertEquals("Amazon delivery at gate", buffer.snapshot().liveTranscripts[0].text)
        assertFalse(buffer.snapshot().liveTranscripts[0].isPartial)

        // Metadata updates reflect category & scam banner state
        buffer.updateMeta(
            stateLabel = "Asking caller",
            category = CallCategory.DELIVERY,
            scamFlagged = false,
            scamReason = ""
        )
        assertEquals("Asking caller", buffer.snapshot().screeningStateLabel)
        assertEquals(CallCategory.DELIVERY, buffer.snapshot().category)
        assertFalse(buffer.snapshot().scamFlagged)

        // History cap drops oldest lines when exceeding maxLines
        buffer.upsertTranscript(CallController.LiveTranscriptLine(id = 2L, fromJarvis = true, text = "Leave at door", isPartial = false))
        buffer.upsertTranscript(CallController.LiveTranscriptLine(id = 3L, fromJarvis = false, text = "Okay", isPartial = false))
        buffer.upsertTranscript(CallController.LiveTranscriptLine(id = 4L, fromJarvis = true, text = "Thank you", isPartial = false))

        val capped = buffer.snapshot().liveTranscripts
        assertEquals(3, capped.size)
        assertEquals(listOf(2L, 3L, 4L), capped.map { it.id })

        buffer.reset()
        val reset = buffer.snapshot()
        assertTrue(reset.liveTranscripts.isEmpty())
        assertEquals(CallCategory.UNKNOWN, reset.category)
        assertFalse(reset.scamFlagged)
        assertEquals("", reset.scamReason)
    }

    @Test
    fun appThemeModeDefaultsToSystemAndParsesAllOptions() {
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromName(null))
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromName("UNKNOWN"))
        assertEquals(AppThemeMode.LIGHT, AppThemeMode.fromName("LIGHT"))
        assertEquals(AppThemeMode.DARK, AppThemeMode.fromName("DARK"))
    }

    @Test
    fun storageLimitsEnforce90sCap100MbCapAndPairedLogAudioPruning() {
        val root = Files.createTempDirectory("jarvis-paired-storage-test").toFile()
        val msgsDir = File(root, "messages")
        val logsDir = File(root, "call_logs")
        try {
            assertEquals(100L * 1024L * 1024L, EncryptedMessageStore.DEFAULT_MAX_TOTAL_AUDIO_BYTES)
            assertEquals(90, EncryptedMessageStore.MAX_MESSAGE_SECONDS)
            assertEquals(16_000 * 2 * 90, EncryptedMessageStore.DEFAULT_MAX_MESSAGE_PCM_BYTES)

            val msgStore = EncryptedMessageStore(
                directory = msgsDir,
                cipher = xorCipher,
                maxMessages = 20,
                maxTotalAudioBytes = 12_000L, // Small byte cap to test oldest-first byte pruning
                maxMessagePcmBytes = 6_400, // Small cap override sanity check
                pairedCallLogsDir = logsDir
            )
            val logStore = EncryptedCallLogStore(
                directory = logsDir,
                cipher = xorCipher,
                maxRecords = 100,
                pairedMessagesDir = msgsDir
            )

            // 1. Oversized message exceeding maxMessagePcmBytes is capped cleanly
            val oversizedPcm = ByteArray(10_000) { 7 }
            val m1 = msgStore.saveMessage(oversizedPcm, "9111111111", 1000L, "DEFAULT", "ENGLISH_IN")
            assertEquals(200L, m1.durationMs) // 6400 bytes / 32 B/ms = 200 ms
            assertEquals(6_400 + 44, WavCodec.encodePcm16LeWavBytes(ByteArray(6_400)).size)
            logStore.saveRecord(1000L, "9111111111", "", "OFFLINE_AI", "UNKNOWN", "Message", false, "", "Saved", "First", emptyList(), m1.audioFileName)

            // 2. Saving m2 + m3 exceeds 12,000 byte cap -> oldest-first pruning removes m1 audio AND paired call_1000 log!
            val clipPcm = ByteArray(5_000) { 3 }
            val m2 = msgStore.saveMessage(clipPcm, "9222222222", 2000L, "DEFAULT", "ENGLISH_IN")
            logStore.saveRecord(2000L, "9222222222", "", "OFFLINE_AI", "UNKNOWN", "Message", false, "", "Saved", "Second", emptyList(), m2.audioFileName)

            val m3 = msgStore.saveMessage(clipPcm, "9333333333", 3000L, "DEFAULT", "ENGLISH_IN")
            logStore.saveRecord(3000L, "9333333333", "", "OFFLINE_AI", "UNKNOWN", "Message", false, "", "Saved", "Third", emptyList(), m3.audioFileName)

            assertFalse(File(msgsDir, m1.audioFileName).exists())
            assertFalse(File(logsDir, "call_1000.call.enc").exists())
            assertTrue(File(msgsDir, m3.audioFileName).exists())
            assertTrue(File(logsDir, "call_3000.call.enc").exists())

            // 3. Deleting a call log also deletes its paired audio + meta files
            assertTrue(logStore.deleteRecord("call_2000"))
            assertFalse(File(msgsDir, m2.audioFileName).exists())
            assertFalse(File(msgsDir, "msg_2000.meta.enc").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun appCallerDataCleanerRemovesLogsAudioDebugTranscriptsAndDumpWhileKeepingSttModel() {
        val root = Files.createTempDirectory("jarvis-delete-all-test").toFile()
        val filesDir = File(root, "files").apply { mkdirs() }
        val cacheDir = File(root, "cache").apply { mkdirs() }
        try {
            File(filesDir, "call_logs").apply { mkdirs() }.let { File(it, "call_1.call.enc").writeText("enc") }
            File(filesDir, "messages").apply { mkdirs() }.let {
                File(it, "msg_1.wav.enc").writeText("enc")
                File(it, "msg_1.meta.enc").writeText("enc")
            }
            val debugLog = File(filesDir, "debug-transcripts.log").apply { writeText("line1\n") }
            val audioDump = File(filesDir, "audio_lab_capture.wav").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val cachedTts = File(cacheDir, "jarvis_m1_tts_sample.wav").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            val modelFile = File(filesDir, "stt_models/sherpa-zipformer-en-20m/tokens.txt").apply {
                parentFile!!.mkdirs()
                writeText("a 0\n")
            }

            val result = AppCallerDataCleaner.clearAllCallerData(filesDir, cacheDir)
            assertTrue(result.deletedFiles >= 5)
            assertFalse(File(filesDir, "call_logs/call_1.call.enc").exists())
            assertFalse(File(filesDir, "messages/msg_1.wav.enc").exists())
            assertFalse(debugLog.exists())
            assertFalse(audioDump.exists())
            assertFalse(cachedTts.exists())
            assertTrue("Offline STT model must survive Delete All", modelFile.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
