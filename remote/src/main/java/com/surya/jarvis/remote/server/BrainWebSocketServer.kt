package com.surya.jarvis.remote.server

import android.util.Log
import com.surya.jarvis.remote.security.PairingManager
import com.surya.jarvis.shared.audio.AudioFrame
import com.surya.jarvis.shared.audio.AudioFrameCodec
import com.surya.jarvis.shared.audio.BoundedAudioFrameQueue
import com.surya.jarvis.shared.model.GreetingMode
import com.surya.jarvis.shared.model.SpeechLanguage
import com.surya.jarvis.shared.protocol.BridgeControlMessage
import com.surya.jarvis.shared.protocol.ProtocolConstants
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Auth-gated WebSocket server for POCO M8 5G Brain.
 * Enforces PIN->token pairing, closes any socket sending binary audio before AUTH_OK (WS 1008),
 * cleanly replaces stale half-open sockets on clientId reconnect (WS 4001), and bounds outbound
 * audio frames to prevent Wi-Fi lag buildup.
 */
class BrainWebSocketServer(
    listenPort: Int,
    private val pairingManager: PairingManager,
    private val authStore: AuthStore,
    private val listener: Listener
) : WebSocketServer(InetSocketAddress(listenPort)) {

    interface AuthStore {
        fun serverId(): String
        fun serverName(): String
        fun activeIpHint(): String
        fun brainReady(): Boolean
        fun greetingMode(): GreetingMode
        fun language(): SpeechLanguage
        fun expectedTokenHashFor(clientId: String): String?
        fun savePairing(clientId: String, clientName: String, tokenHashHex: String)
    }

    interface Listener {
        fun onServerStarted(boundPort: Int) = Unit
        fun onClientAuthenticated(clientId: String, clientName: String) = Unit
        fun onClientDisconnected(clientId: String, reason: String) = Unit
        fun onControlMessage(clientId: String, msg: BridgeControlMessage) = Unit
        fun onAudioFrame(clientId: String, frame: AudioFrame) = Unit
        fun onServerError(error: String) = Unit
    }

    private data class ConnSession(
        @Volatile var authed: Boolean = false,
        @Volatile var clientId: String = "",
        @Volatile var clientName: String = ""
    )

    private val sessions = ConcurrentHashMap<WebSocket, ConnSession>()
    private val activeAuthedByClientId = ConcurrentHashMap<String, WebSocket>()
    private val outboundAudioQueue = BoundedAudioFrameQueue<ByteArray>(ProtocolConstants.DOWNLINK_QUEUE_CAPACITY_FRAMES)
    private val writerExecutor = Executors.newSingleThreadExecutor()
    private val writerScheduled = AtomicBoolean(false)

    init {
        isReuseAddr = true
        connectionLostTimeout = 20
    }

    override fun onStart() {
        listener.onServerStarted(port)
    }

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake?) {
        sessions[conn] = ConnSession()
    }

    override fun onMessage(conn: WebSocket, message: String) {
        val session = sessions[conn] ?: return
        val parsed = BridgeControlMessage.parseOrNull(message) ?: return

        if (!session.authed) {
            when (parsed) {
                is BridgeControlMessage.PairRequest -> handlePairRequest(conn, parsed)
                is BridgeControlMessage.AuthHello -> handleAuthHello(conn, session, parsed)
                else -> conn.close(ProtocolConstants.WS_CLOSE_POLICY_VIOLATION, "AUTH_HELLO required")
            }
            return
        }

        if (parsed is BridgeControlMessage.AuthHello) {
            handleAuthHello(conn, session, parsed)
            return
        }

        safeLogI("[WS_RX] type=${parsed.wireType} client=${session.clientId}")
        listener.onControlMessage(session.clientId, parsed)
    }

    override fun onMessage(conn: WebSocket, bytes: ByteBuffer) {
        val session = sessions[conn]
        if (session == null || !session.authed) {
            conn.close(ProtocolConstants.WS_CLOSE_POLICY_VIOLATION, "Binary frame rejected before AUTH_OK")
            return
        }
        val raw = ByteArray(bytes.remaining())
        bytes.get(raw)
        val frame = AudioFrameCodec.decodeOrNull(raw) ?: return
        listener.onAudioFrame(session.clientId, frame)
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String?, remote: Boolean) {
        val session = sessions.remove(conn) ?: return
        if (session.authed && session.clientId.isNotBlank()) {
            val removed = activeAuthedByClientId.remove(session.clientId, conn)
            if (removed) {
                outboundAudioQueue.clear()
                listener.onClientDisconnected(session.clientId, reason ?: "Closed ($code)")
            }
        }
    }

    override fun onError(conn: WebSocket?, ex: Exception?) {
        listener.onServerError(ex?.message ?: "WebSocket server error")
    }

    private fun handlePairRequest(conn: WebSocket, req: BridgeControlMessage.PairRequest) {
        if (req.clientId.isBlank()) {
            conn.send(BridgeControlMessage.PairRejected("INVALID_CLIENT").toJson())
            conn.close(ProtocolConstants.WS_CLOSE_POLICY_VIOLATION, "Missing clientId")
            return
        }
        when (val outcome = pairingManager.attemptPair(req.pin)) {
            is PairingManager.PairOutcome.Success -> {
                authStore.savePairing(req.clientId, req.clientName, outcome.tokenHashHex)
                conn.send(
                    BridgeControlMessage.PairOk(
                        authToken = outcome.rawToken,
                        serverId = authStore.serverId(),
                        serverName = authStore.serverName()
                    ).toJson()
                )
            }
            is PairingManager.PairOutcome.Rejected -> {
                conn.send(
                    BridgeControlMessage.PairRejected(
                        reason = outcome.reason,
                        retryAfterMs = outcome.retryAfterMs
                    ).toJson()
                )
            }
        }
    }

    private fun handleAuthHello(conn: WebSocket, session: ConnSession, hello: BridgeControlMessage.AuthHello) {
        val expectedHash = authStore.expectedTokenHashFor(hello.clientId)
        if (expectedHash.isNullOrBlank() || !PairingManager.verifyToken(hello.token, expectedHash)) {
            conn.close(ProtocolConstants.WS_CLOSE_POLICY_VIOLATION, "Invalid auth token")
            return
        }

        // Replace any stale half-open socket for the same clientId cleanly before marking new one active
        val previous = activeAuthedByClientId.put(hello.clientId, conn)
        if (previous != null && previous !== conn) {
            sessions[previous]?.authed = false
            runCatching {
                previous.close(ProtocolConstants.WS_CLOSE_REPLACED, "Replaced by newer connection")
            }
        }

        session.authed = true
        session.clientId = hello.clientId
        session.clientName = hello.clientName.ifBlank { "Redmi Bridge" }
        outboundAudioQueue.clear()

        val brainReady = authStore.brainReady()
        safeLogI("AUTH_OK -> client=${session.clientName} brainReady=$brainReady")
        conn.send(
            buildAuthOk(brainReady).toJson()
        )
        listener.onClientAuthenticated(session.clientId, session.clientName)
    }

    private fun buildAuthOk(brainReady: Boolean = authStore.brainReady()): BridgeControlMessage.AuthOk =
        BridgeControlMessage.AuthOk(
            serverId = authStore.serverId(),
            serverName = authStore.serverName(),
            activeIpHint = authStore.activeIpHint(),
            port = port,
            brainReady = brainReady,
            greetingMode = authStore.greetingMode(),
            language = authStore.language()
        )

    fun pushAuthOkToActive(): Boolean = sendControlToActive(buildAuthOk())

    fun sendControlToActive(message: BridgeControlMessage): Boolean {
        val target = activeAuthedByClientId.values.firstOrNull { it.isOpen } ?: run {
            safeLogI("[WS_TX] DROPPED type=${message.wireType} (no open authenticated Redmi socket)")
            return false
        }
        return try {
            target.send(message.toJson())
            safeLogI("[WS_TX] SENT type=${message.wireType}")
            true
        } catch (t: Throwable) {
            safeLogI("[WS_TX] ERROR type=${message.wireType} err=${t.message}")
            false
        }
    }

    fun enqueueAudioPacketToActive(packet: ByteArray): Boolean {
        if (activeAuthedByClientId.isEmpty()) return false
        val noEvict = outboundAudioQueue.enqueue(packet)
        drainOutboundQueue()
        return noEvict
    }

    fun clearOutboundAudio() {
        outboundAudioQueue.clear()
    }

    fun activeClientCount(): Int = activeAuthedByClientId.size

    fun shutdownCleanly() {
        outboundAudioQueue.clear()
        runCatching { stop(1000) }
        writerExecutor.shutdownNow()
    }

    private fun drainOutboundQueue() {
        if (!writerScheduled.compareAndSet(false, true)) return
        writerExecutor.execute {
            try {
                while (true) {
                    val packet = outboundAudioQueue.poll() ?: break
                    val target = activeAuthedByClientId.values.firstOrNull { it.isOpen } ?: break
                    runCatching { target.send(packet) }
                }
            } finally {
                writerScheduled.set(false)
                if (outboundAudioQueue.stats().queuedFrames > 0 && activeAuthedByClientId.isNotEmpty()) {
                    drainOutboundQueue()
                }
            }
        }
    }

    private fun safeLogI(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }

    companion object {
        private const val TAG = "BrainWebSocketServer"
    }
}
