package com.surya.jarvis.bridge

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.surya.jarvis.shared.audio.AudioFrame
import com.surya.jarvis.shared.audio.AudioFrameCodec
import com.surya.jarvis.shared.audio.BoundedAudioFrameQueue
import com.surya.jarvis.shared.protocol.BridgeControlMessage
import com.surya.jarvis.shared.protocol.ProtocolConstants
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Direct-IP-first persistent LAN WebSocket client targeting the POCO Brain Server.
 * Falls back to background NsdManager refresh when the cached IP misses, and enforces
 * bounded outbound audio queues plus call-scoped Wi-Fi low-latency and WakeLocks.
 */
class PersistentBridgeClient(
    private val context: Context,
    private val endpointPrefs: BridgeEndpointPrefs = BridgeEndpointPrefs(context.applicationContext),
    private val wsClientFactory: ((Long) -> OkHttpClient)? = null
) {
    sealed class BridgeEvent {
        data class Authenticated(val authOk: BridgeControlMessage.AuthOk) : BridgeEvent()
        data class Control(val message: BridgeControlMessage) : BridgeEvent()
        data class Audio(val frame: AudioFrame) : BridgeEvent()
        data class Disconnected(val reason: String) : BridgeEvent()
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writerExecutor = Executors.newSingleThreadExecutor()
    private val outboundAudioQueue = BoundedAudioFrameQueue<ByteArray>(ProtocolConstants.AUDIO_QUEUE_CAPACITY_FRAMES)

    private val _events = MutableSharedFlow<BridgeEvent>(extraBufferCapacity = 128)
    val events: SharedFlow<BridgeEvent> = _events.asSharedFlow()

    private val activeWs = AtomicReference<WebSocket?>(null)
    private val authenticatedState = AtomicReference<BridgeControlMessage.AuthOk?>(null)
    private val connectLock = Any()
    private val mDnsRefreshRunning = AtomicBoolean(false)
    private val writerScheduled = AtomicBoolean(false)

    @Volatile
    private var pendingAuthDeferred: CompletableDeferred<Result<BridgeControlMessage.AuthOk>>? = null

    @Volatile
    private var activeWakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var activeWifiLock: WifiManager.WifiLock? = null

    fun isAuthenticated(): Boolean = activeWs.get() != null && authenticatedState.get() != null

    fun currentAuthOk(): BridgeControlMessage.AuthOk? = authenticatedState.get()

    fun droppedOutboundFrames(): Long = outboundAudioQueue.stats().droppedStaleTotal

    fun queuedOutboundFrames(): Int = outboundAudioQueue.stats().queuedFrames

    private fun buildClient(connectTimeoutMs: Long): OkHttpClient {
        wsClientFactory?.let { return it(connectTimeoutMs) }
        return OkHttpClient.Builder()
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(ProtocolConstants.PING_INTERVAL_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    suspend fun ensureConnected(
        timeoutMs: Long = ProtocolConstants.COLD_CONNECT_TIMEOUT_MS,
        clientName: String = Build.MODEL ?: "Redmi 7A",
        forceRefresh: Boolean = false
    ): Result<BridgeControlMessage.AuthOk> {
        if (!forceRefresh) {
            authenticatedState.get()?.let { existing ->
                if (activeWs.get() != null) return Result.success(existing)
            }
        }

        val endpoint = endpointPrefs.currentEndpoint()
        if (!endpoint.isPaired) {
            return Result.failure(IllegalStateException("POCO Brain is not paired"))
        }

        val deferred = synchronized(connectLock) {
            val existingWs = activeWs.get()
            if (!forceRefresh) {
                authenticatedState.get()?.let { existing ->
                    if (existingWs != null) return Result.success(existing)
                }
            } else if (existingWs != null) {
                val refreshDeferred = CompletableDeferred<Result<BridgeControlMessage.AuthOk>>()
                pendingAuthDeferred = refreshDeferred
                val hello = BridgeControlMessage.AuthHello(
                    token = endpoint.authToken,
                    clientId = endpoint.clientId,
                    clientName = clientName
                )
                if (existingWs.send(hello.toJson())) {
                    return@synchronized refreshDeferred
                }
                authenticatedState.set(null)
                activeWs.compareAndSet(existingWs, null)
            }
            val current = pendingAuthDeferred
            if (!forceRefresh && current != null && !current.isCompleted) {
                current
            } else {
                val created = CompletableDeferred<Result<BridgeControlMessage.AuthOk>>()
                pendingAuthDeferred = created
                openWebSocket(endpoint, clientName, timeoutMs, created)
                created
            }
        }

        val awaited = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (awaited == null) {
            close("Cold connect timed out after ${timeoutMs}ms")
            triggerMdnsRefreshIfNeeded(endpoint.serverId)
            return Result.failure(IllegalStateException("POCO unreachable at ${endpoint.ip}:${endpoint.port} (${timeoutMs}ms timeout)"))
        }
        if (awaited.isFailure) {
            triggerMdnsRefreshIfNeeded(endpoint.serverId)
        }
        return awaited
    }

    private fun openWebSocket(
        endpoint: BridgeEndpointPrefs.Endpoint,
        clientName: String,
        connectTimeoutMs: Long,
        authDeferred: CompletableDeferred<Result<BridgeControlMessage.AuthOk>>
    ) {
        val url = "ws://${endpoint.ip}:${endpoint.port}/bridge"
        val request = Request.Builder().url(url).build()
        val client = buildClient(connectTimeoutMs)
        val ws = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    activeWs.set(webSocket)
                    val hello = BridgeControlMessage.AuthHello(
                        token = endpoint.authToken,
                        clientId = endpoint.clientId,
                        clientName = clientName
                    )
                    webSocket.send(hello.toJson())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val parsed = BridgeControlMessage.parseOrNull(text) ?: return
                    when (parsed) {
                        is BridgeControlMessage.AuthOk -> {
                            Log.i(TAG, "[BRIDGE_RX] AUTH_OK server=${parsed.serverName} brainReady=${parsed.brainReady}")
                            authenticatedState.set(parsed)
                            if (parsed.activeIpHint.isNotBlank()) {
                                endpointPrefs.updateCachedAddress(parsed.activeIpHint, parsed.port)
                            }
                            authDeferred.complete(Result.success(parsed))
                            pendingAuthDeferred?.takeIf { !it.isCompleted }?.complete(Result.success(parsed))
                            _events.tryEmit(BridgeEvent.Authenticated(parsed))
                        }
                        else -> {
                            Log.i(TAG, "[BRIDGE_RX] ${parsed.wireType}")
                            _events.tryEmit(BridgeEvent.Control(parsed))
                        }
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (authenticatedState.get() == null) return
                    val frame = AudioFrameCodec.decodeOrNull(bytes.toByteArray()) ?: return
                    _events.tryEmit(BridgeEvent.Audio(frame))
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    handleSocketGone(webSocket, "Closed ($code): $reason", authDeferred)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    handleSocketGone(webSocket, t.message ?: "WebSocket failure", authDeferred)
                }
            }
        )
        activeWs.set(ws)
    }

    private fun handleSocketGone(
        webSocket: WebSocket,
        reason: String,
        authDeferred: CompletableDeferred<Result<BridgeControlMessage.AuthOk>>
    ) {
        if (activeWs.compareAndSet(webSocket, null)) {
            authenticatedState.set(null)
            outboundAudioQueue.clear()
        }
        if (!authDeferred.isCompleted) {
            authDeferred.complete(Result.failure(IllegalStateException(reason)))
        }
        _events.tryEmit(BridgeEvent.Disconnected(reason))
    }

    private fun triggerMdnsRefreshIfNeeded(expectedServerId: String) {
        if (!mDnsRefreshRunning.compareAndSet(false, true)) return
        scope.launch {
            try {
                val found = NsdBrainDiscovery.discoverFirst(appContext, expectedServerId = expectedServerId)
                if (found != null) {
                    Log.i(TAG, "mDNS fallback refreshed POCO endpoint -> ${found.hostIp}:${found.port}")
                    endpointPrefs.updateCachedAddress(found.hostIp, found.port)
                }
            } finally {
                mDnsRefreshRunning.set(false)
            }
        }
    }

    suspend fun pairWithPin(
        ip: String,
        port: Int,
        pin: String,
        clientName: String = Build.MODEL ?: "Redmi 7A",
        timeoutMs: Long = 5_000L
    ): Result<BridgeControlMessage.PairOk> {
        val cleanIp = ip.trim()
        val cleanPin = pin.trim()
        if (cleanIp.isBlank() || cleanPin.isBlank()) {
            return Result.failure(IllegalArgumentException("IP and PIN are required"))
        }
        val resultDeferred = CompletableDeferred<Result<BridgeControlMessage.PairOk>>()
        val client = buildClient(timeoutMs)
        val req = Request.Builder().url("ws://$cleanIp:$port/bridge").build()
        val ws = client.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val pairReq = BridgeControlMessage.PairRequest(
                        pin = cleanPin,
                        clientId = endpointPrefs.clientId,
                        clientName = clientName
                    )
                    webSocket.send(pairReq.toJson())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    when (val msg = BridgeControlMessage.parseOrNull(text)) {
                        is BridgeControlMessage.PairOk -> {
                            endpointPrefs.savePairing(
                                ip = cleanIp,
                                port = port,
                                serverId = msg.serverId,
                                serverName = msg.serverName.ifBlank { "POCO Brain" },
                                authToken = msg.authToken
                            )
                            resultDeferred.complete(Result.success(msg))
                            webSocket.close(1000, "Paired")
                        }
                        is BridgeControlMessage.PairRejected -> {
                            resultDeferred.complete(
                                Result.failure(IllegalStateException("Pairing rejected: ${msg.reason}"))
                            )
                            webSocket.close(1000, "Rejected")
                        }
                        else -> Unit
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!resultDeferred.isCompleted) {
                        resultDeferred.complete(Result.failure(t))
                    }
                }
            }
        )
        val awaited = withTimeoutOrNull(timeoutMs) { resultDeferred.await() }
        if (awaited == null) {
            ws.cancel()
            return Result.failure(IllegalStateException("Pairing timed out reaching $cleanIp:$port"))
        }
        return awaited
    }

    fun sendControl(message: BridgeControlMessage): Boolean {
        val ws = activeWs.get() ?: return false
        val ok = ws.send(message.toJson())
        Log.i(TAG, "[BRIDGE_TX] ${message.wireType} ok=$ok")
        return ok
    }

    fun enqueueAudioPacket(packet: ByteArray): Boolean {
        if (!isAuthenticated()) return false
        val noEvict = outboundAudioQueue.enqueue(packet)
        drainAudioQueueAsync()
        return noEvict
    }

    fun clearOutboundAudio() {
        outboundAudioQueue.clear()
    }

    private fun drainAudioQueueAsync() {
        if (!writerScheduled.compareAndSet(false, true)) return
        writerExecutor.execute {
            try {
                while (true) {
                    val packet = outboundAudioQueue.poll() ?: break
                    val ws = activeWs.get() ?: break
                    ws.send(packet.toByteString())
                }
            } finally {
                writerScheduled.set(false)
                if (outboundAudioQueue.stats().queuedFrames > 0 && activeWs.get() != null) {
                    drainAudioQueueAsync()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    fun acquireCallLocks() {
        try {
            if (activeWakeLock == null) {
                val pm = appContext.getSystemService(PowerManager::class.java)
                val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:BridgeCallWakeLock")
                wl?.setReferenceCounted(false)
                wl?.acquire(10 * 60 * 1_000L)
                activeWakeLock = wl
            }
        } catch (t: Throwable) {
            Log.w(TAG, "WakeLock acquire skipped: ${t.message}")
        }
        try {
            if (activeWifiLock == null) {
                val wm = appContext.getSystemService(WifiManager::class.java)
                val lockMode = WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                val wfl = wm?.createWifiLock(lockMode, "jarvis:BridgeCallWifiLock")
                wfl?.setReferenceCounted(false)
                wfl?.acquire()
                activeWifiLock = wfl
            }
        } catch (t: Throwable) {
            Log.w(TAG, "WifiLock acquire skipped: ${t.message}")
        }
    }

    fun releaseCallLocks() {
        try {
            if (activeWifiLock?.isHeld == true) activeWifiLock?.release()
        } catch (_: Throwable) {
        } finally {
            activeWifiLock = null
        }
        try {
            if (activeWakeLock?.isHeld == true) activeWakeLock?.release()
        } catch (_: Throwable) {
        } finally {
            activeWakeLock = null
        }
    }

    fun close(reason: String = "Client closed") {
        authenticatedState.set(null)
        outboundAudioQueue.clear()
        val ws = activeWs.getAndSet(null)
        try {
            ws?.close(1000, reason)
        } catch (_: Throwable) {
            ws?.cancel()
        }
        releaseCallLocks()
    }

    companion object {
        private const val TAG = "PersistentBridgeClient"
    }
}
