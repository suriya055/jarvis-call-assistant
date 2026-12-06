package com.surya.jarvis

import com.surya.jarvis.call.CallController
import com.surya.jarvis.cloud.CallCategory
import com.surya.jarvis.data.AppThemeMode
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
}
