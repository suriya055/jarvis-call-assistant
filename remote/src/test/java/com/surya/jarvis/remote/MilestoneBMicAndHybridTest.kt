package com.surya.jarvis.remote

import com.surya.jarvis.remote.cloud.EngineEvent
import com.surya.jarvis.remote.cloud.LiveSpeechEngine
import com.surya.jarvis.remote.cloud.SessionConfig
import com.surya.jarvis.remote.offline.PocoOfflineModelAvailability
import com.surya.jarvis.remote.security.EncryptedRemoteCallLogStore
import com.surya.jarvis.remote.server.BrainCallCoordinator
import com.surya.jarvis.shared.audio.AudioFrameCodec
import com.surya.jarvis.shared.audio.AudioStreamType
import com.surya.jarvis.shared.model.GreetingMode
import com.surya.jarvis.shared.model.SpeechLanguage
import com.surya.jarvis.shared.protocol.BridgeControlMessage
import com.surya.jarvis.shared.protocol.ProtocolConstants
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class MilestoneBMicAndHybridTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeSpeechEngine : LiveSpeechEngine {
        private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 32)
        override val events: Flow<EngineEvent> = _events
        val interrupts = AtomicInteger(0)
        val closedReasons = CopyOnWriteArrayList<String>()

        override fun connect(config: SessionConfig) {
            _events.tryEmit(EngineEvent.Connected)
        }

        fun emitAudioOut() {
            _events.tryEmit(EngineEvent.AudioOut(ByteArray(640) { 42 }))
        }

        override fun sendModelTurn(text: String) = Unit
        override fun sendAudio(pcm16k: ByteArray, length: Int) = Unit
        override fun sendText(text: String) = Unit
        override fun sendToolResponse(callId: String, name: String, resultJson: JSONObject): Boolean = true
        override fun interrupt() {
            interrupts.incrementAndGet()
        }

        override fun close(reason: String) {
            closedReasons += reason
        }
    }

    private fun settings(autoReply: Boolean = true) = BrainCallCoordinator.BrainSettingsSnapshot(
        ownerName = "Surya",
        language = SpeechLanguage.AUTO,
        greetingMode = GreetingMode.DEFAULT,
        customMissionText = "",
        vadSilenceDurationMs = 600,
        autoReplyEnabled = autoReply
    )

    @Test
    fun `local coordinator selects POCO_LLM when llm ready and POCO_OFFLINE otherwise`() {
        val localEngine = FakeSpeechEngine()
        val controls = CopyOnWriteArrayList<BridgeControlMessage>()

        val coord = BrainCallCoordinator(
            configProvider = { settings() },
            serverSendControl = { controls += it; true },
            serverEnqueueAudio = { true },
            serverClearAudio = {},
            onCallLocksChanged = {},
            engineFactory = { localEngine },
            elapsedMsProvider = { 1_000L }
        )

        coord.updateEnvironment(true, 18473, listOf("127.0.0.1"), "Redmi", offlineModelReady = true, llmReady = true)
        coord.onControlMessage(
            "redmi-1",
            BridgeControlMessage.CallStart("call-llm-1", "98xxxx10", "Swiggy", GreetingMode.DELIVERY, SpeechLanguage.ENGLISH_IN)
        )
        awaitCondition { controls.any { it is BridgeControlMessage.BrainReady } }
        assertEquals("POCO_LLM", coord.uiState.value.activeCall?.activeEngineTag)

        coord.endActiveCallSession("Done")
        controls.clear()

        coord.updateEnvironment(true, 18473, listOf("127.0.0.1"), "Redmi", offlineModelReady = true, llmReady = false)
        coord.onControlMessage(
            "redmi-1",
            BridgeControlMessage.CallStart("call-rules-1", "98xxxx22", "Unknown", GreetingMode.DEFAULT, SpeechLanguage.AUTO)
        )
        awaitCondition { controls.any { it is BridgeControlMessage.BrainReady } }
        assertEquals("POCO_OFFLINE", coord.uiState.value.activeCall?.activeEngineTag)
    }

    @Test
    fun `ptt interrupts ai audio mutes monitor during hold streams 656B frames and restores monitor`() {
        val localEngine = FakeSpeechEngine()
        val controls = CopyOnWriteArrayList<BridgeControlMessage>()
        val audioPackets = CopyOnWriteArrayList<ByteArray>()
        val monitorStates = CopyOnWriteArrayList<Boolean>()
        val clearedCount = AtomicInteger(0)

        val coord = BrainCallCoordinator(
            configProvider = { settings() },
            serverSendControl = { controls += it; true },
            serverEnqueueAudio = { audioPackets += it; true },
            serverClearAudio = { clearedCount.incrementAndGet() },
            onCallLocksChanged = {},
            engineFactory = { localEngine },
            elapsedMsProvider = { 1_000L },
            monitorToggleCallback = { monitorStates += it }
        )

        coord.onControlMessage(
            "redmi-1",
            BridgeControlMessage.CallStart("call-ptt-1", "98xxxx33", "Courier", GreetingMode.DELIVERY, SpeechLanguage.AUTO)
        )
        coord.setListenEnabled(true)
        assertTrue(monitorStates.last())

        val clearedBefore = clearedCount.get()
        assertTrue(coord.startPtt())
        assertTrue(coord.uiState.value.pttActive)
        assertTrue(clearedCount.get() > clearedBefore)
        assertEquals(1, localEngine.interrupts.get())
        assertTrue(controls.any { it is BridgeControlMessage.BargeInInterrupt && it.callId == "call-ptt-1" })
        assertFalse(monitorStates.last())

        val pktsBeforeAi = audioPackets.size
        localEngine.emitAudioOut()
        assertEquals(pktsBeforeAi, audioPackets.size)

        assertTrue(coord.sendPttAudioFrame(ByteArray(ProtocolConstants.AUDIO_FRAME_PCM_BYTES) { 17 }))
        val decoded = AudioFrameCodec.decodeOrNull(audioPackets.last())!!
        assertEquals(AudioStreamType.BRAIN_TO_CALLER, decoded.streamType)
        assertEquals(17.toByte(), decoded.pcm16kLe[0])

        coord.stopPtt()
        assertFalse(coord.uiState.value.pttActive)
        assertTrue(monitorStates.last())
        assertTrue(coord.uiState.value.activeCall!!.transcripts.any { it.text.contains("PTT") })
    }

    @Test
    fun `encrypted remote call log store persists reloads and prunes cleanly`() {
        val dir = tempFolder.newFolder("rcall_logs")
        val passThroughCipher = object : EncryptedRemoteCallLogStore.RemoteLogCipher {
            override fun encrypt(plain: ByteArray): ByteArray = plain
            override fun decrypt(cipherBytes: ByteArray): ByteArray? = cipherBytes
        }
        val store = EncryptedRemoteCallLogStore(dir, cipher = passThroughCipher, maxRecords = 2)

        store.saveRecord(1000L, "c1", "A", "91xxxx01", "POCO_LLM", "DELIVERY", "Delivery", false, "", "Done", "Package", 12, listOf("Caller: Parcel"))
        store.saveRecord(2000L, "c2", "B", "91xxxx02", "POCO_OFFLINE", "SCAM", "Scam", true, "OTP ask", "Hung up", "Scam", 20, listOf("Caller: Tell OTP"))
        store.saveRecord(3000L, "c3", "C", "91xxxx03", "POCO_LLM", "PERSONAL", "Personal", false, "", "Done", "Friend", 8, listOf("Caller: Hi"))

        val listed = store.listRecords()
        assertEquals(2, listed.size)
        assertEquals("C", listed[0].callerDisplay)
        assertEquals("B", listed[1].callerDisplay)
        assertTrue(listed[1].scamFlagged)
        store.clearAll()
        assertTrue(store.listRecords().isEmpty())
    }

    @Test
    fun `offline model availability checks both internal and external roots`() {
        val internalRoot = tempFolder.newFolder("internal_files")
        val externalRoot = tempFolder.newFolder("external_files")

        val testModelFile = File(externalRoot, "${PocoOfflineModelAvailability.ZIPFORMER_MODEL_SUBDIR}/tokens.txt").apply {
            parentFile!!.mkdirs()
            writeText("dummy tokens")
        }
        val hash = sha256(testModelFile)
        val customZipManifest = mapOf("tokens.txt" to hash)
        val missingWhisper = mapOf("missing.onnx" to "0".repeat(64))

        val status = PocoOfflineModelAvailability.resolveAcrossRoots(
            roots = listOf(internalRoot, externalRoot),
            whisperManifest = missingWhisper,
            zipformerManifest = customZipManifest
        )
        assertTrue(status.ready)
        assertEquals(PocoOfflineModelAvailability.EngineKind.ZIPFORMER_EN_20M, status.engineKind)
        assertEquals(testModelFile.parentFile!!.absolutePath, status.modelDir.absolutePath)

        // When Whisper-Small AND Whisper-Tiny exist, Whisper-Small takes priority
        val smallTokens = File(externalRoot, "${PocoOfflineModelAvailability.WHISPER_SMALL_MODEL_SUBDIR}/small-tokens.txt").apply {
            parentFile!!.mkdirs()
            writeText("small")
        }
        val tinyTokens = File(externalRoot, "${PocoOfflineModelAvailability.WHISPER_MODEL_SUBDIR}/tiny-tokens.txt").apply {
            parentFile!!.mkdirs()
            writeText("tiny")
        }
        val smallStatus = PocoOfflineModelAvailability.resolveAcrossRoots(
            roots = listOf(internalRoot, externalRoot),
            whisperSmallManifest = mapOf("small-tokens.txt" to sha256(smallTokens)),
            whisperManifest = mapOf("tiny-tokens.txt" to sha256(tinyTokens)),
            zipformerManifest = customZipManifest
        )
        assertTrue(smallStatus.ready)
        assertEquals(PocoOfflineModelAvailability.EngineKind.WHISPER_SMALL, smallStatus.engineKind)
    }

    private fun awaitCondition(timeoutMs: Long = 1_500L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(file.readBytes())
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
