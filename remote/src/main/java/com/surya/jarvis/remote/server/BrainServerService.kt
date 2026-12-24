package com.surya.jarvis.remote.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.surya.jarvis.remote.R
import com.surya.jarvis.remote.audio.PocoMonitorPlayer
import com.surya.jarvis.remote.audio.PocoTtsSynthesizer
import com.surya.jarvis.remote.cloud.SuggestedReplyGenerator
import com.surya.jarvis.remote.offline.PocoLlmModelAvailability
import com.surya.jarvis.remote.offline.PocoLocalLlmEngine
import com.surya.jarvis.remote.offline.PocoOfflineBrainEngine
import com.surya.jarvis.remote.offline.PocoOfflineModelAvailability
import com.surya.jarvis.remote.offline.PocoReplyLanguagePolicy
import com.surya.jarvis.remote.offline.PocoTtsModelAvailability
import com.surya.jarvis.remote.offline.PocoWarmSttPool
import com.surya.jarvis.remote.security.EncryptedRemoteCallLogStore
import com.surya.jarvis.remote.security.PairingManager
import com.surya.jarvis.remote.security.RemoteKeystorePrefs
import com.surya.jarvis.remote.ui.RemoteMainActivity
import com.surya.jarvis.shared.model.GreetingMode
import com.surya.jarvis.shared.model.SpeechLanguage
import com.surya.jarvis.shared.protocol.BridgeControlMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Persistent foreground service on POCO M8 5G hosting BrainWebSocketServer + NsdBrainAdvertiser.
 * Uses foregroundServiceType="connectedDevice" (no dataSync daily timeout) and holds
 * WIFI_MODE_FULL_LOW_LATENCY + PARTIAL_WAKE_LOCK strictly during active calls.
 */
class BrainServerService : Service() {

    inner class LocalBinder : Binder() {
        fun service(): BrainServerService = this@BrainServerService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var prefs: RemoteKeystorePrefs
    private lateinit var pocoTts: PocoTtsSynthesizer
    private lateinit var monitorPlayer: PocoMonitorPlayer
    private val warmSttPool = PocoWarmSttPool()
    lateinit var localLlmEngine: PocoLocalLlmEngine
        private set
    lateinit var callLogStore: EncryptedRemoteCallLogStore
        private set
    val pairingManager = PairingManager()
    private var nsdAdvertiser: NsdBrainAdvertiser? = null
    private var wsServer: BrainWebSocketServer? = null
    private var uiObserverJob: Job? = null

    @Volatile
    private var activeWakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var activeWifiLock: WifiManager.WifiLock? = null

    lateinit var coordinator: BrainCallCoordinator
        private set

    override fun onCreate() {
        super.onCreate()
        prefs = RemoteKeystorePrefs(applicationContext)
        PocoOfflineModelAvailability.ensureModelDirectories(applicationContext)
        PocoLlmModelAvailability.ensureModelDirectories(applicationContext)
        PocoTtsModelAvailability.ensureModelDirectories(applicationContext)
        applicationContext.getExternalFilesDir(null)?.let { extRoot ->
            runCatching { java.io.File(extRoot, com.surya.jarvis.remote.offline.PocoDebugWavWriter.DEBUG_STT_SUBDIR).mkdirs() }
        }
        pocoTts = PocoTtsSynthesizer(applicationContext).apply {
            updateTuning(prefs.voiceTuningSnapshot())
            warmUp()
        }
        monitorPlayer = PocoMonitorPlayer()
        localLlmEngine = PocoLocalLlmEngine(applicationContext)
        callLogStore = EncryptedRemoteCallLogStore.defaultForContext(applicationContext)
        createNotificationChannel()
        warmUpSttAsync()

        coordinator = BrainCallCoordinator(
            configProvider = {
                BrainCallCoordinator.BrainSettingsSnapshot(
                    ownerName = prefs.ownerName,
                    language = prefs.language,
                    greetingMode = prefs.greetingMode,
                    customMissionText = prefs.customMissionText,
                    vadSilenceDurationMs = prefs.vadSilenceDurationMs,
                    autoReplyEnabled = prefs.autoReplyEnabled,
                    ttsOutputGain = prefs.callOutputGain
                )
            },
            serverSendControl = { msg -> wsServer?.sendControlToActive(msg) ?: false },
            serverEnqueueAudio = { pkt -> wsServer?.enqueueAudioPacketToActive(pkt) ?: false },
            serverClearAudio = { wsServer?.clearOutboundAudio() },
            onCallLocksChanged = { active ->
                if (active) acquireCallLocks() else releaseCallLocks()
            },
            engineFactory = {
                PocoOfflineBrainEngine(
                    context = applicationContext,
                    ttsSynthesizer = { text, lang -> pocoTts.synthesizePcm16k(text, lang) },
                    localLlmEngine = localLlmEngine,
                    autoReplyEnabledProvider = { coordinator.uiState.value.autoReplyEnabled },
                    warmSttPool = warmSttPool
                )
            },
            ttsSynthesizer = { text, lang -> pocoTts.synthesizePcm16k(text, lang) },
            monitorAudioSink = { pcm16k -> monitorPlayer.enqueueCallerPcm16k(pcm16k) },
            monitorToggleCallback = { enabled -> monitorPlayer.setEnabled(enabled) },
            chipRefresher = { callerText, ctx, mode, category, lang ->
                SuggestedReplyGenerator.suggestRepliesOffline(
                    callerTranscript = callerText,
                    mode = mode,
                    category = category,
                    language = lang,
                    localLlmSuggester = {
                        localLlmEngine.generateCallTurn(
                            callerText = callerText,
                            recentContext = ctx,
                            ownerName = prefs.ownerName,
                            greetingMode = mode,
                            language = lang
                        )?.suggestions
                    }
                )
            },
            onCallHistoryRecorded = { record ->
                runCatching {
                    callLogStore.saveRecord(
                        timestampMs = record.timestampMs,
                        callId = record.callId,
                        callerDisplay = record.callerDisplay,
                        callerNumberMasked = record.callerNumberMasked,
                        engineUsed = record.engineUsed,
                        category = record.category.name,
                        categoryLabel = record.category.displayLabel,
                        scamFlagged = record.scamFlagged,
                        scamReason = record.scamReason,
                        outcome = record.outcome,
                        summary = record.summary,
                        durationSec = record.durationSec,
                        transcriptLines = record.transcriptLines
                    )
                }.onFailure { err ->
                    Log.e(TAG, "Failed saving encrypted remote call record", err)
                }
            }
        )

        startForeground(
            NOTIFICATION_ID,
            buildNotification("Starting Brain Server…"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        )
        startBridgeServer()

        uiObserverJob = serviceScope.launch {
            coordinator.uiState.collect { st ->
                val text = when {
                    st.activeCall != null -> "Screening: ${st.activeCall.callerDisplay} (${st.activeCall.category.displayLabel})"
                    st.clientConnected -> "Connected: ${st.pairedClientName} · IPs: ${st.localIps.joinToString()}"
                    st.serverRunning -> "Listening :${st.listenPort} · ${st.localIps.firstOrNull() ?: "No LAN IP"}"
                    else -> st.statusMessage
                }
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIFICATION_ID, buildNotification(text))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        refreshNetworkIps()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onUnbind(intent: Intent?): Boolean = true

    fun refreshNetworkIps() {
        val ips = NetworkAddressHelper.localIpv4Addresses()
        val modelStatus = PocoOfflineModelAvailability.check(applicationContext)
        val llmStatus = PocoLlmModelAvailability.check(applicationContext)
        Log.i(
            TAG,
            "refreshNetworkIps ips=$ips offlineModel=${modelStatus.detail} llm=${llmStatus.detail}"
        )
        coordinator.updateEnvironment(
            serverRunning = wsServer != null,
            port = prefs.listenPort,
            localIps = ips,
            pairedClientName = prefs.pairedClientName,
            offlineModelReady = modelStatus.ready,
            offlineModelDetail = modelStatus.detail,
            llmReady = llmStatus.ready,
            llmDetail = llmStatus.detail,
            autoReplyEnabled = prefs.autoReplyEnabled
        )
    }

    suspend fun runLlmBenchmark(): PocoLocalLlmEngine.BenchmarkReport {
        refreshNetworkIps()
        return localLlmEngine.runBenchmark(ownerName = prefs.ownerName)
    }

    suspend fun testJarvisVoice(): String {
        val sample = if (PocoReplyLanguagePolicy.isTamilUnicodeMode(prefs.language)) {
            "வணக்கம், நான் ஜார்விஸ் பேசுகிறேன். ${prefs.ownerName} இப்போது பிஸியாக இருக்கிறார்கள், என்ன விஷயம் என்று சொல்லுங்கள்."
        } else {
            "Hello, I am Jarvis speaking for ${prefs.ownerName}. Please tell me who is calling and why."
        }
        return pocoTts.playTestSample(sample, PocoReplyLanguagePolicy.resolveReplyLanguage(prefs.language))
    }

    fun voiceStatusSummary(): String = pocoTts.voiceSummary(PocoReplyLanguagePolicy.resolveReplyLanguage(prefs.language))

    fun availableMaleVoicesFor(language: SpeechLanguage): List<PocoTtsSynthesizer.VoiceCandidate> =
        pocoTts.availableMaleVoices(language)

    fun applyVoiceTuning(config: PocoTtsSynthesizer.VoiceTuningConfig) {
        pocoTts.updateTuning(config)
    }

    fun resetVoiceTuning(): PocoTtsSynthesizer.VoiceTuningConfig {
        val defaults = prefs.resetVoiceTuningDefaults()
        pocoTts.updateTuning(defaults)
        return defaults
    }

    fun importOfflineModels(): PocoOfflineModelAvailability.Status {
        val status = PocoOfflineModelAvailability.importVerifiedModelsToInternal(applicationContext)
        warmSttPool.releaseAll()
        warmUpSttAsync()
        refreshNetworkIps()
        return status
    }

    fun notifySettingsUpdated(): Boolean {
        pocoTts.updateTuning(prefs.voiceTuningSnapshot())
        pocoTts.warmUp()
        warmUpSttAsync()
        val ips = NetworkAddressHelper.localIpv4Addresses()
        val modelStatus = PocoOfflineModelAvailability.check(applicationContext)
        val llmStatus = PocoLlmModelAvailability.check(applicationContext)
        Log.i(TAG, "notifySettingsUpdated brainReady=${modelStatus.ready} activeClients=${wsServer?.activeClientCount() ?: 0}")
        coordinator.updateEnvironment(
            serverRunning = wsServer != null,
            port = prefs.listenPort,
            localIps = ips,
            pairedClientName = prefs.pairedClientName,
            offlineModelReady = modelStatus.ready,
            offlineModelDetail = modelStatus.detail,
            llmReady = llmStatus.ready,
            llmDetail = llmStatus.detail,
            autoReplyEnabled = prefs.autoReplyEnabled
        )
        wsServer?.pushAuthOkToActive()
        return modelStatus.ready
    }

    fun generatePairingPin(): PairingManager.PinSnapshot {
        val snap = pairingManager.generatePin()
        coordinator.updatePinState(snap.pin, snap.expiresAtMs)
        return snap
    }

    fun unpairClient() {
        prefs.clearPairedClient()
        coordinator.endActiveCallSession("Unpaired", notifyBridge = true)
        coordinator.updateEnvironment(
            serverRunning = wsServer != null,
            port = prefs.listenPort,
            localIps = NetworkAddressHelper.localIpv4Addresses(),
            pairedClientName = "",
            statusMessage = "Client unpaired"
        )
    }

    private fun startBridgeServer() {
        val port = prefs.listenPort
        val server = BrainWebSocketServer(
            listenPort = port,
            pairingManager = pairingManager,
            authStore = object : BrainWebSocketServer.AuthStore {
                override fun serverId(): String = prefs.serverId
                override fun serverName(): String = android.os.Build.MODEL ?: "POCO Brain"
                override fun activeIpHint(): String = NetworkAddressHelper.localIpv4Addresses().firstOrNull().orEmpty()
                override fun brainReady(): Boolean = PocoOfflineModelAvailability.check(applicationContext).ready
                override fun greetingMode(): GreetingMode = prefs.greetingMode
                override fun language(): SpeechLanguage = prefs.language
                override fun expectedTokenHashFor(clientId: String): String? {
                    val savedId = prefs.pairedClientId
                    if (savedId.isNotBlank() && savedId != clientId) return null
                    return prefs.pairedTokenHash.takeIf { it.isNotBlank() }
                }

                override fun savePairing(clientId: String, clientName: String, tokenHashHex: String) {
                    prefs.savePairedClient(clientId, clientName, tokenHashHex)
                    coordinator.updatePinState(null, 0L)
                    refreshNetworkIps()
                }
            },
            listener = coordinator
        )
        wsServer = server
        try {
            server.start()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed starting WebSocket server on port $port", t)
            coordinator.onServerError(t.message ?: "Bind failed")
        }

        val advertiser = NsdBrainAdvertiser(applicationContext)
        nsdAdvertiser = advertiser
        advertiser.start(port = port, serverId = prefs.serverId)
        refreshNetworkIps()
    }

    @Suppress("DEPRECATION")
    private fun acquireCallLocks() {
        try {
            if (activeWakeLock == null) {
                val pm = getSystemService(PowerManager::class.java)
                val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvisremote:ActiveCallWakeLock")
                wl?.setReferenceCounted(false)
                wl?.acquire(10 * 60 * 1_000L)
                activeWakeLock = wl
            }
        } catch (t: Throwable) {
            Log.w(TAG, "WakeLock acquire skipped: ${t.message}")
        }
        try {
            if (activeWifiLock == null) {
                val wm = getSystemService(WifiManager::class.java)
                val wfl = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "jarvisremote:ActiveCallWifiLock")
                wfl?.setReferenceCounted(false)
                wfl?.acquire()
                activeWifiLock = wfl
            }
        } catch (t: Throwable) {
            Log.w(TAG, "WifiLock acquire skipped: ${t.message}")
        }
    }

    private fun releaseCallLocks() {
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

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Jarvis Remote Brain Server",
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, RemoteMainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_hud_live)
            .setContentTitle("Jarvis Remote Brain")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    private fun warmUpSttAsync() {
        serviceScope.launch(Dispatchers.IO) {
            val st = PocoOfflineModelAvailability.check(applicationContext)
            if (!st.ready || st.engineKind == null) return@launch
            val lang = PocoOfflineModelAvailability.whisperLanguageFor(prefs.language)
            runCatching {
                val t0 = android.os.SystemClock.elapsedRealtime()
                warmSttPool.warmUp(
                    modelDir = st.modelDir,
                    kind = st.engineKind,
                    language = lang,
                    numThreads = PocoOfflineModelAvailability.DEFAULT_STT_THREADS
                )
                Log.i(TAG, "[STT_WARM] Pre-warmed ${st.engineKind} (${st.modelDir.name}, lang=${lang.ifBlank { "auto" }}) in ${android.os.SystemClock.elapsedRealtime() - t0}ms")
            }.onFailure { err ->
                Log.w(TAG, "[STT_WARM] Pre-warm failed: ${err.message}")
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_CRITICAL && coordinator.uiState.value.activeCall == null) {
            serviceScope.launch {
                localLlmEngine.unload()
            }
            warmSttPool.releaseAll()
        }
    }

    override fun onDestroy() {
        uiObserverJob?.cancel()
        coordinator.endActiveCallSession("Service stopping", notifyBridge = false)
        nsdAdvertiser?.stop()
        wsServer?.shutdownCleanly()
        monitorPlayer.release()
        pocoTts.shutdown()
        warmSttPool.releaseAll()
        kotlinx.coroutines.runBlocking { runCatching { localLlmEngine.unload() } }
        releaseCallLocks()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "BrainServerService"
        private const val CHANNEL_ID = "jarvis_remote_brain_channel"
        private const val NOTIFICATION_ID = 4101

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context.applicationContext, BrainServerService::class.java)
            )
        }
    }
}
