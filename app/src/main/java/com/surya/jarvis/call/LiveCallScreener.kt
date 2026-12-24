package com.surya.jarvis.call

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telecom.Call
import android.util.Log
import com.surya.jarvis.audio.AudioFrameTelemetry
import com.surya.jarvis.audio.AudioConfig
import com.surya.jarvis.audio.CallAudioCapture
import com.surya.jarvis.audio.CallAudioPlayer
import com.surya.jarvis.audio.EnergyVad
import com.surya.jarvis.audio.LineNoiseCalibrator
import com.surya.jarvis.audio.PlaybackDrainAwaiter
import com.surya.jarvis.audio.WavCodec
import com.surya.jarvis.bridge.RemoteBrainSpeechEngine
import com.surya.jarvis.cloud.CallCategory
import com.surya.jarvis.cloud.EngineEvent
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.LiveSpeechEngine
import com.surya.jarvis.cloud.SessionConfig
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.data.M1Prefs
import com.surya.jarvis.data.ScreeningEngineMode
import com.surya.jarvis.offline.OfflineModelAvailability
import com.surya.jarvis.offline.OfflineSpeechEngine
import com.surya.jarvis.security.EncryptedCallLogStore
import com.surya.jarvis.security.EncryptedMessageStore
import com.surya.jarvis.security.KeystoreCrypto
import com.surya.jarvis.security.KeystorePrefs
import com.surya.jarvis.security.ScamGuard
import com.surya.jarvis.security.ScamBannerText
import com.surya.jarvis.security.TranscriptDebugStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Milestone 2 Sub-step 3 coordinator wiring CallAudioCapture + EnergyVad + BargeInController +
 * ScamGuard + GeminiLiveEngine + CallAudioPlayer on a live screened call.
 *
 * Uses the exact M1-proven TX config (USAGE_MEDIA + TYPE_TELEPHONY, 16 kHz mono, no LOW_LATENCY)
 * with fixed volume, logs VOICE_DOWNLINK RMS while Jarvis is speaking to monitor echo/leakage,
 * tracks per-turn latency, updates in-memory tool state, and handles mid-call failures cleanly.
 */
class LiveCallScreener(
    private val context: Context,
    private val onStatusUpdate: (String) -> Unit,
    private val onHangUpRequest: (String) -> Unit,
    private val preconnectedEngine: LiveSpeechEngine? = null,
    private val preconnectedConfig: SessionConfig? = null,
    private val callerNumber: String = "",
    private val contactName: String = "",
    private val engineModeName: String = ScreeningEngineMode.OFFLINE_AI.name,
    private val engineAlreadyConnected: Boolean = preconnectedEngine != null,
    private val adoptedCapture: CallAudioCapture? = null,
    private val adoptedPlayer: CallAudioPlayer? = null,
    private val playGreetingOnStart: Boolean = true,
    adoptedCategory: CallCategory = CallCategory.UNKNOWN,
    adoptedScamFlagged: Boolean = false,
    adoptedScamReason: String = "",
    adoptedTranscriptLines: List<String> = emptyList(),
    adoptedCallerTranscripts: List<String> = emptyList()
) {

    data class LiveToolState(
        var screeningState: CallScreeningState = CallScreeningState.Answering,
        var category: CallCategory = CallCategory.UNKNOWN,
        var scamFlagged: Boolean = false,
        var scamReason: String = "",
        var summary: String = ""
    )

    private val appContext = context.applicationContext
    private val m1Prefs = M1Prefs(appContext)
    private val ksPrefs = KeystorePrefs(appContext)

    val capture = adoptedCapture ?: CallAudioCapture(appContext)
    val player = adoptedPlayer ?: CallAudioPlayer(appContext)
    val toolState = LiveToolState(
        category = adoptedCategory,
        scamFlagged = adoptedScamFlagged,
        scamReason = adoptedScamReason
    )

    private val engine: LiveSpeechEngine = preconnectedEngine ?: RemoteBrainSpeechEngine(appContext)
    private val vad = EnergyVad()
    private val bargeIn = BargeInController()
    private val scamGuard = ScamGuard(ksPrefs.userScamKeywords())
    private val watchdog = ConnectionWatchdog(timeoutMs = WATCHDOG_TIMEOUT_MS)
    private val offlineIdlePolicy: OfflineIdleSilencePolicy? = if (!engine.isCloudEngine) {
        OfflineIdleSilencePolicy(
            idleTurnTimeoutMs = OFFLINE_IDLE_SILENCE_TURN_MS,
            maxCallDurationMs = m1Prefs.maxCallMinutes * 60_000L
        )
    } else {
        null
    }
    private val latencyTracker = TurnLatencyTracker()
    private val callTurnLatencyTracker = CallTurnLatencyTracker()
    private val bargeInAudioBuffer = BargeInAudioBuffer(maxFrames = 25)
    private val playbackRmsMonitor = PlaybackRmsMonitor()
    private val audioFrameTelemetry = AudioFrameTelemetry()
    private val lineNoiseCalibrator = LineNoiseCalibrator()
    private val networkTelemetry = ScreeningNetworkTelemetry(appContext)
    private val transcriptDebugStore = TranscriptDebugStore(
        file = File(appContext.filesDir, "debug-transcripts.log"),
        encryptLine = KeystoreCrypto::encryptBase64
    )
    private val messageStore = EncryptedMessageStore(
        directory = File(appContext.filesDir, "messages"),
        pairedCallLogsDir = File(appContext.filesDir, "call_logs")
    )
    private val callLogStore = EncryptedCallLogStore(
        directory = File(appContext.filesDir, "call_logs"),
        pairedMessagesDir = File(appContext.filesDir, "messages")
    )
    private val offlineAudioBackupLock = Any()
    private val offlineAudioBackup = ByteArrayOutputStream()
    private val offlineActiveUtteranceAudio = ByteArrayOutputStream()
    private val callLogSaved = AtomicBoolean(false)
    private val uiBubbleSeq = AtomicLong(1L)
    @Volatile
    private var activeCallerBubbleId: Long? = null
    @Volatile
    private var activeJarvisBubbleId: Long? = null
    private val liveTranscriptHistory = adoptedTranscriptLines.toMutableList()
    @Volatile
    private var takenOverFlag = false
    @Volatile
    private var endedEarlyReason: String? = null
    @Volatile
    private var savedOfflineAudioFile: String? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stopped = AtomicBoolean(false)
    private val terminatingWithFallback = AtomicBoolean(false)
    private val handedOff = AtomicBoolean(false)
    private val recoveryPromptPending = AtomicBoolean(false)
    private var forwardedFramesInUtterance = 0
    private var captureFramesInWindow = 0
    private var forwardedFramesInWindow = 0
    private val callerTranscripts = adoptedCallerTranscripts.toMutableList()
    private val modelTurnTranscript = StringBuilder()
    private var frameWindowStartedAtMs = 0L
    @Volatile
    private var calibrationReady = false
    @Volatile
    private var calibratedBargeInThresholdRms = 240.0
    @Volatile
    private var cachedGreetingStartedAtElapsedMs: Long? = null
    @Volatile
    private var greetingPending = false
    @Volatile
    private var bargeInEnabled = true
    @Volatile
    private var playbackDrainSignal: CompletableDeferred<Unit>? = null

    @Volatile
    private var endCallSequence: EndCallSequence? = null

    @Volatile
    private var liveConnected = false

    private val greetingPlaybackGate = CachedGreetingPlaybackGate()

    @Volatile
    private var language: SpeechLanguage = preconnectedConfig?.language ?: ksPrefs.language

    @Volatile
    private var mode: GreetingMode = preconnectedConfig?.greetingMode ?: ksPrefs.greetingMode

    private var watchdogJob: Job? = null
    private var maxCallRunnable: Runnable? = null

    fun start() {
        Log.i(
            TAG,
            "[SCREENER_START] engine=${engine::class.java.simpleName} isCloud=${engine.isCloudEngine} alreadyConnected=$engineAlreadyConnected playGreetingOnStart=$playGreetingOnStart"
        )

        val now = System.currentTimeMillis()
        val greetingPath = ScreeningPolicy.assetPath(PromptKind.GREETING, mode, language)
        val resolvedVoice = preconnectedConfig?.voiceName ?: ksPrefs.resolvedVoiceFor(language)
        Log.i(TAG, "Live session voice configured: voice=$resolvedVoice language=$language greetingPath=$greetingPath ts=$now")
        watchdog.reset(SystemClock.elapsedRealtime())
        offlineIdlePolicy?.onSessionStarted(SystemClock.elapsedRealtime())
        scheduleMaxCallCap()

        val playbackListener = object : CallAudioPlayer.Listener {
            override fun onPlaybackStatus(status: String) {
                Log.i(TAG, "Player status: $status")
            }

            override fun onRoutedDevice(description: String, isTelephony: Boolean) {
                Log.i(TAG, "Player routed device -> $description (isTelephony=$isTelephony)")
                if (!isTelephony && !m1Prefs.acousticFallbackEnabled) {
                    handleFailure("AudioTrack did not route to TYPE_TELEPHONY: $description")
                }
            }

            override fun onPlaybackError(error: String) {
                Log.e(TAG, "Player error: $error")
            }

            override fun onPlaybackFinished() {
                Log.i(TAG, "Player stream finished")
            }

            override fun onPlaybackDrained() {
                bargeIn.onPlaybackStopped()
                cachedGreetingStartedAtElapsedMs = null
                bargeInAudioBuffer.clear()
                endCallSequence?.onPlaybackDrained(SystemClock.elapsedRealtime())
                playbackDrainSignal?.complete(Unit)
                val drainedAt = SystemClock.elapsedRealtime()
                offlineIdlePolicy?.onPlaybackDrained(drainedAt)
                if (recoveryPromptPending.compareAndSet(true, false)) {
                    Log.i(TAG, "Still-there recovery prompt drained; watchdog remains armed ts=$drainedAt")
                } else {
                    Log.i(TAG, "Playback queue drained; caller audio forwarding resumed ts=$drainedAt")
                }
            }
        }

        if (adoptedPlayer != null) {
            player.updateStreamListener(playbackListener)
        } else {
            player.startStream(
                label = "JarvisLiveScreen",
                acousticFallbackEnabled = m1Prefs.acousticFallbackEnabled,
                listener = playbackListener
            )
        }

        val sessionConfig = preconnectedConfig ?: ScreeningSessionBootstrap.buildConfig(
            apiKey = "",
            modelId = ksPrefs.geminiModelId,
            ownerName = ksPrefs.ownerName,
            language = language,
            greetingMode = mode,
            voiceName = resolvedVoice,
            customMissionText = ksPrefs.customMissionText,
            reduceGeminiThinking = ksPrefs.reduceGeminiThinking,
            endSilenceMs = ksPrefs.vadSilenceDurationMs,
            startOfSpeechSensitivity = ksPrefs.vadStartSensitivity,
            prefixPaddingMs = ksPrefs.vadPrefixPaddingMs,
            endOfSpeechSensitivity = ksPrefs.vadEndSensitivity.takeUnless { it == "DEFAULT" },
            halfDuplexGateEnabled = m1Prefs.halfDuplexEnabled
        )
        if (!engineAlreadyConnected) {
            ScreeningSessionBootstrap.start(
                scope = scope,
                engine = engine,
                config = sessionConfig,
                greetingText = if (playGreetingOnStart) ScreeningPolicy.greetingText(mode, language) else "",
                onEvent = ::handleEngineEvent
            )
            if (!engine.isCloudEngine) {
                scope.launch {
                    delay(CallController.OFFLINE_INIT_TIMEOUT_MS)
                    if (!liveConnected && !stopped.get() && !terminatingWithFallback.get() && !handedOff.get()) {
                        handleFailure("Offline STT init timed out")
                    }
                }
            }
        } else {
            ScreeningSessionBootstrap.startConnected(
                scope = scope,
                engine = engine,
                greetingText = if (playGreetingOnStart) ScreeningPolicy.greetingText(mode, language) else "",
                onEvent = ::handleEngineEvent
            )
        }

        if (engine.isCloudEngine && engine !is com.surya.jarvis.bridge.RemoteBrainSpeechEngine) {
            scope.launch {
                while (isActive && !stopped.get() && !terminatingWithFallback.get()) {
                    val elapsedMs = SystemClock.elapsedRealtime()
                    val sendStats = engine.audioSendStats()
                    watchdog.onSendQueueSizeChanged(elapsedMs, sendStats.queueSizeBytes)
                    val network = networkTelemetry.snapshot()
                    Log.i(
                        TAG,
                        "NETWORK_1S wsQueueSizeBytes=${sendStats.queueSizeBytes} queuedBytes=${sendStats.queueSizeBytes} " +
                            "sendFailures=${sendStats.sendFailures} activeTransport=${network.transport} " +
                            "wifiRssiDbm=${network.wifiRssiDbm ?: "na"} " +
                            "wifiLinkSpeedMbps=${network.wifiLinkSpeedMbps ?: "na"} " +
                            "cellularNetworkType=${network.cellularNetworkType ?: "na"}"
                    )
                    delay(1_000L)
                }
            }
            scope.launch {
                var nextProbeAtMs = SystemClock.elapsedRealtime()
                while (isActive && !stopped.get() && !terminatingWithFallback.get()) {
                    val waitMs = nextProbeAtMs - SystemClock.elapsedRealtime()
                    if (waitMs > 0L) delay(waitMs)
                    val result = networkTelemetry.probeRtt()
                    engine.onNetworkRttResult(result.healthy, result.rttMs)
                    Log.i(
                        TAG,
                        "NETWORK_RTT rttMs=${result.rttMs ?: "timeout"} healthy=${result.healthy} " +
                            "httpCode=${result.httpCode ?: "na"} failure=${result.failure ?: "none"}"
                    )
                    nextProbeAtMs += 2_000L
                    val completedAtMs = SystemClock.elapsedRealtime()
                    if (nextProbeAtMs < completedAtMs) nextProbeAtMs = completedAtMs
                }
            }
        }

        if (engine.isCloudEngine && engine !is com.surya.jarvis.bridge.RemoteBrainSpeechEngine) {
            watchdogJob = scope.launch {
                while (isActive && !stopped.get() && !terminatingWithFallback.get()) {
                    delay(1000L)
                    val elapsedMs = SystemClock.elapsedRealtime()
                    val queueSizeBytes = engine.audioSendStats().queueSizeBytes
                    when (watchdog.takeTimeoutAction(elapsedMs, queueSizeBytes)) {
                        ConnectionWatchdog.TimeoutAction.PLAY_STILL_THERE -> {
                            Log.w(TAG, "Watchdog first expiry after silence and empty send queue; playing still-there once")
                            playStillTherePrompt()
                        }
                        ConnectionWatchdog.TimeoutAction.END_CALL -> {
                            Log.e(TAG, "Watchdog ending call after 30s without inbound server events and empty send queue")
                            handleFailure("Connection watchdog: no inbound server event for 30s")
                            break
                        }
                        ConnectionWatchdog.TimeoutAction.NONE -> Unit
                    }
                }
            }
        } else {
            watchdogJob = scope.launch {
                while (isActive && !stopped.get() && !terminatingWithFallback.get()) {
                    delay(500L)
                    when (offlineIdlePolicy?.tick(SystemClock.elapsedRealtime())) {
                        OfflineIdleSilencePolicy.Action.ADVANCE_SILENCE_TURN -> {
                            Log.i(TAG, "Offline idle silence timeout reached; advancing silence prompt turn")
                            (engine as? OfflineSpeechEngine)?.onCallerSilenceTurn()
                        }
                        OfflineIdleSilencePolicy.Action.HANGUP_MAX_CALL_LENGTH -> {
                            triggerOfflineMaxCallHangup()
                            break
                        }
                        OfflineIdleSilencePolicy.Action.NONE, null -> Unit
                    }
                }
            }
        }

        val captureListener = object : CallAudioCapture.StreamListener {
            override fun onStreamStarted(sourceName: String, halSampleRateHz: Int) {
                Log.i(TAG, "Downlink capture stream started: source=$sourceName, halRate=${halSampleRateHz}Hz ts=${System.currentTimeMillis()} (line-noise calibration runs alongside greeting)")
            }

            override fun onPcm16kFrame(pcm16Le: ByteArray, sampleCount: Int, rms: Double, peak: Int) {
                if (stopped.get() || terminatingWithFallback.get()) return
                val ts = System.currentTimeMillis()
                val elapsedMs = SystemClock.elapsedRealtime()
                captureFramesInWindow++
                if (frameWindowStartedAtMs == 0L) frameWindowStartedAtMs = ts

                val playerWriting = player.isActivelyWriting()
                playbackRmsMonitor.record(rms, playerWriting, ts)?.let { stats ->
                    Log.i(
                        TAG,
                        "VOICE_DOWNLINK RMS 1s: JarvisPlaying frames=${stats.playbackFrames} avg=${"%.1f".format(stats.playbackAverageRms)} peak=${"%.1f".format(stats.playbackMaxRms)}; silent frames=${stats.silentFrames} avg=${"%.1f".format(stats.silentAverageRms)} peak=${"%.1f".format(stats.silentMaxRms)}"
                    )
                }

                val vadDecision = vad.processFrame(pcm16Le, sampleCount * 2)
                val jarvisPlaying = bargeIn.isJarvisSpeaking || playerWriting
                audioFrameTelemetry.record(
                    rms = rms,
                    vadSpeech = vadDecision.state != EnergyVad.State.SILENCE,
                    jarvisPlaying = jarvisPlaying,
                    playerWriting = playerWriting,
                    nowMs = elapsedMs
                )?.forEach { stats ->
                    Log.i(
                        TAG,
                        "AUDIO_RMS_1S class=${if (stats.vadSpeech) "VAD_SPEECH" else "VAD_NOISE"} " +
                            "frames=${stats.frames} p50=${"%.1f".format(stats.p50Rms)} " +
                            "p95=${"%.1f".format(stats.p95Rms)} max=${"%.1f".format(stats.maxRms)} " +
                            "jarvisPlaying=${stats.jarvisPlaying} playerWriting=${stats.playerWriting}"
                    )
                }
                if (!calibrationReady) {
                    lineNoiseCalibrator.record(
                        rms = rms,
                        isVadNoise = GreetingPlaybackPolicy.isCalibrationNoise(
                            vadSpeech = vadDecision.state != EnergyVad.State.SILENCE,
                            playerWriting = playerWriting || bargeIn.isJarvisSpeaking
                        ),
                        nowMs = elapsedMs
                    )
                    lineNoiseCalibrator.finish(elapsedMs)?.let { threshold ->
                        calibratedBargeInThresholdRms = threshold
                        calibrationReady = true
                        Log.i(TAG, "Barge-in line-noise calibration complete: thresholdRms=${"%.1f".format(threshold)} windowMs=1500 multiplier=3.0")
                    }
                }
                if (vadDecision.event == EnergyVad.Event.SPEECH_STARTED) {
                    watchdog.onCallerSpeechStarted(elapsedMs)
                    offlineIdlePolicy?.onCallerSpeechActive(true, elapsedMs)
                    if (!engine.isCloudEngine && !playerWriting && !bargeIn.isJarvisSpeaking) {
                        synchronized(offlineAudioBackupLock) {
                            offlineActiveUtteranceAudio.reset()
                            offlineActiveUtteranceAudio.write(pcm16Le, 0, sampleCount * 2)
                        }
                    }
                    endCallSequence?.let { sequence ->
                        sequence.onCallerSpeech()
                        if (sequence.state == EndCallSequence.State.CANCELLED) {
                            Log.i(TAG, "Caller resumed during end-call sequence; cancelling hangup")
                            player.flushStream()
                            bargeIn.onPlaybackStopped()
                            bargeInEnabled = true
                        }
                    }
                    forwardedFramesInUtterance = 0
                    callTurnLatencyTracker.beginTurn()
                    Log.i(TAG, "Caller speech started (threshold=${"%.1f".format(vadDecision.speechThresholdRms)}) ts=$ts")
                }
                val utteranceComplete = vadDecision.event == EnergyVad.Event.UTTERANCE_COMPLETE
                if (!engine.isCloudEngine && vadDecision.isSpeechActive && !playerWriting && !bargeIn.isJarvisSpeaking) {
                    synchronized(offlineAudioBackupLock) {
                        if (offlineAudioBackup.size() + offlineActiveUtteranceAudio.size() < MAX_OFFLINE_AUDIO_BACKUP_BYTES) {
                            offlineActiveUtteranceAudio.write(pcm16Le, 0, sampleCount * 2)
                        }
                    }
                }
                if (utteranceComplete) {
                    if (!engine.isCloudEngine) {
                        val pcm = vadDecision.utterancePcm
                        synchronized(offlineAudioBackupLock) {
                            if (offlineAudioBackup.size() < MAX_OFFLINE_AUDIO_BACKUP_BYTES) {
                                if (pcm != null && pcm.isNotEmpty()) {
                                    offlineAudioBackup.write(pcm)
                                } else if (offlineActiveUtteranceAudio.size() > 0) {
                                    offlineAudioBackup.write(offlineActiveUtteranceAudio.toByteArray())
                                }
                            }
                            offlineActiveUtteranceAudio.reset()
                        }
                    }
                    latencyTracker.markCallerStopped(ts)
                    callTurnLatencyTracker.markVadEnd(elapsedMs)
                    watchdog.onCallerSpeechStopped(elapsedMs)
                    offlineIdlePolicy?.onCallerSpeechActive(false, elapsedMs)
                    Log.i(
                        TAG,
                        "VAD utterance complete (${vadDecision.utteranceMs}ms, reason=${vadDecision.endReason}, floor=${"%.1f".format(vadDecision.noiseFloorRms)}) ts=$ts"
                    )
                    logCallTurnLatency("vadEnd")
                }

                val halfDuplexGateEnabled = m1Prefs.halfDuplexEnabled
                val bargeResult = if (
                    bargeInEnabled &&
                    GreetingPlaybackPolicy.isBargeInAllowed(
                        nowMs = elapsedMs,
                        greetingStartedAtMs = cachedGreetingStartedAtElapsedMs,
                        calibrationReady = calibrationReady
                    )
                ) {
                    bargeIn.onFrame(
                        vadDecision,
                        AudioConfig.FRAME_DURATION_MS.toLong(),
                        minimumSpeechRms = calibratedBargeInThresholdRms
                    )
                } else {
                    BargeInController.BargeInResult(
                        BargeInController.Action.NONE,
                        0L,
                        0L,
                        null
                    )
                }
                if (bargeResult.action == BargeInController.Action.INTERRUPT_JARVIS) {
                    Log.i(TAG, "Barge-in detected in ${bargeResult.detectionLatencyMs}ms (accum=${bargeResult.accumulatedSpeechMs}ms); flushing AudioTrack ts=$ts")
                    player.flushStream()
                    bargeIn.onPlaybackStopped()
                    toolState.screeningState = CallScreeningTransitionTable.apply(
                        toolState.screeningState,
                        ScreeningEvent.BargeIn
                    ).next
                    onStatusUpdate("Screening: caller interrupted (Listening)")
                }

                if (liveConnected) {
                    val skipNoiseUnderBackpressure = engine.isCloudEngine &&
                        WebSocketBackpressurePolicy.shouldSkipIdleNoiseFrame(
                            queueSizeBytes = engine.audioSendStats().queueSizeBytes,
                            isSpeechActive = vadDecision.isSpeechActive,
                            utteranceComplete = utteranceComplete
                        )
                    if (!skipNoiseUnderBackpressure) {
                        CallerAudioGate.forwardFrame(
                            frame = pcm16Le,
                            gateEnabled = halfDuplexGateEnabled,
                            jarvisSpeaking = jarvisPlaying,
                            playerWriting = playerWriting,
                            bargeInConfirmed = bargeResult.action == BargeInController.Action.INTERRUPT_JARVIS,
                            onsetBuffer = bargeInAudioBuffer
                        ) { frame ->
                            val accepted = engine.sendAudioAndReport(frame, frame.size)
                            if (accepted) {
                                forwardedFramesInWindow++
                                forwardedFramesInUtterance++
                                callTurnLatencyTracker.markForwardedFrame(elapsedMs)
                            }
                            accepted
                        }
                    }
                } else {
                    CallerAudioGate.forwardFrame(
                        frame = pcm16Le,
                        gateEnabled = halfDuplexGateEnabled,
                        jarvisSpeaking = jarvisPlaying,
                        playerWriting = playerWriting,
                        bargeInConfirmed = bargeResult.action == BargeInController.Action.INTERRUPT_JARVIS,
                        onsetBuffer = bargeInAudioBuffer
                    ) { frame ->
                        engine.recordCallerAudioFrame(frame, frame.size)
                        true
                    }
                }
                if (utteranceComplete) {
                    val forwardedForUtterance = forwardedFramesInUtterance
                    val queueSizeBytes = engine.audioSendStats().queueSizeBytes
                    if (watchdog.onUtteranceForwarded(elapsedMs, forwardedForUtterance, queueSizeBytes)) {
                        engine.onCallerUtteranceForwarded()
                        Log.i(TAG, "Watchdog armed after VAD utterance with $forwardedForUtterance accepted audio frames queueBytes=$queueSizeBytes ts=$ts")
                    } else {
                        Log.i(TAG, "Watchdog not armed: VAD utterance had no accepted audio frames ts=$ts")
                    }
                    forwardedFramesInUtterance = 0
                }
                if (ts - frameWindowStartedAtMs >= 1_000L) {
                    Log.i(
                        TAG,
                        "Audio frames 1s: capture=$captureFramesInWindow sendAudioAccepted=$forwardedFramesInWindow " +
                            "jarvisPlaying=$jarvisPlaying bargeInSpeaking=${bargeIn.isJarvisSpeaking} " +
                            "playerWriting=$playerWriting"
                    )
                    captureFramesInWindow = 0
                    forwardedFramesInWindow = 0
                    frameWindowStartedAtMs = ts
                }
            }

            override fun onStreamError(message: String) {
                Log.e(TAG, "Downlink capture error: $message")
                if (!stopped.get()) {
                    onStatusUpdate("Capture warning: $message")
                }
            }

            override fun onStreamStopped() {
                Log.i(TAG, "Downlink capture stream stopped")
            }
        }
        if (adoptedCapture != null) {
            capture.updateStreamListener(captureListener)
        } else {
            capture.startStreamingCapture(captureListener)
        }
    }

    private fun handleEngineEvent(ev: EngineEvent) {
        if (stopped.get() || terminatingWithFallback.get()) return
        val now = System.currentTimeMillis()

        when (ev) {
            EngineEvent.Connected -> {
                liveConnected = true
                toolState.screeningState = CallScreeningTransitionTable.apply(
                    toolState.screeningState,
                    ScreeningEvent.CallActive
                ).next
                publishLiveUiMeta()
                onStatusUpdate(
                    if (!playGreetingOnStart && !engine.isCloudEngine) {
                        "Switched to Offline AI — listening"
                    } else {
                        "Screening active (${if (engine.isCloudEngine) "Gemini Live connected" else "Offline AI ready"})"
                    }
                )
                if (playGreetingOnStart) {
                    greetingPending = true
                    maybeStartInitialGreeting()
                }
            }

            EngineEvent.ConnectionRetrying -> {
                liveConnected = false
                onStatusUpdate("Retrying Gemini without reduced thinking")
            }

            is EngineEvent.AudioOut -> {
                watchdog.onServerActivity(SystemClock.elapsedRealtime())
                endCallSequence?.onModelAudioQueued()
                callTurnLatencyTracker.markAudio(SystemClock.elapsedRealtime())
                latencyTracker.markFirstJarvisAudio(now)?.let { turnMs ->
                    Log.i(TAG, "Turn latency (caller stopped -> first Jarvis audio) = ${turnMs}ms")
                }
                if (!bargeIn.isJarvisSpeaking) {
                    bargeIn.onPlaybackStarted()
                    offlineIdlePolicy?.onPlaybackStarted()
                    toolState.screeningState = CallScreeningTransitionTable.apply(
                        toolState.screeningState,
                        ScreeningEvent.ResponseStarted
                    ).next
                    publishLiveUiMeta()
                }
                player.enqueuePcmAtSampleRate(ev.pcm16k, ev.sampleRateHz)
            }

            is EngineEvent.CallerTranscript -> {
                watchdog.onServerActivity(SystemClock.elapsedRealtime())
                modelTurnTranscript.clear()
                activeJarvisBubbleId = null
                val bubbleId = activeCallerBubbleId ?: uiBubbleSeq.getAndIncrement().also {
                    activeCallerBubbleId = it
                }
                CallController.upsertLiveTranscript(
                    CallController.LiveTranscriptLine(
                        id = bubbleId,
                        fromJarvis = false,
                        text = ev.text,
                        isPartial = !ev.isFinal
                    )
                )
                if (ev.isFinal) {
                    activeCallerBubbleId = null
                    synchronized(liveTranscriptHistory) { liveTranscriptHistory += "Caller: ${ev.text}" }
                }
                transcriptDebugStore.append(
                    enabled = ksPrefs.saveTranscriptsForDebug,
                    speaker = "caller",
                    text = ev.text,
                    timestampMs = now
                )
                if (language == SpeechLanguage.AUTO && ev.isFinal) {
                    language = ScreeningPolicy.detectAutoLanguage(ev.text)
                    Log.i(TAG, "Auto language selected from first caller utterance: $language")
                }
                val result = scamGuard.evaluate(ev.text, isFinal = ev.isFinal, mode = mode, nowMs = now)
                val inferredCategory = LiveCallCategoryClassifier.classify(ev.text)
                if (result.tier == ScamGuard.Tier.TIER_1_HARD_BLOCK) {
                    toolState.category = CallCategory.SCAM
                } else if (inferredCategory == CallCategory.SCAM && !engine.isCloudEngine && result.tier == ScamGuard.Tier.TIER_2_SOFT_FLAG) {
                    // Keep primary non-scam category for soft-flagged terms until Tier-1 confirmed
                } else if (inferredCategory != CallCategory.UNKNOWN) {
                    toolState.category = inferredCategory
                }
                if (ev.isFinal) {
                    synchronized(callerTranscripts) {
                        callerTranscripts += ev.text
                    }
                    callTurnLatencyTracker.markInputTranscriptionEnd(SystemClock.elapsedRealtime())
                }
                publishLiveUiMeta()
                onStatusUpdate("Screening [${toolState.category.displayLabel}]")
                if (ev.isFinal || result.action != ScamGuard.Action.NONE) {
                    Log.i(
                        TAG,
                        "ScamGuard decision ts=$now isFinal=${ev.isFinal} mode=$mode tier=${result.tier} action=${result.action} rule=${result.matchedRule}"
                    )
                }
                when (result.action) {
                    ScamGuard.Action.PAUSE_AND_WARN -> {
                        Log.w(TAG, "ScamGuard partial pause/warn: rule=${result.matchedRule} ts=$now")
                        player.flushStream()
                        engine.interrupt()
                        onStatusUpdate("Scam check paused Jarvis. ${ScamBannerText.forRule(result.matchedRule)}")
                    }

                    ScamGuard.Action.CONFIRM_SCAM_HANGUP -> {
                        Log.e(TAG, "ScamGuard CONFIRMED SCAM: rule=${result.matchedRule} ts=$now")
                        handleScamBlocked(ScamBannerText.forRule(result.matchedRule))
                    }

                    ScamGuard.Action.SOFT_FLAG -> {
                        Log.i(TAG, "ScamGuard soft flag [${result.matchedRule}] ts=$now")
                    }

                    ScamGuard.Action.NONE -> {}
                }
            }

            is EngineEvent.JarvisTranscript -> {
                watchdog.onServerActivity(SystemClock.elapsedRealtime())
                modelTurnTranscript.append(ev.text).append(' ')
                val jBubbleId = activeJarvisBubbleId ?: uiBubbleSeq.getAndIncrement().also {
                    activeJarvisBubbleId = it
                }
                CallController.upsertLiveTranscript(
                    CallController.LiveTranscriptLine(
                        id = jBubbleId,
                        fromJarvis = true,
                        text = modelTurnTranscript.toString().trim(),
                        isPartial = !ev.isFinal
                    )
                )
                transcriptDebugStore.append(
                    enabled = ksPrefs.saveTranscriptsForDebug,
                    speaker = "jarvis",
                    text = ev.text,
                    timestampMs = now
                )
            }

            is EngineEvent.ToolCall -> {
                watchdog.onServerActivity(SystemClock.elapsedRealtime())
                callTurnLatencyTracker.markToolCall(ev.name, SystemClock.elapsedRealtime())
                handleToolCall(ev)
            }

            EngineEvent.TurnComplete -> {
                watchdog.onServerActivity(SystemClock.elapsedRealtime())
                watchdog.onTurnComplete()
                val completedJarvis = modelTurnTranscript.toString().trim()
                if (completedJarvis.isNotBlank()) {
                    synchronized(liveTranscriptHistory) { liveTranscriptHistory += "Jarvis: $completedJarvis" }
                    activeJarvisBubbleId?.let { id ->
                        CallController.upsertLiveTranscript(
                            CallController.LiveTranscriptLine(id, fromJarvis = true, text = completedJarvis, isPartial = false)
                        )
                    }
                }
                activeJarvisBubbleId = null
                endCallSequence?.onTurnComplete(
                    modelTranscript = modelTurnTranscript.toString(),
                    atMs = SystemClock.elapsedRealtime()
                )
                logCallTurnLatency("turnComplete")
                toolState.screeningState = CallScreeningTransitionTable.apply(
                    toolState.screeningState,
                    ScreeningEvent.ResponseFinished
                ).next
                publishLiveUiMeta()
                onStatusUpdate("Screening [${toolState.category.displayLabel}] — Listening")
                if (endCallSequence == null) modelTurnTranscript.clear()
            }

            EngineEvent.Interrupted -> {
                watchdog.onServerActivity(SystemClock.elapsedRealtime())
                Log.i(TAG, "Server barge-in Interrupted received; flushing AudioTrack ts=$now")
                player.flushStream()
                bargeIn.onPlaybackStopped()
            }

            is EngineEvent.Error -> {
                handleFailure(ev.message)
            }

            is EngineEvent.Closed -> {
                if (!stopped.get() && !terminatingWithFallback.get()) {
                    handleFailure("Gemini Live closed unexpectedly (${ev.reason})")
                }
            }

            is EngineEvent.SessionResumptionUpdate -> {
                watchdog.onServerActivity(SystemClock.elapsedRealtime())
            }

            is EngineEvent.ServerMessageTypes -> {
                watchdog.onServerActivity(ev.timestampElapsedMs)
                ev.types.forEach { type ->
                    callTurnLatencyTracker.markServerMessage(type, ev.timestampElapsedMs)
                }
            }
        }
    }

    private fun maybeStartInitialGreeting() {
        if (greetingPending && liveConnected && !stopped.get()) {
            greetingPending = false
            triggerInitialGreeting()
        }
    }

    private fun logCallTurnLatency(reason: String) {
        if (!ksPrefs.latencyTestLogging) return
        val sendStats = engine.audioSendStats()
        val turnSnapshot = callTurnLatencyTracker.snapshot()
        callTurnLatencyTracker.markAudioSendStats(
            queueSizeBytes = sendStats.queueSizeBytes,
            lastFrameSentMs = sendStats.lastFrameSentElapsedMs.takeIf {
                turnSnapshot.lastForwardedFrameMs != null
            }
        )
        val snapshot = callTurnLatencyTracker.snapshot()
        if (snapshot.turn == 0) return
        Log.i(
            TAG,
            "LATENCY_TURN reason=$reason turn=${snapshot.turn} " +
                "vadEndElapsedMs=${snapshot.vadEndMs} lastForwardedFrameElapsedMs=${snapshot.lastForwardedFrameMs} " +
                "lastFrameSentElapsedMs=${snapshot.lastAudioFrameSentMs} audioQueueSizeBytes=${snapshot.audioQueueSizeBytes} " +
                "firstServerMessage=${snapshot.firstServerMessageType}@${snapshot.firstServerMessageMs} " +
                "firstServerByType=${snapshot.firstServerMessageByType.entries.joinToString(",") { "${it.key}@${it.value}" }} " +
                "inputTranscriptionEndElapsedMs=${snapshot.inputTranscriptionEndMs} " +
                "firstToolCall=${snapshot.firstToolCallName}@${snapshot.firstToolCallMs} " +
                "firstAudioElapsedMs=${snapshot.firstAudioMs}"
        )
    }

    private fun playStillTherePrompt() {
        if (stopped.get() || !recoveryPromptPending.compareAndSet(false, true)) return
        player.flushStream()
        val path = ScreeningPolicy.assetPath(PromptKind.STILL_THERE, mode, language)
        val fallbackPath = ScreeningPolicy.assetPath(PromptKind.STILL_THERE, mode, SpeechLanguage.ENGLISH_IN)
        val samples = WavCodec.loadAssetWav16kMono(appContext, path)
            ?: WavCodec.loadAssetWav16kMono(appContext, fallbackPath)
            ?: WavCodec.generateSineTone16k(freqHz = 660.0, durationMs = 280, amplitude = 5000)
        Log.i(TAG, "Playing one-time still-there recovery prompt: $path samples=${samples.size}")
        if (CallController.currentSnapshot().state == Call.STATE_ACTIVE) {
            player.enqueueShorts16k(samples)
        } else {
            recoveryPromptPending.set(false)
            handleFailure("Call left active state during watchdog recovery")
        }
    }

    private fun triggerInitialGreeting() {
        if (stopped.get() || !greetingPlaybackGate.claim()) return

        val path = ScreeningPolicy.assetPath(PromptKind.GREETING, mode, language)
        val cached = WavCodec.loadAssetWav16kMono(appContext, path)
        if (cached != null && cached.isNotEmpty() && CallController.currentSnapshot().state == Call.STATE_ACTIVE) {
            Log.i(TAG, "[GREETING_PLAY] Enqueuing pre-rendered greeting asset: $path (${cached.size} samples)")
            cachedGreetingStartedAtElapsedMs = SystemClock.elapsedRealtime()
            bargeIn.onPlaybackStarted()
            offlineIdlePolicy?.onPlaybackStarted()
            player.enqueueShorts16k(cached)
            (engine as? com.surya.jarvis.bridge.RemoteBrainSpeechEngine)
                ?.notifyGreetingPlayed(true, ScreeningPolicy.greetingText(mode, language))
        } else {
            Log.w(TAG, "[GREETING_UNAVAILABLE] path=$path cachedSamples=${cached?.size ?: 0} callState=${CallController.currentSnapshot().state}")
            (engine as? com.surya.jarvis.bridge.RemoteBrainSpeechEngine)
                ?.notifyGreetingPlayed(false, "")
            engine.sendText("[CALL_CONNECTED] Greet the caller concisely per your role.")
        }
    }

    private fun handleToolCall(ev: EngineEvent.ToolCall) {
        val result = JSONObject().put("ok", true)
        val sequence = if (ev.name == "end_call") {
            EndCallSequence().also { endCallSequence = it }
        } else {
            null
        }
        val sentAt = System.currentTimeMillis()
        val sent = engine.sendToolResponse(ev.callId, ev.name, result)
        Log.i(
            TAG,
            "TOOL_RESPONSE id=${ev.callId} name=${ev.name} sentAt=$sentAt result=$result accepted=$sent"
        )

        when (ev.name) {
            "record_message" -> {
                val reason = ev.args.optString("reason", "Switching to message recorder")
                handoffToOfflineMessageTaker("Tool record_message id=${ev.callId}: $reason")
            }

            "flag_scam" -> {
                val reason = ev.args.optString("reason", "AI flagged scam")
                toolState.category = CallCategory.SCAM
                toolState.scamFlagged = true
                Log.e(TAG, "Tool flag_scam id=${ev.callId} reason=${PhoneNumberMask.maskText(reason)}")
                handleScamBlocked(ScamBannerText.forRule(reason))
            }

            "scam_refusal_warn" -> {
                val reason = ev.args.optString("reason", "Offline Tier-2 request warning")
                toolState.category = CallCategory.SCAM
                toolState.scamFlagged = true
                toolState.scamReason = reason
                publishLiveUiMeta()
                onStatusUpdate("OTP / Scam Warning (listening, no hangup)")
                Log.w(TAG, "Tool scam_refusal_warn id=${ev.callId} reason=${PhoneNumberMask.maskText(reason)}")
            }

            "classify_call" -> {
                val catWire = ev.args.optString("category", "unknown")
                toolState.category = CallCategory.fromWire(catWire)
                val summary = ev.args.optString("summary", "")
                if (summary.isNotBlank()) toolState.summary = summary
                publishLiveUiMeta()
            }

            "switch_mode" -> {
                val switchedName = ev.args.optString("greetingMode", "")
                if (switchedName.isNotBlank()) {
                    val switchedMode = GreetingMode.fromName(switchedName)
                    mode = switchedMode
                    onStatusUpdate("Remote mode switched to ${switchedMode.label}")
                    publishLiveUiMeta()
                    Log.i(TAG, "[SCREENER_EXEC] switch_mode -> $switchedMode")
                }
            }

            "end_call" -> {
                val reason = ev.args.optString("reason", "Screening finished")
                val immediate = ev.args.optBoolean("immediate", false)
                if (immediate) {
                    Log.i(TAG, "[SCREENER_EXEC] immediate end_call id=${ev.callId} reason=${PhoneNumberMask.maskText(reason)}")
                    bargeInEnabled = false
                    stop()
                    mainHandler.post { onHangUpRequest(reason) }
                    return
                }
                watchdog.onTurnComplete()
                logCallTurnLatency("end_call")
                Log.i(
                    TAG,
                    "Tool end_call id=${ev.callId} reason=${PhoneNumberMask.maskText(reason)}; waiting for model turn and playback drain"
                )
                bargeInEnabled = false
                scope.launch {
                    finishModelEndCall(
                        sequence = sequence ?: return@launch,
                        reason = reason
                    )
                }
            }

            else -> Log.w(TAG, "Unknown Gemini tool call id=${ev.callId} name=${ev.name}")
        }
    }

    private suspend fun finishModelEndCall(sequence: EndCallSequence, reason: String) {
        val modelTurnWaitCompleted = withTimeoutOrNull(END_CALL_EVENT_TIMEOUT_MS) {
            while (sequence.state == EndCallSequence.State.WAITING_FOR_TURN_COMPLETE) delay(25L)
            true
        } ?: false
        if (!modelTurnWaitCompleted) {
            Log.w(TAG, "end_call turnComplete timed out; using cached goodbye fallback")
            sequence.onModelTurnTimeout(modelTurnTranscript.toString(), SystemClock.elapsedRealtime())
        }

        if (sequence.state == EndCallSequence.State.WAITING_FOR_MODEL_DRAIN) {
            val modelDrainCompleted = withTimeoutOrNull(END_CALL_EVENT_TIMEOUT_MS) {
                while (sequence.state == EndCallSequence.State.WAITING_FOR_MODEL_DRAIN) delay(25L)
                true
            } ?: false
            if (!modelDrainCompleted) {
                Log.w(TAG, "Model audio drain timed out after end_call")
                sequence.onPlaybackDrainTimeout(SystemClock.elapsedRealtime())
            }
        }

        if (
            sequence.state == EndCallSequence.State.PLAY_CACHED_GOODBYE &&
            sequence.startCachedGoodbye()
        ) {
            val primaryPath = ScreeningPolicy.assetPath(PromptKind.GOODBYE, mode, language)
            val fallbackPath = ScreeningPolicy.assetPath(PromptKind.GOODBYE, mode, SpeechLanguage.ENGLISH_IN)
            val samples = WavCodec.loadAssetWav16kMono(appContext, primaryPath)
                ?: WavCodec.loadAssetWav16kMono(appContext, fallbackPath)
                ?: WavCodec.generateSineTone16k(freqHz = 660.0, durationMs = 280, amplitude = 5000)
            val timeoutMs = EndCallPlaybackPolicy.cachedGoodbyeTimeoutMs(samples.size)
            val drainSignal = CompletableDeferred<Unit>()
            playbackDrainSignal = drainSignal
            player.flushStream()
            Log.i(TAG, "Playing cached goodbye after model turn path=$primaryPath samples=${samples.size}")
            player.enqueueShorts16k(samples)
            val drained = PlaybackDrainAwaiter.await(drainSignal, timeoutMs)
            playbackDrainSignal = null
            if (!drained) {
                Log.w(TAG, "Cached goodbye drain timed out (timeoutMs=$timeoutMs)")
                sequence.onPlaybackDrainTimeout(SystemClock.elapsedRealtime())
            }
        }

        while (sequence.state == EndCallSequence.State.WAITING_FOR_CALLER_SILENCE) {
            if (sequence.shouldHangUp(SystemClock.elapsedRealtime())) break
            delay(50L)
        }

        if (sequence.state == EndCallSequence.State.CANCELLED) {
            endCallSequence = null
            bargeInEnabled = true
            onStatusUpdate("Caller resumed; continuing screening")
            Log.i(TAG, "end_call cancelled because caller spoke")
            return
        }
        if (sequence.state != EndCallSequence.State.HANG_UP ||
            !terminatingWithFallback.compareAndSet(false, true)
        ) {
            return
        }

        finalizeLocalSummary()
        engine.close("end_call completed")
        val maskedReason = PhoneNumberMask.maskText(reason)
        Log.i(TAG, "End-call sequence complete after caller silence; hanging up reason=$maskedReason")
        mainHandler.post { onHangUpRequest(reason) }
    }

    private fun handleScamBlocked(reason: String) {
        if (!terminatingWithFallback.compareAndSet(false, true)) return
        toolState.category = CallCategory.SCAM
        toolState.scamFlagged = true
        toolState.scamReason = reason
        toolState.screeningState = CallScreeningState.ScamBlocked
        publishLiveUiMeta()
        liveConnected = false
        engine.close("Scam blocked: ${PhoneNumberMask.maskText(reason)}")
        scope.launch {
            playPromptAndHangUp(
                PromptKind.SCAM_REFUSAL,
                "Scam blocked (${PhoneNumberMask.maskText(reason)})",
                notifyTitle = "OTP / Scam Call Blocked"
            )
        }
    }

    private fun handoffToOfflineAi(reason: String) {
        if (stopped.get() || !handedOff.compareAndSet(false, true)) return
        Log.w(TAG, "${PhoneNumberMask.maskText(reason)}; handing off to OfflineSpeechEngine")
        bargeInEnabled = false
        stopped.set(true)
        liveConnected = false
        maxCallRunnable?.let { mainHandler.removeCallbacks(it) }
        maxCallRunnable = null
        watchdogJob?.cancel()
        engine.close("Handed off to Offline AI")
        val transcriptsSnapshot = synchronized(liveTranscriptHistory) { liveTranscriptHistory.toList() }
        val callerSnapshot = synchronized(callerTranscripts) { callerTranscripts.toList() }
        mainHandler.post {
            CallController.handoffToOfflineAi(
                context = appContext,
                fromScreener = this,
                capture = capture,
                player = player,
                callerNumber = callerNumber,
                contactName = contactName,
                engineModeName = engineModeName,
                category = toolState.category,
                scamFlagged = toolState.scamFlagged,
                scamReason = toolState.scamReason,
                priorTranscripts = transcriptsSnapshot,
                priorCallerTranscripts = callerSnapshot,
                resolvedLanguage = language
            )
        }
        scope.cancel()
    }

    private fun handoffToOfflineMessageTaker(reason: String) {
        if (stopped.get() || !handedOff.compareAndSet(false, true)) return
        Log.i(TAG, "${PhoneNumberMask.maskText(reason)}; handing off to OfflineMessageTaker")
        bargeInEnabled = false
        stopped.set(true)
        liveConnected = false
        maxCallRunnable?.let { mainHandler.removeCallbacks(it) }
        maxCallRunnable = null
        watchdogJob?.cancel()
        engine.close("Handed off to OfflineMessageTaker")
        val transcriptsSnapshot = synchronized(liveTranscriptHistory) { liveTranscriptHistory.toList() }
        mainHandler.post {
            CallController.handoffToOfflineMessageTaker(
                context = appContext,
                fromScreener = this,
                capture = capture,
                player = player,
                callerNumber = callerNumber,
                contactName = contactName,
                engineModeName = engineModeName,
                category = toolState.category,
                priorTranscripts = transcriptsSnapshot
            )
        }
        scope.cancel()
    }

    private fun handleFailure(reason: String) {
        val mode = ScreeningEngineMode.fromName(engineModeName)
        val offlineModelReady = if (engine.isCloudEngine && mode == ScreeningEngineMode.AUTO_HYBRID) {
            OfflineModelAvailability.check(appContext).ready
        } else {
            false
        }
        when (MidCallFailurePolicy.decide(mode, engine.isCloudEngine, offlineModelReady)) {
            MidCallFailurePolicy.Action.FALLBACK_TO_OFFLINE_AI -> {
                handoffToOfflineAi("Mid-call cloud fallback: $reason")
                return
            }
            MidCallFailurePolicy.Action.FALLBACK_TO_MESSAGE_TAKER -> {
                Log.w(TAG, "Falling back to OfflineMessageTaker: ${PhoneNumberMask.maskText(reason)}")
                handoffToOfflineMessageTaker("Engine failure fallback: $reason")
                return
            }
            MidCallFailurePolicy.Action.HANG_UP_CALL_BACK_LATER -> Unit
        }
        if (stopped.get() || !terminatingWithFallback.compareAndSet(false, true)) return
        endedEarlyReason = reason
        Log.e(TAG, "Mid-call engine failure: ${PhoneNumberMask.maskText(reason)}")
        liveConnected = false
        engine.close("Failure fallback")
        scope.launch {
            playPromptAndHangUp(
                PromptKind.CALL_BACK_LATER,
                "Screening interrupted: $reason",
                notifyTitle = "Jarvis Screening Ended Early"
            )
        }
    }

    private suspend fun playPromptAndHangUp(
        kind: PromptKind,
        statusReason: String,
        notifyTitle: String?
    ) {
        onStatusUpdate(statusReason)
        bargeInEnabled = false
        bargeIn.onPlaybackStopped()
        player.flushStream()

        val primaryPath = ScreeningPolicy.assetPath(kind, mode, language)
        val englishSameKindPath = ScreeningPolicy.assetPath(kind, mode, SpeechLanguage.ENGLISH_IN)
        val samples = WavCodec.loadAssetWav16kMono(appContext, primaryPath)
            ?: WavCodec.loadAssetWav16kMono(appContext, englishSameKindPath)
            ?: WavCodec.generateSineTone16k(freqHz = 660.0, durationMs = 280, amplitude = 5000)

        Log.i(TAG, "Playing prompt [$kind] path=$primaryPath samples=${samples.size} ts=${System.currentTimeMillis()}")

        if (!stopped.get() && CallController.currentSnapshot().state == Call.STATE_ACTIVE) {
            val drainSignal = CompletableDeferred<Unit>()
            playbackDrainSignal = drainSignal
            player.enqueueShorts16k(samples)
            val timeoutMs = EndCallPlaybackPolicy.cachedGoodbyeTimeoutMs(samples.size)
            val drained = PlaybackDrainAwaiter.await(drainSignal, timeoutMs)
            Log.i(TAG, "Final prompt playback drain ${if (drained) "confirmed" else "timed out"} (timeoutMs=$timeoutMs) ts=${System.currentTimeMillis()}")
            playbackDrainSignal = null
        }

        finalizeLocalSummary()
        if (notifyTitle != null) {
            JarvisCallService.postAlertNotification(appContext, notifyTitle, statusReason)
        }
        mainHandler.post { onHangUpRequest(statusReason) }
    }

    private fun finalizeLocalSummary() {
        if (toolState.summary.isBlank()) {
            val offlineSummary = (engine as? OfflineSpeechEngine)?.latestSummaryText?.takeIf { it.isNotBlank() }
            val callerTranscriptSnapshot = synchronized(callerTranscripts) { callerTranscripts.toList() }
            toolState.summary = offlineSummary ?: LocalCallSummary.create(toolState.category, callerTranscriptSnapshot)
            transcriptDebugStore.append(
                enabled = ksPrefs.saveTranscriptsForDebug,
                speaker = "summary",
                text = toolState.summary,
                timestampMs = System.currentTimeMillis()
            )
            onStatusUpdate("Call summary: ${toolState.summary}")
            Log.i(
                TAG,
                "Local one-line call summary created category=${toolState.category} chars=${toolState.summary.length}"
            )
        }
        persistOfflineAudioBackupIfNeeded()
        persistCallLogOnce()
    }

    private fun publishLiveUiMeta() {
        CallController.updateLiveScreeningMeta(
            stateLabel = toolState.screeningState.label,
            category = toolState.category,
            scamFlagged = toolState.scamFlagged,
            scamReason = toolState.scamReason
        )
    }

    private fun persistOfflineAudioBackupIfNeeded() {
        if (engine.isCloudEngine || savedOfflineAudioFile != null) return
        val pcmBytes = synchronized(offlineAudioBackupLock) {
            if (offlineActiveUtteranceAudio.size() > 0) {
                offlineAudioBackup.write(offlineActiveUtteranceAudio.toByteArray())
                offlineActiveUtteranceAudio.reset()
            }
            offlineAudioBackup.toByteArray()
        }
        if (pcmBytes.size < AudioConfig.FRAME_BYTES_16K_MONO * 5) return
        try {
            val saved = messageStore.saveMessage(
                pcm16kLe = pcmBytes,
                callerNumber = callerNumber,
                timestampMs = System.currentTimeMillis(),
                mode = mode.name,
                language = language.name
            )
            savedOfflineAudioFile = saved.audioFileName
            Log.i(TAG, "Saved offline audio backup id=${saved.id} durationMs=${saved.durationMs}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed saving offline audio backup", e)
        }
    }

    private fun persistCallLogOnce() {
        if (!callLogSaved.compareAndSet(false, true)) return
        val outcome = when {
            takenOverFlag -> "Taken Over"
            toolState.scamFlagged -> "Scam Blocked"
            endedEarlyReason != null -> "Ended Early"
            else -> "Screened"
        }
        val transcripts = synchronized(liveTranscriptHistory) { liveTranscriptHistory.toList() }
        val summary = toolState.summary.ifBlank {
            "${toolState.category.displayLabel}: $outcome"
        }
        try {
            callLogStore.saveRecord(
                timestampMs = System.currentTimeMillis(),
                callerNumber = callerNumber,
                contactName = contactName,
                engineMode = engineModeName,
                category = toolState.category.name,
                categoryLabel = toolState.category.displayLabel,
                scamFlagged = toolState.scamFlagged,
                scamReason = toolState.scamReason,
                outcome = outcome,
                summary = summary,
                transcriptLines = transcripts,
                audioFileName = savedOfflineAudioFile
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed saving encrypted call log record", e)
        }
    }

    fun markTakenOver() {
        takenOverFlag = true
    }

    fun hasLoadedOfflineModel(): Boolean =
        (engine as? OfflineSpeechEngine)?.isModelLoaded == true

    fun notifyLowMemoryIfOffline(reason: String): Boolean {
        val offline = engine as? OfflineSpeechEngine ?: return false
        offline.onLowMemoryPressure(reason)
        return true
    }

    private fun scheduleMaxCallCap() {
        val capMs = m1Prefs.maxCallMinutes * 60_000L
        val r = Runnable { triggerOfflineMaxCallHangup() }
        maxCallRunnable = r
        mainHandler.postDelayed(r, capMs)
    }

    private fun triggerOfflineMaxCallHangup() {
        if (!stopped.get() && terminatingWithFallback.compareAndSet(false, true)) {
            Log.w(TAG, "Hard max call cap reached (${m1Prefs.maxCallMinutes} min)")
            engine.close("Max call length reached")
            val goodbyeKind = if (toolState.summary.isNotBlank()) PromptKind.GOODBYE else PromptKind.GOODBYE_PLAIN
            scope.launch {
                playPromptAndHangUp(
                    goodbyeKind,
                    "Max call duration (${m1Prefs.maxCallMinutes}m) reached",
                    notifyTitle = "Jarvis Call Ended (Max Duration)"
                )
            }
        }
    }

    fun stop() {
        if (handedOff.get()) {
            liveConnected = false
            maxCallRunnable?.let { mainHandler.removeCallbacks(it) }
            maxCallRunnable = null
            watchdogJob?.cancel()
            engine.close("Handed off")
            scope.cancel()
            return
        }
        if (!stopped.compareAndSet(false, true)) return
        liveConnected = false
        maxCallRunnable?.let { mainHandler.removeCallbacks(it) }
        maxCallRunnable = null
        watchdogJob?.cancel()
        engine.close("Screening stopped")
        capture.stop()
        player.stopImmediate()
        finalizeLocalSummary()
        scope.cancel()
        Log.i(TAG, "LiveCallScreener stopped cleanly")
    }

    companion object {
        private const val TAG = "JarvisLiveScreener"
        private const val WATCHDOG_TIMEOUT_MS = 10_000L
        private const val OFFLINE_IDLE_SILENCE_TURN_MS = 8_000L
        private const val END_CALL_EVENT_TIMEOUT_MS = 10_000L
        private const val MAX_OFFLINE_AUDIO_BACKUP_BYTES = 16_000 * 2 * 90 // 90 s mono 16 kHz
    }
}
