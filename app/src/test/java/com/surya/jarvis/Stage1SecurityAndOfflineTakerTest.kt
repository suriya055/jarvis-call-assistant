package com.surya.jarvis

import com.surya.jarvis.audio.WavCodec
import com.surya.jarvis.call.OfflineMessageSessionPolicy
import com.surya.jarvis.call.PermissionAudit
import com.surya.jarvis.call.ScreeningPolicy
import com.surya.jarvis.data.M1PrefsMigration
import com.surya.jarvis.security.CredentialRedactor
import com.surya.jarvis.security.EncryptedMessageStore
import com.surya.jarvis.security.TelIntentSanitizer
import com.surya.jarvis.security.TranscriptDebugStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class Stage1SecurityAndOfflineTakerTest {

    @Test
    fun permissionAuditChecksAllFourPrivilegedPermissions() {
        assertEquals(
            setOf(
                "android.permission.CAPTURE_AUDIO_OUTPUT",
                "android.permission.CALL_PRIVILEGED",
                "android.permission.MODIFY_PHONE_STATE",
                "android.permission.MODIFY_AUDIO_ROUTING"
            ),
            PermissionAudit.PRIVILEGED_PERMISSIONS.toSet()
        )
    }

    @Test
    fun credentialRedactorMasksApiKeysAndHeaders() {
        val raw = "Failed connecting wss://example.com/ws?key=AIzaSyDummySecretValue1234567890&alt=json x-goog-api-key=secret123"
        val redacted = CredentialRedactor.redact(raw)
        assertFalse(redacted.contains("AIzaSyDummySecretValue"))
        assertFalse(redacted.contains("secret123"))
        assertTrue(redacted.contains("[redacted]"))
    }

    @Test
    fun telIntentSanitizerBlocksMmiUssdAndControlCharsWhileKeepingValidNumbers() {
        assertEquals("+919876543210", TelIntentSanitizer.sanitize("tel", "+91 98765-43210").number)
        assertNull(TelIntentSanitizer.sanitize("tel", "+91 98765-43210").rejectedReason)

        val mmi = TelIntentSanitizer.sanitize("tel", "*21*9876543210#")
        assertEquals("", mmi.number)
        assertNotNull(mmi.rejectedReason)

        val ussd = TelIntentSanitizer.sanitize("tel", "*#06#")
        assertEquals("", ussd.number)
        assertNotNull(ussd.rejectedReason)

        val ctrl = TelIntentSanitizer.sanitize("tel", "98765\n43210")
        assertEquals("", ctrl.number)
        assertNotNull(ctrl.rejectedReason)

        assertEquals("", TelIntentSanitizer.sanitize("https", "9876543210").number)
    }

    @Test
    fun encryptedMessageStoreEncryptsAudioAndMasksPhoneNumbersWithRetention() {
        val dir = Files.createTempDirectory("jarvis-msg-store-test").toFile()
        val xorCipher = object : EncryptedMessageStore.MessageCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray =
                ByteArray(plaintext.size) { i -> (plaintext[i].toInt() xor 0x5A).toByte() }

            override fun decrypt(ciphertext: ByteArray): ByteArray =
                ByteArray(ciphertext.size) { i -> (ciphertext[i].toInt() xor 0x5A).toByte() }
        }
        try {
            val store = EncryptedMessageStore(dir, cipher = xorCipher, maxMessages = 2)
            val pcm = ByteArray(3200) { 1 }
            val m1 = store.saveMessage(pcm, "+919876543210", 1000L, "DEFAULT", "ENGLISH_IN")
            store.saveMessage(pcm, "9123456780", 2000L, "DELIVERY", "AUTO")
            val m3 = store.saveMessage(pcm, "9988776655", 3000L, "DEFAULT", "TAMIL")

            val rawAudioBytes = File(dir, m1.audioFileName)
            assertFalse(rawAudioBytes.exists()) // pruned because maxMessages=2

            val m3Raw = File(dir, m3.audioFileName).readBytes()
            val headerPrefix = String(m3Raw.copyOf(4), Charsets.US_ASCII)
            assertFalse("WAV header must not be plaintext on disk", headerPrefix == "RIFF")

            val list = store.listMessages()
            assertEquals(2, list.size)
            assertEquals("******55", list[0].maskedNumber)
            assertEquals("******80", list[1].maskedNumber)

            val decryptedWav = store.readDecryptedWavBytes(m3.audioFileName)!!
            assertArrayEquals(WavCodec.encodePcm16LeWavBytes(pcm), decryptedWav)
            assertNull(store.readDecryptedWavBytes("../escape.wav.enc"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun m1PrefsMigrationDefaultsOfflineTakerOffAndPreservesV1HalfDuplex() {
        val fromV0 = M1PrefsMigration.migrate(storedVersion = 0, halfDuplexEnabled = true)
        assertEquals(M1PrefsMigration.CURRENT_VERSION, fromV0.version)
        assertFalse(fromV0.halfDuplexEnabled)
        assertFalse(fromV0.offlineMessageTakerEnabled)

        val fromV1 = M1PrefsMigration.migrate(storedVersion = 1, halfDuplexEnabled = true)
        assertEquals(M1PrefsMigration.CURRENT_VERSION, fromV1.version)
        assertTrue(fromV1.halfDuplexEnabled)
        assertFalse(fromV1.offlineMessageTakerEnabled)
    }

    @Test
    fun screeningPolicyAllowsOfflineScreeningWithoutNetworkOrApiKey() {
        val autoOffline = ScreeningPolicy.evaluateAutoScreenEligibility(
            autoScreenEnabled = true,
            isEmergency = false,
            isSkippedContact = false,
            contactDisplayName = null,
            hasNetwork = false,
            hasApiKey = false,
            offlineModeEnabled = true
        )
        assertTrue(autoOffline.shouldAutoScreen)

        val autoEmergencyStillBlocked = ScreeningPolicy.evaluateAutoScreenEligibility(
            autoScreenEnabled = true,
            isEmergency = true,
            isSkippedContact = false,
            contactDisplayName = null,
            hasNetwork = false,
            hasApiKey = false,
            offlineModeEnabled = true
        )
        assertFalse(autoEmergencyStillBlocked.shouldAutoScreen)

        val manualOffline = ScreeningPolicy.evaluateManualScreenEligibility(
            hasNetwork = false,
            hasApiKey = false,
            alreadyTakenOver = false,
            offlineModeEnabled = true
        )
        assertTrue(manualOffline.shouldStartScreening)

        val manualAfterTakeOverBlocked = ScreeningPolicy.evaluateManualScreenEligibility(
            hasNetwork = false,
            hasApiKey = false,
            alreadyTakenOver = true,
            offlineModeEnabled = true
        )
        assertFalse(manualAfterTakeOverBlocked.shouldStartScreening)
    }

    @Test
    fun offlineMessagePolicyPromptsOnceOnSilenceAndCompletesAfterCallerUtterance() {
        val silentPolicy = OfflineMessageSessionPolicy(
            initialSilenceTimeoutMs = 8_000L,
            postPromptSilenceTimeoutMs = 6_000L,
            postUtteranceGraceMs = 1_500L
        )
        assertEquals(OfflineMessageSessionPolicy.Action.NONE, silentPolicy.tick(5_000L, false))
        silentPolicy.onGreetingDrained(nowMs = 3_000L)
        assertEquals(OfflineMessageSessionPolicy.Action.NONE, silentPolicy.tick(10_999L, false))
        assertEquals(OfflineMessageSessionPolicy.Action.PLAY_STILL_THERE, silentPolicy.tick(11_000L, false))
        silentPolicy.onStillThereDrained(nowMs = 13_000L)
        assertEquals(OfflineMessageSessionPolicy.Action.NONE, silentPolicy.tick(18_999L, false))
        assertEquals(OfflineMessageSessionPolicy.Action.FINISH_NO_MESSAGE, silentPolicy.tick(19_000L, false))

        val speechPolicy = OfflineMessageSessionPolicy(
            initialSilenceTimeoutMs = 8_000L,
            postPromptSilenceTimeoutMs = 6_000L,
            postUtteranceGraceMs = 1_500L
        )
        speechPolicy.onGreetingDrained(nowMs = 3_000L)
        speechPolicy.onCallerSpeechStarted(nowMs = 4_000L)
        assertEquals(OfflineMessageSessionPolicy.Action.NONE, speechPolicy.tick(7_000L, true))
        speechPolicy.onCallerUtteranceCompleted(nowMs = 7_500L)
        assertEquals(OfflineMessageSessionPolicy.Action.NONE, speechPolicy.tick(8_999L, true))
        assertEquals(OfflineMessageSessionPolicy.Action.FINISH_WITH_MESSAGE, speechPolicy.tick(9_000L, true))
    }

    @Test
    fun transcriptDebugStoreMasksNumbersAndSupportsLineEncryption() {
        val dir = Files.createTempDirectory("jarvis-enc-transcript-test").toFile()
        try {
            val store = TranscriptDebugStore(
                file = File(dir, "debug-transcripts.log"),
                encryptLine = { plain -> "ENC:" + plain.reversed() }
            )
            assertTrue(store.append(enabled = true, speaker = "caller", text = "Call +919876543210", timestampMs = 42L))
            val savedLine = store.file.readText().trim()
            assertTrue(savedLine.startsWith("ENC:"))
            assertFalse(savedLine.contains("9876543210"))
            val restored = savedLine.removePrefix("ENC:").reversed()
            assertTrue(restored.contains("******10"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
