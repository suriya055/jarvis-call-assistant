package com.surya.jarvis.remote

import com.surya.jarvis.remote.cloud.EngineEvent
import com.surya.jarvis.remote.cloud.LiveSpeechEngine
import com.surya.jarvis.remote.cloud.SessionConfig
import com.surya.jarvis.remote.security.PairingManager
import com.surya.jarvis.remote.server.BrainCallCoordinator
import com.surya.jarvis.remote.server.BrainWebSocketServer
import com.surya.jarvis.shared.audio.AudioFrame
import com.surya.jarvis.shared.audio.AudioFrameCodec
import com.surya.jarvis.shared.audio.AudioStreamType
import com.surya.jarvis.shared.model.GreetingMode
import com.surya.jarvis.shared.model.RemoteCommandType
import com.surya.jarvis.shared.model.SpeechLanguage
import com.surya.jarvis.shared.protocol.BridgeControlMessage
import com.surya.jarvis.shared.protocol.ProtocolConstants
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
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class BrainLoopbackIntegrationTest {

    private class FakeGeminiEngine : LiveSpeechEngine {
        private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 16)
        override val events: Flow<EngineEvent> = _events
        val receivedAudioBytes = CopyOnWriteArrayList<Int>()
        val modelTurns = CopyOnWriteArrayList<String>()

        override fun connect(config: SessionConfig) {
            _events.tryEmit(EngineEvent.Connected)
        }

        override fun sendModelTurn(text: String) {
            modelTurns += text
            // Reply with 640 bytes (1 frame) of audio out
            _events.tryEmit(EngineEvent.AudioOut(ByteArray(ProtocolConstants.AUDIO_FRAME_PCM_BYTES) { 42 }))
        }

        override fun sendAudio(pcm16k: ByteArray, length: Int) {
            receivedAudioBytes += length
        }

        override fun sendText(text: String) {
            modelTurns += text
            _events.tryEmit(EngineEvent.AudioOut(ByteArray(ProtocolConstants.AUDIO_FRAME_PCM_BYTES) { 42 }))
        }
        override fun sendToolResponse(callId: String, name: String, resultJson: JSONObject) = true
        override fun interrupt() = Unit
        override fun close(reason: String) {
            _events.tryEmit(EngineEvent.Closed(reason))
        }
    }

    @Test
    fun enforcesPreAuthBinaryRejectionReconnectReplacementPinPairingAndAudioLoopback(): Unit = runBlocking {
        val pairing = PairingManager()
        val fakeEngine = FakeGeminiEngine()
        var storedClientId = ""
        var storedHash = ""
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

        val wrapperListener = object : BrainWebSocketServer.Listener {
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

        server = BrainWebSocketServer(
            listenPort = 0,
            pairingManager = pairing,
            authStore = object : BrainWebSocketServer.AuthStore {
                override fun serverId() = "poco-test-1"
                override fun serverName() = "POCO M8 5G"
                override fun activeIpHint() = "127.0.0.1"
                override fun brainReady() = true
                override fun greetingMode() = GreetingMode.DEFAULT
                override fun language() = SpeechLanguage.AUTO
                override fun expectedTokenHashFor(clientId: String): String? =
                    if (clientId == storedClientId) storedHash else null

                override fun savePairing(clientId: String, clientName: String, tokenHashHex: String) {
                    storedClientId = clientId
                    storedHash = tokenHashHex
                }
            },
            listener = wrapperListener
        )
        server.start()
        val port = withTimeout(5_000L) { serverStarted.await() }
        val okHttp = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()

        try {
            // 1. Binary frame before AUTH_OK must close with WS 1008
            val unauthClosed = CompletableDeferred<Int>()
            okHttp.newWebSocket(
                Request.Builder().url("ws://127.0.0.1:$port/bridge").build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        val bogus = AudioFrameCodec.encode(
                            AudioFrame(AudioStreamType.CALLER_TO_BRAIN, 0L, 1L, ByteArray(640))
                        )
                        webSocket.send(bogus.toByteString())
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        unauthClosed.complete(code)
                        webSocket.close(code, reason)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        unauthClosed.complete(code)
                    }
                }
            )
            assertEquals(ProtocolConstants.WS_CLOSE_POLICY_VIOLATION, withTimeout(5_000L) { unauthClosed.await() })

            // 2. PIN -> 32-byte token pairing
            val pinSnap = pairing.generatePin()
            val pairedTokenDeferred = CompletableDeferred<String>()
            val pairWs = okHttp.newWebSocket(
                Request.Builder().url("ws://127.0.0.1:$port/bridge").build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send(BridgeControlMessage.PairRequest(pinSnap.pin, "redmi-1", "Redmi 7A").toJson())
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val msg = BridgeControlMessage.parseOrNull(text) as? BridgeControlMessage.PairOk ?: return
                        pairedTokenDeferred.complete(msg.authToken)
                    }
                }
            )
            val token = withTimeout(5_000L) { pairedTokenDeferred.await() }
            pairWs.close(1000, "done")

            // 3. Stale socket replacement for same clientId + full audio/command loopback
            val firstAuthOk = CompletableDeferred<Boolean>()
            val firstReplacedCode = CompletableDeferred<Int>()
            okHttp.newWebSocket(
                Request.Builder().url("ws://127.0.0.1:$port/bridge").build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send(BridgeControlMessage.AuthHello(token, "redmi-1", "Redmi 7A").toJson())
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (BridgeControlMessage.parseOrNull(text) is BridgeControlMessage.AuthOk) {
                            firstAuthOk.complete(true)
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        firstReplacedCode.complete(code)
                        webSocket.close(code, reason)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        firstReplacedCode.complete(code)
                    }
                }
            )
            assertTrue(withTimeout(5_000L) { firstAuthOk.await() })

            val secondAuthOk = CompletableDeferred<Boolean>()
            val brainReady = CompletableDeferred<Boolean>()
            val gotAudioOut = CompletableDeferred<AudioFrame>()
            val gotHangUp = CompletableDeferred<Boolean>()
            val ws2 = okHttp.newWebSocket(
                Request.Builder().url("ws://127.0.0.1:$port/bridge").build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send(BridgeControlMessage.AuthHello(token, "redmi-1", "Redmi 7A").toJson())
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        when (val msg = BridgeControlMessage.parseOrNull(text)) {
                            is BridgeControlMessage.AuthOk -> secondAuthOk.complete(true)
                            is BridgeControlMessage.BrainReady -> brainReady.complete(true)
                            is BridgeControlMessage.RemoteCommand -> {
                                if (msg.command == RemoteCommandType.HANG_UP) gotHangUp.complete(true)
                            }
                            else -> Unit
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        AudioFrameCodec.decodeOrNull(bytes.toByteArray())?.let { gotAudioOut.complete(it) }
                    }
                }
            )
            assertTrue(withTimeout(5_000L) { secondAuthOk.await() })
            assertEquals(ProtocolConstants.WS_CLOSE_REPLACED, withTimeout(5_000L) { firstReplacedCode.await() })

            // Send CALL_START -> BRAIN_READY -> uplink PCM frame -> SAY_TEXT -> downlink AudioFrame -> HANG_UP
            ws2.send(
                BridgeControlMessage.CallStart(
                    callId = "call-1",
                    callerNumberMasked = "******12",
                    callerDisplay = "Courier",
                    greetingMode = GreetingMode.DELIVERY,
                    language = SpeechLanguage.TANGLISH
                ).toJson()
            )
            assertTrue(withTimeout(5_000L) { brainReady.await() })

            val uplinkPkt = AudioFrameCodec.encode(
                AudioFrame(AudioStreamType.CALLER_TO_BRAIN, 0L, 123L, ByteArray(640) { 9 })
            )
            ws2.send(uplinkPkt.toByteString())
            coordinator.sendQuickReply("Leave at gate")

            val outFrame = withTimeout(5_000L) { gotAudioOut.await() }
            assertEquals(AudioStreamType.BRAIN_TO_CALLER, outFrame.streamType)
            assertTrue(fakeEngine.receivedAudioBytes.contains(640))

            coordinator.sendRemoteHangUp()
            assertTrue(withTimeout(5_000L) { gotHangUp.await() })
            ws2.close(1000, "test done")
        } finally {
            server.shutdownCleanly()
            okHttp.dispatcher.executorService.shutdown()
        }
    }
}
