package com.surya.jarvis

import android.Manifest
import android.provider.CallLog
import com.surya.jarvis.call.CallActionHelper
import com.surya.jarvis.call.CallDirection
import com.surya.jarvis.call.CallLogMerger
import com.surya.jarvis.call.ContactInfo
import com.surya.jarvis.call.ContactNumber
import com.surya.jarvis.call.ContactsLookup
import com.surya.jarvis.call.DeviceCallEntry
import com.surya.jarvis.call.LocalCallSummary
import com.surya.jarvis.call.PermissionAudit
import com.surya.jarvis.cloud.CallCategory
import com.surya.jarvis.security.EncryptedCallLogStore
import com.surya.jarvis.security.EncryptedMessageStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class DialerContactsAndLogsTest {

    private val xorCipher = object : EncryptedMessageStore.MessageCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray =
            ByteArray(plaintext.size) { i -> (plaintext[i].toInt() xor 0x3C).toByte() }

        override fun decrypt(ciphertext: ByteArray): ByteArray =
            ByteArray(ciphertext.size) { i -> (ciphertext[i].toInt() xor 0x3C).toByte() }
    }

    @Test
    fun encryptedCallLogStorePersistsFullNumberEncryptedAndSupportsLegacyFallback() {
        val dir = Files.createTempDirectory("jarvis-full-num-log").toFile()
        try {
            val store = EncryptedCallLogStore(directory = dir, cipher = xorCipher, maxRecords = 10)
            val saved = store.saveRecord(
                timestampMs = 5_000L,
                callerNumber = "+91 98401 22310",
                contactName = "",
                engineMode = "OFFLINE_AI",
                category = "DELIVERY",
                categoryLabel = "Delivery",
                scamFlagged = false,
                scamReason = "",
                outcome = "Screened",
                summary = "Swiggy order, call back 9840122310",
                transcriptLines = listOf("Caller: Call 9840122310")
            )

            assertEquals("+91 98401 22310", saved.callerNumber)
            assertEquals("******10", saved.maskedNumber)
            assertEquals("+91 98401 22310", saved.visibleNumber())

            val loaded = store.listRecords()
            assertEquals(1, loaded.size)
            assertEquals("+91 98401 22310", loaded[0].visibleNumber())
            assertTrue(loaded[0].summary.contains("9840122310"))
            assertTrue(loaded[0].transcriptLines[0].contains("9840122310"))

            // Legacy JSON without callerNumber still deserializes and falls back to maskedNumber
            val legacyJson = JSONObject()
                .put("id", "call_1000")
                .put("timestampMs", 1000L)
                .put("maskedNumber", "******99")
                .put("contactName", "")
                .put("engineMode", "OFFLINE_AI")
            val legacy = EncryptedCallLogStore.ScreenedCallRecord.fromJson(legacyJson)
            assertEquals("", legacy.callerNumber)
            assertEquals("******99", legacy.visibleNumber())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun callLogMergerDeduplicatesScreenedCallsRestoresLegacyNumbersAndKeepsDeviceCalls() {
        val screened = listOf(
            EncryptedCallLogStore.ScreenedCallRecord(
                id = "call_1",
                timestampMs = 1_000_000L,
                maskedNumber = "******10",
                contactName = "",
                engineMode = "OFFLINE_AI",
                category = "DELIVERY",
                categoryLabel = "Delivery",
                scamFlagged = false,
                scamReason = "",
                outcome = "Screened",
                summary = "Parcel at gate",
                transcriptLines = listOf("Caller: Zomato"),
                callerNumber = "" // Legacy record without callerNumber
            ),
            EncryptedCallLogStore.ScreenedCallRecord(
                id = "call_2",
                timestampMs = 2_000_000L,
                maskedNumber = "******55",
                contactName = "",
                engineMode = "OFFLINE_AI",
                category = "SCAM",
                categoryLabel = "Scam",
                scamFlagged = true,
                scamReason = "OTP request",
                outcome = "Scam Blocked",
                summary = "Asked for OTP",
                transcriptLines = listOf("Caller: Share OTP"),
                callerNumber = "+919988776655"
            )
        )
        val deviceCalls = listOf(
            DeviceCallEntry(
                id = 10L,
                number = "+919840122310",
                cachedName = "",
                type = CallLog.Calls.INCOMING_TYPE,
                timestampMs = 1_005_000L,
                durationSec = 32L
            ),
            DeviceCallEntry(
                id = 11L,
                number = "+919988776655",
                cachedName = "",
                type = CallLog.Calls.INCOMING_TYPE,
                timestampMs = 2_002_000L,
                durationSec = 14L
            ),
            DeviceCallEntry(
                id = 12L,
                number = "+919789011223",
                cachedName = "Arun",
                type = CallLog.Calls.OUTGOING_TYPE,
                timestampMs = 3_000_000L,
                durationSec = 75L
            )
        )

        val merged = CallLogMerger.merge(screened, deviceCalls)
        assertEquals(3, merged.size)
        // Sorted descending by timestamp
        assertEquals("sys_12", merged[0].id)
        assertEquals(CallDirection.OUTGOING, merged[0].direction)
        assertEquals("+919789011223", merged[0].number)
        assertEquals("Arun", merged[0].contactName)

        assertEquals("call_2", merged[1].id)
        assertEquals("+919988776655", merged[1].number)
        assertEquals(14L, merged[1].durationSec)
        assertTrue(merged[1].scamFlagged)

        // Legacy masked number restored from matching device call log entry
        assertEquals("call_1", merged[2].id)
        assertEquals("+919840122310", merged[2].number)
        assertFalse(merged[2].isLegacyMasked)
        assertEquals(32L, merged[2].durationSec)
    }

    @Test
    fun contactsT9AndDigitSearchMatchesNamesNumbersAndInitials() {
        val arun = ContactInfo(
            displayName = "Arun Kumar",
            number = "+919789011223",
            isInContacts = true,
            isStarred = true,
            contactId = 1L,
            numbers = listOf(ContactNumber("+919789011223", "Mobile"))
        )
        val swiggy = ContactInfo(
            displayName = "Swiggy Support",
            number = "+918044556677",
            isInContacts = true,
            isStarred = false,
            contactId = 2L,
            numbers = listOf(ContactNumber("+918044556677", "Work"))
        )
        val list = listOf(arun, swiggy)

        assertEquals("278658627", ContactsLookup.toT9Digits("Arun Kumar"))
        assertEquals(listOf(arun), ContactsLookup.filterContacts(list, "278"))
        assertEquals(listOf(arun), ContactsLookup.filterContacts(list, "25")) // Initials AK -> 25
        assertEquals(listOf(swiggy), ContactsLookup.filterContacts(list, "8044"))
        assertEquals(listOf(swiggy), ContactsLookup.filterContacts(list, "swiggy"))
    }

    @Test
    fun callActionHelperValidatesCallableNumbersAndFormatsDurationAndInitials() {
        assertTrue(CallActionHelper.isCallableNumber("+91 98401 22310"))
        assertTrue(CallActionHelper.isCallableNumber("*123#"))
        assertFalse(CallActionHelper.isCallableNumber("******10"))
        assertFalse(CallActionHelper.isCallableNumber("Unknown"))
        assertFalse(CallActionHelper.isCallableNumber("   "))

        assertEquals("AK", CallActionHelper.initialsFor("Arun Kumar", ""))
        assertEquals("S", CallActionHelper.initialsFor("Swiggy", ""))
        assertEquals("#", CallActionHelper.initialsFor("", "+919840122310"))

        assertEquals("42s", CallActionHelper.formatDuration(42))
        assertEquals("1m 15s", CallActionHelper.formatDuration(75))
        assertEquals("1h 2m", CallActionHelper.formatDuration(3720))

        val summary = LocalCallSummary.create(
            CallCategory.PERSONAL,
            listOf("Call me back at 9840122310")
        )
        assertTrue(summary.contains("9840122310"))
    }

    @Test
    fun permissionAuditExcludesUnusedWriteContactsAndKeepsReadCallLog() {
        assertFalse(
            "WRITE_CONTACTS is unused and must not be requested",
            Manifest.permission.WRITE_CONTACTS in PermissionAudit.RUNTIME_PERMISSIONS
        )
        assertTrue(
            "READ_CALL_LOG is required for Dialer & Recents call history",
            Manifest.permission.READ_CALL_LOG in PermissionAudit.RUNTIME_PERMISSIONS
        )
    }
}
