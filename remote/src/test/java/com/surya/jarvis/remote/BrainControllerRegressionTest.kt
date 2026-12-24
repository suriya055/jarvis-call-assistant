package com.surya.jarvis.remote

import com.surya.jarvis.remote.cloud.EngineEvent
import com.surya.jarvis.remote.cloud.LiveSpeechEngine
import com.surya.jarvis.remote.cloud.SessionConfig
import com.surya.jarvis.remote.offline.PocoOfflineBrainEngine
import com.surya.jarvis.remote.offline.PocoOfflineModelAvailability
import com.surya.jarvis.remote.offline.PocoStreamingSttEngine
import com.surya.jarvis.remote.offline.PocoSttUpdate
import com.surya.jarvis.remote.offline.PocoWarmSttPool
import com.surya.jarvis.remote.offline.PocoWhisperSttEngine
import com.surya.jarvis.remote.security.PairingManager
import com.surya.jarvis.remote.server.BrainCallCoordinator
import com.surya.jarvis.remote.server.BrainWebSocketServer
import java.io.File
import com.surya.jarvis.shared.audio.AudioFrame
import com.surya.jarvis.shared.audio.AudioFrameCodec
import com.surya.jarvis.shared.audio.AudioStreamType
import com.surya.jarvis.shared.model.BrainTranscriptSpeaker
import com.surya.jarvis.shared.model.CallCategory
import com.surya.jarvis.shared.model.GreetingMode
import com.surya.jarvis.shared.model.RemoteCommandType
import com.surya.jarvis.shared.model.SpeechLanguage
import com.surya.jarvis.shared.protocol.BridgeControlMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class BrainControllerRegressionTest {

    private class RecordingEngine : LiveSpeechEngine {
        private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 32)
        override val events: Flow<EngineEvent> = _events
        val sentTexts = CopyOnWriteArrayList<String>()
        val sentModelTurns = CopyOnWriteArrayList<String>()
        val interrupts = CopyOnWriteArrayList<Long>()
        val closed = AtomicBoolean(false)

        override fun connect(config: SessionConfig) {
            _events.tryEmit(EngineEvent.Connected)
        }

        fun emitCallerSpeech(text: String) {
            _events.tryEmit(EngineEvent.CallerTranscript(text, isFinal = true))
        }

        fun emitJarvisReply(text: String) {
            _events.tryEmit(EngineEvent.JarvisTranscript(text, isFinal = true))
        }

        fun emitAutonomousAudio(pcm: ByteArray = ByteArray(640) { 77 }) {
            _events.tryEmit(EngineEvent.AudioOut(pcm))
        }

        fun emitEndCallTool(reason: String) {
            _events.tryEmit(
                EngineEvent.ToolCall(
                    callId = "tc-end",
                    name = "end_call",
                    args = JSONObject().put("reason", reason)
                )
            )
        }

        fun emitScamTool(reason: String) {
            _events.tryEmit(
                EngineEvent.ToolCall(
                    callId = "tc-scam",
                    name = "flag_scam",
                    args = JSONObject().put("reason", reason)
                )
            )
        }

        override fun sendModelTurn(text: String) {
            sentModelTurns += text
        }

        override fun sendAudio(pcm16k: ByteArray, length: Int) = Unit

        override fun sendText(text: String) {
            sentTexts += text
        }

        override fun sendToolResponse(callId: String, name: String, resultJson: JSONObject) = true

        override fun interrupt() {
            interrupts += System.currentTimeMillis()
        }

        override fun close(reason: String) {
            closed.set(true)
            _events.tryEmit(EngineEvent.Closed(reason))
        }
    }

    @Test
    fun apiKeySaveRefreshesAuthOkAndLiveMonitorExecutesAllControllerCommands(): Unit = runBlocking {
        val pairing = PairingManager()
        val fakeEngine = RecordingEngine()
        var currentBrainReady = false
        val storedClientId = "redmi-regression"
        val tokenHash = PairingManager.sha256Hex("secret-token-32b")
        val serverStarted = CompletableDeferred<Int>()
        lateinit var coordinator: BrainCallCoordinator
        lateinit var server: BrainWebSocketServer

        coordinator = BrainCallCoordinator(
            configProvider = {
                BrainCallCoordinator.BrainSettingsSnapshot(
                    ownerName = "Surya",
                    language = SpeechLanguage.AUTO,
                    greetingMode = GreetingMode.DEFAULT,
                    customMissionText = "",
                    vadSilenceDurationMs = 600
                )
            },
            serverSendControl = { msg -> server.sendControlToActive(msg) },
            serverEnqueueAudio = { pkt -> server.enqueueAudioPacketToActive(pkt) },
            serverClearAudio = { server.clearOutboundAudio() },
            onCallLocksChanged = {},
            engineFactory = { fakeEngine },
            elapsedMsProvider = { System.currentTimeMillis() }
        )

        server = BrainWebSocketServer(
            listenPort = 0,
            pairingManager = pairing,
            authStore = object : BrainWebSocketServer.AuthStore {
                override fun serverId() = "poco-reg-1"
                override fun serverName() = "POCO M8 5G"
                override fun activeIpHint() = "127.0.0.1"
                override fun brainReady() = currentBrainReady
                override fun greetingMode() = GreetingMode.DEFAULT
                override fun language() = SpeechLanguage.AUTO
                override fun expectedTokenHashFor(clientId: String): String? =
                    if (clientId == storedClientId) tokenHash else null

                override fun savePairing(clientId: String, clientName: String, tokenHashHex: String) = Unit
            },
            listener = object : BrainWebSocketServer.Listener {
                override fun onServerStarted(boundPort: Int) {
                    coordinator.onServerStarted(boundPort)
                    serverStarted.complete(boundPort)
                }

                override fun onClientAuthenticated(clientId: String, clientName: String) =
                    coordinator.onClientAuthenticated(clientId, clientName)

                override fun onClientDisconnected(clientId: String, reason: String) =
                    coordinator.onClientDisconnected(clientId, reason)

                override fun onControlMessage(clientId: String, msg: BridgeControlMessage) =
                    coordinator.onControlMessage(clientId, msg)

                override fun onAudioFrame(clientId: String, frame: AudioFrame) =
                    coordinator.onAudioFrame(clientId, frame)
            }
        )
        server.start()
        val port = withTimeout(5_000L) { serverStarted.await() }
        val okHttp = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()

        val initialAuthOk = CompletableDeferred<BridgeControlMessage.AuthOk>()
        val pushedAuthOk = CompletableDeferred<BridgeControlMessage.AuthOk>()
        val reauthOk = CompletableDeferred<BridgeControlMessage.AuthOk>()
        val brainReady = CompletableDeferred<BridgeControlMessage.BrainReady>()
        val quickReplyTranscript = CompletableDeferred<BridgeControlMessage.TranscriptUpdate>()
        val scamStateUpdate = CompletableDeferred<BridgeControlMessage.ScreeningStateUpdate>()
        val silenceCmd = CompletableDeferred<BridgeControlMessage.RemoteCommand>()
        val switchModeCmd = CompletableDeferred<BridgeControlMessage.RemoteCommand>()
        val hangUpCmd = CompletableDeferred<BridgeControlMessage.RemoteCommand>()

        var authCount = 0
        val ws = okHttp.newWebSocket(
            Request.Builder().url("ws://127.0.0.1:$port/bridge").build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(BridgeControlMessage.AuthHello("secret-token-32b", storedClientId, "Redmi 7A").toJson())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    when (val msg = BridgeControlMessage.parseOrNull(text)) {
                        is BridgeControlMessage.AuthOk -> {
                            authCount++
                            when (authCount) {
                                1 -> initialAuthOk.complete(msg)
                                2 -> pushedAuthOk.complete(msg)
                                3 -> reauthOk.complete(msg)
                            }
                        }
                        is BridgeControlMessage.BrainReady -> brainReady.complete(msg)
                        is BridgeControlMessage.TranscriptUpdate -> {
                            if (msg.speaker == BrainTranscriptSpeaker.JARVIS && msg.text.contains("Leave parcel")) {
                                quickReplyTranscript.complete(msg)
                            }
                        }
                        is BridgeControlMessage.ScreeningStateUpdate -> {
                            if (msg.scamFlagged) scamStateUpdate.complete(msg)
                        }
                        is BridgeControlMessage.RemoteCommand -> when (msg.command) {
                            RemoteCommandType.SILENCE_JARVIS -> silenceCmd.complete(msg)
                            RemoteCommandType.SWITCH_MODE -> switchModeCmd.complete(msg)
                            RemoteCommandType.HANG_UP -> hangUpCmd.complete(msg)
                            else -> Unit
                        }
                        else -> Unit
                    }
                }
            }
        )

        try {
            // 1. Before offline models are ready: brainReady == false
            assertFalse(withTimeout(5_000L) { initialAuthOk.await() }.brainReady)

            // 2. Notify model readiness & refresh active client + AUTH_HELLO
            currentBrainReady = true
            coordinator.updateEnvironment(
                serverRunning = true,
                port = port,
                localIps = listOf("127.0.0.1"),
                pairedClientName = "Redmi 7A",
                offlineModelReady = true
            )
            assertTrue(server.pushAuthOkToActive())
            assertTrue(withTimeout(5_000L) { pushedAuthOk.await() }.brainReady)
            assertTrue(coordinator.uiState.value.brainReady)

            ws.send(BridgeControlMessage.AuthHello("secret-token-32b", storedClientId, "Redmi 7A").toJson())
            assertTrue(withTimeout(5_000L) { reauthOk.await() }.brainReady)

            // 3. Call start updates POCO Live Monitor UI immediately
            ws.send(
                BridgeControlMessage.CallStart(
                    callId = "call-live-1",
                    callerNumberMasked = "******73",
                    callerDisplay = "Delivery Rider",
                    greetingMode = GreetingMode.DEFAULT,
                    language = SpeechLanguage.TANGLISH
                ).toJson()
            )
            val ready = withTimeout(5_000L) { brainReady.await() }
            assertEquals("call-live-1", ready.callId)

            fakeEngine.emitCallerSpeech("Amazon order vanthuruku")
            fakeEngine.emitJarvisReply("Gate kitta vechudunga")
            fakeEngine.emitScamTool("OTP requested")
            assertTrue(withTimeout(5_000L) { scamStateUpdate.await() }.scamFlagged)

            val active = coordinator.uiState.value.activeCall
            assertNotNull(active)
            assertEquals("ACTIVE", active!!.engineState)
            assertEquals(CallCategory.SCAM, active.category)
            assertTrue(active.transcripts.any { it.text.contains("Amazon order vanthuruku") })

            // 4. All 4 Remote Controller actions propagate & execute cleanly
            assertTrue(coordinator.sendQuickReply("Leave parcel with watchman"))
            withTimeout(2_000L) {
                while (fakeEngine.sentModelTurns.none { it.contains("Leave parcel with watchman") }) {
                    kotlinx.coroutines.delay(15L)
                }
            }
            assertEquals("Leave parcel with watchman", withTimeout(5_000L) { quickReplyTranscript.await() }.text)

            assertTrue(coordinator.sendSilenceJarvis())
            assertTrue(fakeEngine.interrupts.isNotEmpty())
            assertEquals(RemoteCommandType.SILENCE_JARVIS, withTimeout(5_000L) { silenceCmd.await() }.command)

            assertTrue(coordinator.sendSwitchMode(GreetingMode.IN_MEETING))
            val switched = withTimeout(5_000L) { switchModeCmd.await() }
            assertEquals(GreetingMode.IN_MEETING, switched.greetingMode)
            assertEquals(GreetingMode.IN_MEETING, coordinator.uiState.value.activeCall?.greetingMode)

            assertTrue(coordinator.sendRemoteHangUp())
            assertEquals(RemoteCommandType.HANG_UP, withTimeout(5_000L) { hangUpCmd.await() }.command)
            kotlinx.coroutines.delay(220L)
            assertNull(coordinator.uiState.value.activeCall)
            assertTrue(fakeEngine.closed.get())
            ws.close(1000, "done")
        } finally {
            server.shutdownCleanly()
            okHttp.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun copilotModeSuppressesAutonomousReplyAndStreamsDeterministicPocoTtsAndListenAudio(): Unit = runBlocking {
        val fakeEngine = RecordingEngine()
        val sentMessages = CopyOnWriteArrayList<BridgeControlMessage>()
        val sentAudioFrames = CopyOnWriteArrayList<AudioFrame>()
        val monitoredCallerAudio = CopyOnWriteArrayList<ByteArray>()
        var monitorEnabledState = false

        val coordinator = BrainCallCoordinator(
            configProvider = {
                BrainCallCoordinator.BrainSettingsSnapshot(
                    ownerName = "Surya",
                    language = SpeechLanguage.TANGLISH,
                    greetingMode = GreetingMode.DELIVERY,
                    customMissionText = "",
                    vadSilenceDurationMs = 600,
                    autoReplyEnabled = false
                )
            },
            serverSendControl = { msg ->
                sentMessages += msg
                true
            },
            serverEnqueueAudio = { pkt ->
                AudioFrameCodec.decodeOrNull(pkt)?.let { sentAudioFrames += it }
                true
            },
            serverClearAudio = {},
            onCallLocksChanged = {},
            engineFactory = { fakeEngine },
            elapsedMsProvider = { System.currentTimeMillis() },
            ttsSynthesizer = { _, _ -> ByteArray(1920) { 33 } },
            monitorAudioSink = { pcm -> monitoredCallerAudio += pcm },
            monitorToggleCallback = { enabled -> monitorEnabledState = enabled },
            chipRefresher = { _, _, _, _, _ ->
                listOf("Gate kitta vachidunga", "Watchman kitta kodunga", "Wait panren")
            }
        )

        coordinator.onControlMessage(
            "redmi-1",
            BridgeControlMessage.CallStart(
                callId = "call-copilot",
                callerNumberMasked = "******73",
                callerDisplay = "Courier",
                greetingMode = GreetingMode.DELIVERY,
                language = SpeechLanguage.TANGLISH
            )
        )
        kotlinx.coroutines.delay(50L)

        // Copilot mode suppresses autonomous Gemini audio, JarvisTranscript, and end_call
        fakeEngine.emitCallerSpeech("Swiggy delivery sir")
        fakeEngine.emitAutonomousAudio()
        fakeEngine.emitJarvisReply("Autonomous speech should be muted")
        fakeEngine.emitEndCallTool("Autonomous hangup blocked")
        kotlinx.coroutines.delay(120L)

        assertTrue(sentAudioFrames.isEmpty())
        assertFalse(sentMessages.any { it is BridgeControlMessage.RemoteCommand && it.command == RemoteCommandType.HANG_UP })
        assertTrue(sentMessages.any { it is BridgeControlMessage.TranscriptUpdate && it.speaker == BrainTranscriptSpeaker.CALLER })
        assertEquals(
            listOf("Gate kitta vachidunga", "Watchman kitta kodunga", "Wait panren"),
            coordinator.uiState.value.activeCall?.suggestedReplies
        )

        // Listen toggle controls monitor sink
        val callerPkt = AudioFrame(AudioStreamType.CALLER_TO_BRAIN, 1L, 100L, ByteArray(640) { 12 })
        coordinator.onAudioFrame("redmi-1", callerPkt)
        assertTrue(monitoredCallerAudio.isEmpty())
        coordinator.setListenEnabled(true)
        assertTrue(monitorEnabledState)
        coordinator.onAudioFrame("redmi-1", callerPkt)
        assertEquals(1, monitoredCallerAudio.size)

        // Tapping chip/Say interrupts active speech and streams 3x 656B POCO TTS frames deterministically
        assertTrue(coordinator.sendQuickReply("Gate kitta vachidunga"))
        kotlinx.coroutines.delay(160L)
        assertTrue(sentMessages.any { it is BridgeControlMessage.BargeInInterrupt && it.callId == "call-copilot" })
        assertEquals(3, sentAudioFrames.size)
        assertTrue(sentAudioFrames.all { it.streamType == AudioStreamType.BRAIN_TO_CALLER })

        coordinator.endActiveCallSession("Done")
    }

    @Test
    fun `auto reply streams full multi second tts utterance without 25 frame truncation`() = runBlocking {
        val fakeEngine = RecordingEngine()
        val sentAudioFrames = CopyOnWriteArrayList<AudioFrame>()
        val outboundQueue = com.surya.jarvis.shared.audio.BoundedAudioFrameQueue<ByteArray>(
            com.surya.jarvis.shared.protocol.ProtocolConstants.DOWNLINK_QUEUE_CAPACITY_FRAMES
        )

        val coordinator = BrainCallCoordinator(
            configProvider = {
                BrainCallCoordinator.BrainSettingsSnapshot(
                    ownerName = "Surya",
                    language = SpeechLanguage.ENGLISH_IN,
                    greetingMode = GreetingMode.DEFAULT,
                    customMissionText = "",
                    vadSilenceDurationMs = 600,
                    autoReplyEnabled = true
                )
            },
            serverSendControl = { true },
            serverEnqueueAudio = { pkt ->
                outboundQueue.enqueue(pkt)
                AudioFrameCodec.decodeOrNull(pkt)?.let { sentAudioFrames += it }
                true
            },
            serverClearAudio = { outboundQueue.clear() },
            onCallLocksChanged = {},
            engineFactory = { fakeEngine },
            elapsedMsProvider = { System.currentTimeMillis() }
        )

        coordinator.onControlMessage(
            "redmi-1",
            BridgeControlMessage.CallStart(
                callId = "call-full-tts",
                callerNumberMasked = "******73",
                callerDisplay = "Amma",
                greetingMode = GreetingMode.DEFAULT,
                language = SpeechLanguage.ENGLISH_IN
            )
        )
        kotlinx.coroutines.delay(50L)

        // 125 frames (2.5 seconds at 16 kHz mono PCM16) > legacy 25-frame limit
        val fullUtterance = ByteArray(125 * 640) { 7 }
        fakeEngine.emitAutonomousAudio(fullUtterance)
        val deadline = System.currentTimeMillis() + 5_000L
        while (sentAudioFrames.size < 125 && System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(40L)
        }

        assertEquals(125, sentAudioFrames.size)
        assertEquals(0L, outboundQueue.stats().droppedStaleTotal)
        assertTrue(sentAudioFrames.last().endOfTurnHint)

        coordinator.endActiveCallSession("Done")
    }

    @Test
    fun aiEndCallWaitsForTtsStreamAndDrainTailBeforeHangingUp(): Unit = runBlocking {
        val fakeEngine = RecordingEngine()
        val sentControls = CopyOnWriteArrayList<BridgeControlMessage>()
        val sentAudioFrames = CopyOnWriteArrayList<AudioFrame>()

        val coordinator = BrainCallCoordinator(
            configProvider = {
                BrainCallCoordinator.BrainSettingsSnapshot(
                    ownerName = "Surya",
                    language = SpeechLanguage.TAMIL,
                    greetingMode = GreetingMode.DEFAULT,
                    customMissionText = "",
                    vadSilenceDurationMs = 600,
                    autoReplyEnabled = true
                )
            },
            serverSendControl = { msg ->
                sentControls += msg
                true
            },
            serverEnqueueAudio = { pkt ->
                AudioFrameCodec.decodeOrNull(pkt)?.let { sentAudioFrames += it }
                true
            },
            serverClearAudio = {},
            onCallLocksChanged = {},
            engineFactory = { fakeEngine },
            elapsedMsProvider = { System.currentTimeMillis() }
        )

        coordinator.onControlMessage(
            "redmi-1",
            BridgeControlMessage.CallStart(
                callId = "call-end-wait",
                callerNumberMasked = "******73",
                callerDisplay = "Caller",
                greetingMode = GreetingMode.DEFAULT,
                language = SpeechLanguage.TAMIL
            )
        )
        kotlinx.coroutines.delay(50L)

        // Emit 30 frames (600ms) followed immediately by end_call
        fakeEngine.emitAutonomousAudio(ByteArray(30 * 640) { 9 })
        kotlinx.coroutines.delay(15L)
        fakeEngine.emitEndCallTool("Scam blocked")

        // Immediately after tool call, HANG_UP must NOT have fired yet
        kotlinx.coroutines.delay(120L)
        val earlyHangup = sentControls.filterIsInstance<BridgeControlMessage.RemoteCommand>()
            .any { it.command == RemoteCommandType.HANG_UP }
        assertFalse("AI end_call must wait for TTS audio stream + drain before HANG_UP", earlyHangup)

        // Wait for stream + 600ms drain tail
        val deadline = System.currentTimeMillis() + 3_000L
        while (
            sentControls.filterIsInstance<BridgeControlMessage.RemoteCommand>()
                .none { it.command == RemoteCommandType.HANG_UP } &&
            System.currentTimeMillis() < deadline
        ) {
            kotlinx.coroutines.delay(40L)
        }

        val hangupSent = sentControls.filterIsInstance<BridgeControlMessage.RemoteCommand>()
            .any { it.command == RemoteCommandType.HANG_UP }
        assertTrue("Expected HANG_UP after TTS playback drain", hangupSent)
        assertEquals(30, sentAudioFrames.size)

        coordinator.endActiveCallSession("Done")
    }

    @Test
    fun turn1GuardSuppressesAutoEndForNonScamButAllowsScam() {
        assertFalse(PocoOfflineBrainEngine.shouldAllowAutoEndCall(CallCategory.PERSONAL, scam = false, requestedEndCall = true, callerTurnCount = 1))
        assertFalse(PocoOfflineBrainEngine.shouldAllowAutoEndCall(CallCategory.UNKNOWN, scam = false, requestedEndCall = true, callerTurnCount = 1))
        assertFalse(PocoOfflineBrainEngine.shouldAllowAutoEndCall(CallCategory.DELIVERY, scam = false, requestedEndCall = true, callerTurnCount = 1))
        assertFalse(PocoOfflineBrainEngine.shouldAllowAutoEndCall(CallCategory.SPAM, scam = false, requestedEndCall = true, callerTurnCount = 1))
        assertTrue(PocoOfflineBrainEngine.shouldAllowAutoEndCall(CallCategory.PERSONAL, scam = false, requestedEndCall = true, callerTurnCount = 2))
        assertTrue(PocoOfflineBrainEngine.shouldAllowAutoEndCall(CallCategory.SCAM, scam = true, requestedEndCall = true, callerTurnCount = 1))
    }

    @Test
    fun whisperPreEmphasisLiftsHighBandAndNormalizesToMinus3Dbfs() {
        val sr = 16_000
        val n = 1_600
        val input = FloatArray(n) { i ->
            // Mix strong 200 Hz fundamental + weak 2000 Hz formant
            val t = i.toDouble() / sr
            (0.5 * kotlin.math.sin(2.0 * Math.PI * 200.0 * t) +
                0.02 * kotlin.math.sin(2.0 * Math.PI * 2000.0 * t)).toFloat()
        }
        val out = PocoWhisperSttEngine.applyPreEmphasisAndNormalize(input)
        assertEquals(n, out.size)
        val peak = out.maxOf { kotlin.math.abs(it) }
        assertEquals(0.7071f, peak, 0.01f)
    }

    @Test
    fun whisperBandpassAttenuatesOutOfBandAndGsmSpikeWhileLiftingFormants() {
        val sr = 16_000
        val n = 4_000 // 250 ms so biquads reach steady state
        val mixed = FloatArray(n) { i ->
            val t = i.toDouble() / sr
            (0.25 * kotlin.math.sin(2.0 * Math.PI * 180.0 * t) +
                0.25 * kotlin.math.sin(2.0 * Math.PI * 1550.0 * t) +
                0.25 * kotlin.math.sin(2.0 * Math.PI * 3628.0 * t)).toFloat()
        }

        val out = PocoWhisperSttEngine.applyBandpassAndFormantEq(mixed)

        fun toneMag(samples: FloatArray, freqHz: Double): Double {
            var re = 0.0
            var im = 0.0
            val start = 800
            val len = samples.size - start
            for (i in start until samples.size) {
                val angle = 2.0 * Math.PI * freqHz * i / sr
                val v = samples[i].toDouble()
                re += v * kotlin.math.cos(angle)
                im -= v * kotlin.math.sin(angle)
            }
            return kotlin.math.hypot(re, im) * 2.0 / len
        }

        val mag180 = toneMag(out, 180.0)
        val mag1550 = toneMag(out, 1550.0)
        val mag3628 = toneMag(out, 3628.0)

        assertTrue("1550 Hz formant ($mag1550) should exceed 180 Hz boom ($mag180) after HPF+peaking", mag1550 > mag180 * 4.0)
        assertTrue("1550 Hz formant ($mag1550) should strongly exceed 3628 Hz GSM spike ($mag3628) after LPF+notch", mag1550 > mag3628 * 10.0)
    }

    @Test
    fun whisperLanguageAutoDetectsForTanglishSupport() {
        assertEquals("", PocoOfflineModelAvailability.whisperLanguageFor(SpeechLanguage.AUTO))
        assertEquals("", PocoOfflineModelAvailability.whisperLanguageFor(SpeechLanguage.TAMIL))
        assertEquals("", PocoOfflineModelAvailability.whisperLanguageFor(SpeechLanguage.TANGLISH))
        assertEquals("en", PocoOfflineModelAvailability.whisperLanguageFor(SpeechLanguage.ENGLISH_IN))
    }

    @Test
    fun warmSttPoolReusesSingleInitializedEngineAcrossCalls() {
        var createCount = 0
        var initCount = 0
        var transcribeCount = 0
        var resetCount = 0
        var destroyCount = 0
        val fakeRaw = object : PocoStreamingSttEngine {
            override val name: String = "fake-whisper-small"
            override fun init(modelDir: File) {
                initCount++
            }
            override fun resetStream() {
                resetCount++
            }
            override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): PocoSttUpdate? = null
            override fun decodeCompleteUtterance(pcm16Le: ByteArray): String {
                transcribeCount++
                return "caller speech"
            }
            override fun finalizeUtterance(): String = ""
            override fun release() {
                destroyCount++
            }
        }
        val pool = PocoWarmSttPool { _, _, _ ->
            createCount++
            fakeRaw
        }
        val modelDir = File("fake-model-dir")
        val warmed = pool.warmUp(modelDir, PocoOfflineModelAvailability.EngineKind.WHISPER_SMALL, "")
        warmed.release()
        assertTrue(pool.isWarm())

        val first = pool.acquireOrCreate(modelDir, PocoOfflineModelAvailability.EngineKind.WHISPER_SMALL, "")
        assertEquals("caller speech", first.decodeCompleteUtterance(ByteArray(320)))
        first.release()
        assertEquals(0, destroyCount)
        assertEquals(3, resetCount) // 1 from warmed.release + 1 acquireOrCreate + 1 first.release

        val second = pool.acquireOrCreate(modelDir, PocoOfflineModelAvailability.EngineKind.WHISPER_SMALL, "")
        assertEquals("caller speech", second.decodeCompleteUtterance(ByteArray(320)))
        second.release()
        assertEquals(1, createCount)
        assertEquals(1, initCount)
        assertEquals(2, transcribeCount)
        assertEquals(5, resetCount)

        pool.releaseAll()
        assertEquals(1, destroyCount)
        assertFalse(pool.isWarm())
    }
}
