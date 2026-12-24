package com.surya.jarvis.call

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.VideoProfile
import android.telephony.PhoneNumberUtils
import android.util.Log
import com.surya.jarvis.audio.CallAudioCapture
import com.surya.jarvis.audio.CallAudioPlayer
import com.surya.jarvis.bridge.BridgeEndpointPrefs
import com.surya.jarvis.bridge.RemoteBrainSpeechEngine
import com.surya.jarvis.cloud.CallCategory
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.LiveSpeechEngine
import com.surya.jarvis.cloud.SessionConfig
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.data.M1Prefs
import com.surya.jarvis.data.ScreeningEngineMode
import com.surya.jarvis.offline.OfflineModelAvailability
import com.surya.jarvis.offline.OfflineModelLifecyclePolicy
import com.surya.jarvis.offline.OfflineSpeechEngine
import com.surya.jarvis.security.KeystorePrefs
import com.surya.jarvis.shared.protocol.ProtocolConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Single-process coordinator bridging JarvisInCallService, JarvisCallService, CallActivity, and Audio Lab.
 */
object CallController {

    private const val TAG = "JarvisCallCtrl"
    private const val MANUAL_PREFLIGHT_TIMEOUT_MS = 15_000L
    internal const val OFFLINE_INIT_TIMEOUT_MS = 12_000L

    data class LiveTranscriptLine(
        val id: Long,
        val fromJarvis: Boolean,
        val text: String,
        val isPartial: Boolean
    )

    class LiveScreeningStateBuffer(
        private val maxLines: Int = 40
    ) {
        data class State(
            val screeningStateLabel: String = CallScreeningState.Answering.label,
            val category: CallCategory = CallCategory.UNKNOWN,
            val scamFlagged: Boolean = false,
            val scamReason: String = "",
            val liveTranscripts: List<LiveTranscriptLine> = emptyList()
        )

        private val lock = Any()
        private val transcripts = ArrayList<LiveTranscriptLine>()

        @Volatile
        private var screeningStateLabel: String = CallScreeningState.Answering.label

        @Volatile
        private var category: CallCategory = CallCategory.UNKNOWN

        @Volatile
        private var scamFlagged: Boolean = false

        @Volatile
        private var scamReason: String = ""

        fun updateMeta(
            stateLabel: String,
            category: CallCategory,
            scamFlagged: Boolean,
            scamReason: String
        ) {
            this.screeningStateLabel = stateLabel
            this.category = category
            this.scamFlagged = scamFlagged
            this.scamReason = scamReason
        }

        fun upsertTranscript(line: LiveTranscriptLine): Boolean {
            if (line.text.isBlank()) return false
            synchronized(lock) {
                val idx = transcripts.indexOfFirst { it.id == line.id }
                if (idx >= 0) {
                    transcripts[idx] = line
                } else {
                    transcripts.add(line)
                    if (transcripts.size > maxLines) transcripts.removeAt(0)
                }
            }
            return true
        }

        fun reset() {
            screeningStateLabel = CallScreeningState.Answering.label
            category = CallCategory.UNKNOWN
            scamFlagged = false
            scamReason = ""
            synchronized(lock) { transcripts.clear() }
        }

        fun snapshot(): State = State(
            screeningStateLabel = screeningStateLabel,
            category = category,
            scamFlagged = scamFlagged,
            scamReason = scamReason,
            liveTranscripts = synchronized(lock) { transcripts.toList() }
        )
    }

    data class UiCallSnapshot(
        val hasCall: Boolean,
        val number: String,
        val displayName: String,
        val state: Int,
        val isScreening: Boolean,
        val isTakenOver: Boolean,
        val isMuted: Boolean,
        val audioRoute: Int,
        val statusNote: String,
        val screeningStateLabel: String = CallScreeningState.Answering.label,
        val category: CallCategory = CallCategory.UNKNOWN,
        val scamFlagged: Boolean = false,
        val scamReason: String = "",
        val liveTranscripts: List<LiveTranscriptLine> = emptyList(),
        val isOutgoing: Boolean = false,
        val connectTimeMillis: Long = 0L
    )

    interface Listener {
        fun onCallChanged(snapshot: UiCallSnapshot)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val preflightScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listeners = CopyOnWriteArraySet<Listener>()

    private var serviceRef: WeakReference<InCallService>? = null
    private var activeCall: Call? = null
    private var audioState: CallAudioState? = null
    private var takenOverForCurrentCall: Boolean = false

    @Volatile
    private var screeningActive: Boolean = false

    @Volatile
    private var statusNote: String = "Idle"

    private val liveStateBuffer = LiveScreeningStateBuffer()
    private var activeContactDisplayName: String = ""
    private var activeEngineModeName: String = ScreeningEngineMode.AUTO_HYBRID.name

    private var activeCapture: CallAudioCapture? = null
    private var activePlayer: CallAudioPlayer? = null
    private var activeScreener: LiveCallScreener? = null
    private var activeOfflineTaker: OfflineMessageTaker? = null
    private var offlineActiveForCall: Boolean = false
    private var offlineAutoDelayJob: Job? = null
    private var preflightJob: Job? = null
    private var preflightEngine: LiveSpeechEngine? = null
    private var preflightCall: Call? = null
    private var preflightIsAuto: Boolean = false
    private var preflightGeneration: Long = 0L
    private var preparedEngine: LiveSpeechEngine? = null
    private var preparedConfig: SessionConfig? = null

    fun registerListener(listener: Listener) {
        listeners.add(listener)
        listener.onCallChanged(currentSnapshot())
    }

    fun unregisterListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun attachInCallService(service: InCallService) {
        serviceRef = WeakReference(service)
        audioState = service.callAudioState
        notifyListeners()
    }

    fun detachInCallService() {
        serviceRef = null
        notifyListeners()
    }

    fun onCallAdded(context: Context, call: Call) {
        cancelPendingPreflight()
        preparedEngine?.close("New call received")
        preparedEngine = null
        preparedConfig = null
        activeCall = call
        screeningActive = false
        takenOverForCurrentCall = false
        val number = call.details.handle?.schemeSpecificPart.orEmpty()
        val contact = ContactsLookup.lookupByNumber(context, number)
        activeContactDisplayName = contact?.displayName.orEmpty()
        activeEngineModeName = M1Prefs(context).engineMode.name
        resetLiveUiState()
        val isEmergency = PhoneNumberUtils.isEmergencyNumber(number)

        Log.i(
            TAG,
            "onCallAdded number=${PhoneNumberMask.maskNumber(number)} state=${call.state} " +
                "emergency=$isEmergency inContacts=${contact?.isInContacts == true} starred=${contact?.isStarred == true}"
        )

        if (call.state == Call.STATE_RINGING) {
            val prefs = M1Prefs(context)
            val ksPrefs = KeystorePrefs(context)
            val engineMode = prefs.engineMode
            val decision = ScreeningPolicy.evaluateAutoScreenEligibility(
                autoScreenEnabled = prefs.autoScreenUnknown,
                isEmergency = isEmergency,
                isSkippedContact = prefs.skipContactsAndStarred && contact != null,
                contactDisplayName = contact?.displayName,
                hasNetwork = NetworkUtils.isNetworkAvailable(context),
                hasApiKey = BridgeEndpointPrefs(context).isPaired,
                engineMode = engineMode
            )
            if (!decision.shouldAutoScreen) {
                statusNote = decision.statusNote
                Log.i(TAG, "Auto-screen bypassed: ${PhoneNumberMask.maskText(decision.statusNote)}")
            } else {
                val delayMs = prefs.ringDelaySec * 1000L
                startConfiguredScreening(
                    appContext = context.applicationContext,
                    call = call,
                    engineMode = engineMode,
                    isAuto = true,
                    ringDelayMs = delayMs
                )
            }
        } else if (call.state == Call.STATE_DIALING || call.state == Call.STATE_CONNECTING) {
            statusNote = "Dialing…"
        } else {
            statusNote = "Call active"
        }

        notifyListeners()
    }

    fun onCallStateChanged(context: Context, call: Call, newState: Int) {
        if (call != activeCall) return
        if (newState != Call.STATE_RINGING) {
            cancelAutoScreen()
        }
        if (newState != Call.STATE_ACTIVE) {
            // Immediately stop & release any uplink AudioTrack on any transition away from ACTIVE
            activePlayer?.stopImmediate()
            if (newState == Call.STATE_DISCONNECTED || newState == Call.STATE_DISCONNECTING) {
                stopScreeningResources(context)
                statusNote = "Call ended"
            }
        } else if (screeningActive) {
            Log.i(TAG, "Call reached STATE_ACTIVE while screeningActive=true; re-applying setMuted(true) & starting LiveCallScreener")
            setMuted(true)
            ensureLiveScreenerStarted(context.applicationContext)
        } else if (!takenOverForCurrentCall) {
            statusNote = "Connected"
        }
        notifyListeners()
    }

    fun onCallRemoved(context: Context, call: Call) {
        if (call == activeCall) {
            cancelPendingPreflight()
            preparedEngine?.close("Call removed before screening")
            preparedEngine = null
            preparedConfig = null
            activePlayer?.stopImmediate()
            activeCapture?.stop()
            stopScreeningResources(context)
            activeCall = null
            screeningActive = false
            takenOverForCurrentCall = false
            activeContactDisplayName = ""
            resetLiveUiState()
            statusNote = "Idle"
            notifyListeners()
        }
    }

    fun onAudioStateChanged(newState: CallAudioState) {
        audioState = newState
        notifyListeners()
    }

    fun answerAndStartScreening(context: Context) {
        val call = activeCall ?: return
        if (screeningActive || activeScreener != null || activeOfflineTaker != null) {
            statusNote = "Jarvis is already screening this call"
            notifyListeners()
            return
        }
        if (preflightCall == call && preflightJob?.isActive == true) {
            statusNote = "Gemini setup is already in progress"
            notifyListeners()
            return
        }
        val engineMode = M1Prefs(context).engineMode
        val decision = ScreeningPolicy.runIfManualScreenEligible(
            hasNetwork = NetworkUtils.isNetworkAvailable(context),
            hasApiKey = BridgeEndpointPrefs(context).isPaired,
            alreadyTakenOver = takenOverForCurrentCall,
            engineMode = engineMode
        ) {
            cancelPendingPreflight()
            startConfiguredScreening(
                appContext = context.applicationContext,
                call = call,
                engineMode = engineMode,
                isAuto = false,
                ringDelayMs = 0L
            )
        }
        if (!decision.shouldStartScreening) {
            statusNote = decision.statusNote
            notifyListeners()
        }
    }

    fun disableScreeningFromNotification(context: Context) {
        cancelPendingPreflight()
        preparedEngine?.close("Screening disabled")
        preparedEngine = null
        preparedConfig = null
        if (screeningActive) {
            takeOver(context)
        } else {
            statusNote = "Auto-screening turned OFF"
            notifyListeners()
        }
    }

    fun answerNormal() {
        cancelPendingPreflight()
        preparedEngine?.close("Call answered normally")
        preparedEngine = null
        preparedConfig = null
        screeningActive = false
        statusNote = "Answered normally"
        activeCall?.answer(VideoProfile.STATE_AUDIO_ONLY)
        setMuted(false)
        notifyListeners()
    }

    fun hangUp(context: Context) {
        cancelPendingPreflight()
        stopScreeningResources(context)
        val call = activeCall
        if (call != null) {
            if (call.state == Call.STATE_RINGING) {
                call.reject(false, null)
            } else {
                call.disconnect()
            }
        }
        notifyListeners()
    }

    /**
     * Take Over: stops Jarvis audio immediately (<100 ms), releases AudioTrack/AudioRecord,
     * unmutes phone mic, and routes call audio to earpiece.
     */
    fun takeOver(context: Context) {
        val t0 = System.currentTimeMillis()
        Log.i(
            TAG,
            "TOGGLE TAKE_OVER ts=$t0 callState=${activeCall?.state} isMuted=${audioState?.isMuted} audioRoute=${routeName(audioState?.route)}"
        )
        cancelPendingPreflight()
        takenOverForCurrentCall = true
        activeScreener?.markTakenOver()
        activeOfflineTaker?.markTakenOver()
        stopScreeningResources(context)
        screeningActive = false
        setMuted(false)
        serviceRef?.get()?.setAudioRoute(CallAudioState.ROUTE_EARPIECE)
        val elapsed = System.currentTimeMillis() - t0
        statusNote = "Taken over (${elapsed}ms) — two-way earpiece audio"
        Log.i(TAG, "Take Over completed in ${elapsed}ms callState=${activeCall?.state} isMuted=${audioState?.isMuted} audioRoute=${routeName(audioState?.route)}")
        notifyListeners()
    }

    private fun routeName(route: Int?): String = when (route) {
        CallAudioState.ROUTE_EARPIECE -> "EARPIECE"
        CallAudioState.ROUTE_BLUETOOTH -> "BLUETOOTH"
        CallAudioState.ROUTE_WIRED_HEADSET -> "WIRED_HEADSET"
        CallAudioState.ROUTE_SPEAKER -> "SPEAKER"
        CallAudioState.ROUTE_STREAMING -> "STREAMING"
        else -> "UNKNOWN($route)"
    }

    fun setMuted(muted: Boolean) {
        serviceRef?.get()?.setMuted(muted)
        notifyListeners()
    }

    fun toggleMute() {
        val current = audioState?.isMuted == true
        setMuted(!current)
    }

    fun setSpeakerphone(enabled: Boolean) {
        val route = if (enabled) CallAudioState.ROUTE_SPEAKER else CallAudioState.ROUTE_EARPIECE
        serviceRef?.get()?.setAudioRoute(route)
        notifyListeners()
    }

    fun playDtmfTone(digit: Char) {
        try {
            activeCall?.playDtmfTone(digit)
        } catch (e: Exception) {
            Log.w(TAG, "playDtmfTone failed for $digit", e)
        }
    }

    fun stopDtmfTone() {
        try {
            activeCall?.stopDtmfTone()
        } catch (_: Exception) {
        }
    }

    fun registerAudioHandles(capture: CallAudioCapture?, player: CallAudioPlayer?) {
        if (capture != null) activeCapture = capture
        if (player != null) activePlayer = player
    }

    fun currentSnapshot(): UiCallSnapshot {
        val call = activeCall
        val number = call?.details?.handle?.schemeSpecificPart.orEmpty()
        val displayName = activeContactDisplayName.takeIf { it.isNotBlank() }
            ?: call?.details?.callerDisplayName?.takeIf { it.isNotBlank() }
            ?: number
        val live = liveStateBuffer.snapshot()
        val outgoing = call != null && (
            call.details?.callDirection == Call.Details.DIRECTION_OUTGOING ||
                call.state == Call.STATE_DIALING ||
                call.state == Call.STATE_CONNECTING ||
                call.state == Call.STATE_SELECT_PHONE_ACCOUNT
            )
        return UiCallSnapshot(
            hasCall = call != null,
            number = number,
            displayName = displayName,
            state = call?.state ?: Call.STATE_DISCONNECTED,
            isScreening = screeningActive,
            isTakenOver = takenOverForCurrentCall,
            isMuted = audioState?.isMuted == true,
            audioRoute = audioState?.route ?: CallAudioState.ROUTE_EARPIECE,
            statusNote = statusNote,
            screeningStateLabel = live.screeningStateLabel,
            category = live.category,
            scamFlagged = live.scamFlagged,
            scamReason = live.scamReason,
            liveTranscripts = live.liveTranscripts,
            isOutgoing = outgoing,
            connectTimeMillis = call?.details?.connectTimeMillis ?: 0L
        )
    }

    fun updateLiveScreeningMeta(
        stateLabel: String,
        category: CallCategory,
        scamFlagged: Boolean,
        scamReason: String
    ) {
        liveStateBuffer.updateMeta(stateLabel, category, scamFlagged, scamReason)
        notifyListeners()
    }

    fun upsertLiveTranscript(line: LiveTranscriptLine) {
        if (!liveStateBuffer.upsertTranscript(line)) return
        notifyListeners()
    }

    private fun resetLiveUiState() {
        liveStateBuffer.reset()
    }

    private fun startConfiguredScreening(
        appContext: Context,
        call: Call,
        engineMode: ScreeningEngineMode,
        isAuto: Boolean,
        ringDelayMs: Long
    ) {
        when (engineMode) {
            ScreeningEngineMode.OFFLINE_MESSAGE_ONLY -> {
                if (isAuto && ringDelayMs > 0L) {
                    statusNote = "Unknown caller — offline message taker in ${ringDelayMs / 1000L}s"
                    scheduleOfflineAutoAnswer(appContext, call, ringDelayMs)
                } else {
                    activateOfflineScreening(appContext, call)
                }
            }
            ScreeningEngineMode.OFFLINE_AI -> {
                startOfflineAiPreflight(appContext, call, isAuto, ringDelayMs)
            }
            ScreeningEngineMode.AUTO_HYBRID -> {
                val hasBridgePrereqs = NetworkUtils.isNetworkAvailable(appContext) &&
                    BridgeEndpointPrefs(appContext).isPaired
                if (!hasBridgePrereqs) {
                    Log.i(TAG, "AUTO_HYBRID: network/POCO pairing unavailable; routing directly to Offline AI")
                    startOfflineAiPreflight(appContext, call, isAuto, ringDelayMs)
                } else {
                    startRemotePreflight(
                        appContext = appContext,
                        call = call,
                        isAuto = isAuto,
                        timeoutMs = if (isAuto) PreflightTimeoutPolicy.autoTimeoutMs(ringDelayMs) else MANUAL_PREFLIGHT_TIMEOUT_MS,
                        answerAfterRingDelayMs = ringDelayMs,
                        fallbackToOfflineOnFailure = true
                    )
                }
            }
            ScreeningEngineMode.REMOTE_BRAIN -> {
                startRemotePreflight(
                    appContext = appContext,
                    call = call,
                    isAuto = isAuto,
                    timeoutMs = if (isAuto) PreflightTimeoutPolicy.autoTimeoutMs(ringDelayMs) else MANUAL_PREFLIGHT_TIMEOUT_MS,
                    answerAfterRingDelayMs = ringDelayMs,
                    fallbackToOfflineOnFailure = false,
                    fallbackToMessageTakerOnFailure = true
                )
            }
        }
    }

    private fun startOfflineAiPreflight(
        appContext: Context,
        call: Call,
        isAuto: Boolean,
        answerAfterRingDelayMs: Long
    ) {
        cancelPendingPreflight()
        if (call != activeCall || takenOverForCurrentCall) return
        val hasActiveOrRingingCall = call.state == Call.STATE_RINGING || call.state == Call.STATE_ACTIVE
        if (!hasActiveOrRingingCall) {
            Log.i(TAG, "Skipping cloud preflight because call is no longer active/ringing")
            return
        }

        val modelCheck = OfflineModelAvailability.check(appContext)
        if (OfflineEngineFallbackPolicy.decideStart(modelCheck.ready) == OfflineEngineFallbackPolicy.Action.FALLBACK_TO_MESSAGE_TAKER) {
            Log.w(TAG, "Offline AI model unavailable (${modelCheck.detail}); falling back to Offline Message Taker")
            if (isAuto && answerAfterRingDelayMs > 0L) {
                statusNote = "Offline message taker (model unavailable) in ${answerAfterRingDelayMs / 1000L}s"
                scheduleOfflineAutoAnswer(appContext, call, answerAfterRingDelayMs)
            } else {
                activateOfflineScreening(appContext, call)
            }
            return
        }

        val engine = OfflineSpeechEngine(appContext, KeystorePrefs(appContext).userScamKeywords())
        val config = buildSessionConfig(appContext)
        val startedAtMs = SystemClock.elapsedRealtime()
        val generation = ++preflightGeneration
        preflightEngine = engine
        preflightCall = call
        preflightIsAuto = isAuto
        statusNote = if (isAuto) {
            "Preparing Offline AI during ring delay"
        } else {
            "Preparing Offline AI…"
        }
        notifyListeners()

        preflightJob = preflightScope.launch {
            val result = GeminiSetupPreflight().await(engine, config, OFFLINE_INIT_TIMEOUT_MS)
            if (answerAfterRingDelayMs > 0L) {
                val remainingMs = answerAfterRingDelayMs - (SystemClock.elapsedRealtime() - startedAtMs)
                if (remainingMs > 0L) delay(remainingMs)
            }
            mainHandler.post {
                if (generation != preflightGeneration || preflightEngine !== engine) {
                    engine.close("Offline preflight superseded")
                    return@post
                }
                preflightJob = null
                preflightEngine = null
                preflightCall = null
                preflightIsAuto = false

                if (call != activeCall || takenOverForCurrentCall ||
                    (call.state != Call.STATE_RINGING && call.state != Call.STATE_ACTIVE)
                ) {
                    engine.close("Call no longer active after Offline AI init")
                    return@post
                }

                if (OfflineEngineFallbackPolicy.decideAfterPreflight(result.isConnected) == OfflineEngineFallbackPolicy.Action.FALLBACK_TO_MESSAGE_TAKER) {
                    Log.w(TAG, "Offline AI init failed (${result.detail}); falling back to Offline Message Taker")
                    engine.close("Offline init failed")
                    activateOfflineScreening(appContext, call)
                    return@post
                }

                preparedEngine?.close("Replaced by Offline AI")
                preparedEngine = engine
                preparedConfig = config
                activateScreeningAfterPreflight(appContext, call, result, label = "Offline AI active")
            }
        }
    }

    private fun startRemotePreflight(
        appContext: Context,
        call: Call,
        isAuto: Boolean,
        timeoutMs: Long,
        answerAfterRingDelayMs: Long,
        fallbackToOfflineOnFailure: Boolean,
        fallbackToMessageTakerOnFailure: Boolean = false
    ) {
        cancelPendingPreflight()
        if (call != activeCall || takenOverForCurrentCall) return
        val hasActiveOrRingingCall = call.state == Call.STATE_RINGING || call.state == Call.STATE_ACTIVE
        if (!hasActiveOrRingingCall) {
            Log.i(TAG, "Skipping POCO preflight because call is no longer active/ringing")
            return
        }

        val maskedNumber = PhoneNumberMask.maskNumber(call.details?.handle?.schemeSpecificPart.orEmpty())
        val callerDisplay = activeContactDisplayName.ifBlank {
            call.details?.callerDisplayName.orEmpty().ifBlank { "Unknown" }
        }
        val engine = RemoteBrainSpeechEngine(
            context = appContext,
            callerNumberMasked = maskedNumber,
            callerDisplay = callerDisplay,
            connectRetryBudgetMs = if (isAuto) timeoutMs else ProtocolConstants.COLD_CONNECT_TIMEOUT_MS
        )
        val config = buildSessionConfig(appContext)
        val startedAtMs = SystemClock.elapsedRealtime()
        val generation = ++preflightGeneration
        preflightEngine = engine
        preflightCall = call
        preflightIsAuto = isAuto
        statusNote = if (isAuto) {
            "Connecting to POCO Brain during ring delay"
        } else {
            "Connecting to POCO Brain before answering or muting"
        }
        notifyListeners()

        preflightJob = preflightScope.launch {
            val result = GeminiSetupPreflight().await(engine, config, timeoutMs)
            if (!result.isConnected) {
                Log.w(
                    TAG,
                    "POCO preflight did not complete before answer: auto=$isAuto " +
                        "timeoutMs=$timeoutMs outcome=${result.outcome} " +
                        "detail=${PhoneNumberMask.maskText(result.detail)}"
                )
            }
            if (result.isConnected && answerAfterRingDelayMs > 0L) {
                val remainingMs = answerAfterRingDelayMs -
                    (SystemClock.elapsedRealtime() - startedAtMs)
                if (remainingMs > 0L) delay(remainingMs)
            }
            mainHandler.post {
                if (generation != preflightGeneration || preflightEngine !== engine) {
                    engine.close("Preflight result is no longer current")
                    return@post
                }

                preflightJob = null
                preflightEngine = null
                preflightCall = null
                preflightIsAuto = false

                if (
                    !result.isConnected ||
                    call != activeCall ||
                    takenOverForCurrentCall ||
                    (call.state != Call.STATE_RINGING && call.state != Call.STATE_ACTIVE)
                ) {
                    engine.close("POCO setup preflight did not activate screening")
                    if (result.isConnected) return@post
                    if (fallbackToOfflineOnFailure && call == activeCall && !takenOverForCurrentCall) {
                        Log.i(TAG, "AUTO_HYBRID: POCO preflight failed; falling back to Offline AI")
                        startOfflineAiPreflight(appContext, call, isAuto = false, answerAfterRingDelayMs = 0L)
                    } else if (fallbackToMessageTakerOnFailure && call == activeCall && !takenOverForCurrentCall) {
                        Log.w(TAG, "REMOTE_BRAIN: POCO preflight failed; falling back to Offline Message Taker")
                        activateOfflineScreening(appContext, call)
                    } else {
                        reportPreflightFailure(appContext, result)
                    }
                    return@post
                }

                val bridgeStillPaired = BridgeEndpointPrefs(appContext).isPaired
                val networkStillAvailable = NetworkUtils.isNetworkAvailable(appContext)
                if (!networkStillAvailable || !bridgeStillPaired) {
                    engine.close("Network or POCO pairing unavailable after setup")
                    if (fallbackToOfflineOnFailure) {
                        startOfflineAiPreflight(appContext, call, isAuto = false, answerAfterRingDelayMs = 0L)
                        return@post
                    }
                    if (fallbackToMessageTakerOnFailure) {
                        Log.w(TAG, "REMOTE_BRAIN: POCO became unavailable before screening; falling back to Offline Message Taker")
                        activateOfflineScreening(appContext, call)
                        return@post
                    }
                    val failure = if (!networkStillAvailable) {
                        GeminiSetupPreflight.Result(GeminiSetupPreflight.Outcome.NO_NETWORK)
                    } else {
                        GeminiSetupPreflight.Result(
                            GeminiSetupPreflight.Outcome.INVALID_KEY,
                            "POCO Brain is not paired"
                        )
                    }
                    reportPreflightFailure(appContext, failure)
                    return@post
                }

                preparedEngine?.close("Replaced by successful preflight")
                preparedEngine = engine
                preparedConfig = config
                Log.i(TAG, "POCO BRAIN_READY received before answer/mute; auto=$isAuto")
                activateScreeningAfterPreflight(appContext, call, result, label = "Screening active (POCO Brain ready)")
            }
        }
    }

    private fun buildSessionConfig(context: Context): SessionConfig {
        val prefs = KeystorePrefs(context)
        return ScreeningSessionBootstrap.buildConfig(
            apiKey = "",
            modelId = "",
            ownerName = prefs.ownerName,
            language = prefs.language,
            greetingMode = prefs.greetingMode,
            voiceName = prefs.resolvedVoiceFor(prefs.language),
            customMissionText = prefs.customMissionText,
            reduceGeminiThinking = prefs.reduceGeminiThinking,
            endSilenceMs = prefs.vadSilenceDurationMs,
            startOfSpeechSensitivity = prefs.vadStartSensitivity,
            prefixPaddingMs = prefs.vadPrefixPaddingMs,
            endOfSpeechSensitivity = prefs.vadEndSensitivity.takeUnless { it == "DEFAULT" },
            halfDuplexGateEnabled = M1Prefs(context).halfDuplexEnabled
        )
    }

    private fun activateScreeningAfterPreflight(
        context: Context,
        call: Call,
        result: GeminiSetupPreflight.Result,
        label: String
    ) {
        if (call != activeCall || takenOverForCurrentCall || preparedEngine == null || preparedConfig == null) {
            preparedEngine?.close("Call state changed before screening activation")
            preparedEngine = null
            preparedConfig = null
            return
        }

        val now = System.currentTimeMillis()
        Log.i(
            TAG,
            "TOGGLE SCREEN_WITH_JARVIS ts=$now callState=${call.state} " +
                "isMuted=${audioState?.isMuted} audioRoute=${routeName(audioState?.route)}"
        )
        screeningActive = true
        statusNote = label
        val started = GeminiSetupPreflight.applyIfConnected(
            result = result,
            isRinging = call.state == Call.STATE_RINGING,
            onAnswer = { call.answer(VideoProfile.STATE_AUDIO_ONLY) },
            onMuteAndStart = { setMuted(true) }
        )
        if (!started) {
            screeningActive = false
            preparedEngine?.close("Setup preflight was not connected")
            preparedEngine = null
            preparedConfig = null
            return
        }
        JarvisCallService.start(context.applicationContext)
        if (call.state == Call.STATE_ACTIVE) {
            ensureLiveScreenerStarted(context.applicationContext)
        }
        notifyListeners()
    }

    private fun reportPreflightFailure(context: Context, result: GeminiSetupPreflight.Result) {
        val reason = result.message()
        val message = "Jarvis could not connect ($reason). Call was not screened."
        KeystorePrefs(context).lastConnectionError = message
        statusNote = message
        Log.e(
            TAG,
            "Gemini preflight failed: ${result.outcome} detail=${PhoneNumberMask.maskText(result.detail)}"
        )
        JarvisCallService.postAlertNotification(context, "Jarvis connection failed", message)
        notifyListeners()
    }

    private fun scheduleOfflineAutoAnswer(appContext: Context, targetCall: Call, delayMs: Long) {
        offlineAutoDelayJob?.cancel()
        offlineAutoDelayJob = preflightScope.launch {
            if (delayMs > 0L) delay(delayMs)
            mainHandler.post {
                if (targetCall == activeCall && !takenOverForCurrentCall && targetCall.state == Call.STATE_RINGING) {
                    activateOfflineScreening(appContext, targetCall)
                }
            }
        }
    }

    private fun activateOfflineScreening(appContext: Context, call: Call) {
        if (call != activeCall || takenOverForCurrentCall) return
        if (call.state != Call.STATE_RINGING && call.state != Call.STATE_ACTIVE) return

        Log.i(
            TAG,
            "TOGGLE OFFLINE_MESSAGE_TAKER ts=${System.currentTimeMillis()} callState=${call.state}"
        )
        offlineActiveForCall = true
        screeningActive = true
        statusNote = "Offline message taker active"
        if (call.state == Call.STATE_RINGING) {
            call.answer(VideoProfile.STATE_AUDIO_ONLY)
        }
        setMuted(true)
        JarvisCallService.start(appContext)
        if (call.state == Call.STATE_ACTIVE) {
            ensureLiveScreenerStarted(appContext)
        }
        notifyListeners()
    }

    private fun cancelPendingPreflight() {
        offlineAutoDelayJob?.cancel()
        offlineAutoDelayJob = null
        preflightGeneration++
        preflightJob?.cancel()
        preflightJob = null
        preflightEngine?.close("Gemini setup preflight cancelled")
        preflightEngine = null
        preflightCall = null
        preflightIsAuto = false
    }

    private fun cancelAutoScreen() {
        offlineAutoDelayJob?.cancel()
        offlineAutoDelayJob = null
        if (preflightIsAuto) cancelPendingPreflight()
    }

    private fun ensureLiveScreenerStarted(appContext: Context) {
        if (activeScreener != null || activeOfflineTaker != null) return
        if (offlineActiveForCall) {
            val callerNumber = activeCall?.details?.handle?.schemeSpecificPart.orEmpty()
            val taker = OfflineMessageTaker(
                context = appContext,
                callerNumber = callerNumber,
                contactName = activeContactDisplayName,
                onStatusUpdate = { note ->
                    statusNote = note
                    notifyListeners()
                },
                onHangUpRequest = { reason ->
                    Log.i(TAG, "OfflineMessageTaker requested hangUp: ${PhoneNumberMask.maskText(reason)}")
                    hangUp(appContext)
                }
            )
            activeOfflineTaker = taker
            activeCapture = taker.capture
            activePlayer = taker.player
            taker.start()
            return
        }
        val engine = preparedEngine
        val config = preparedConfig
        if (engine == null || config == null) {
            Log.e(TAG, "LiveCallScreener skipped: no successful Gemini setup preflight is available")
            return
        }
        preparedEngine = null
        preparedConfig = null
        val screener = LiveCallScreener(
            context = appContext,
            onStatusUpdate = { note ->
                statusNote = note
                notifyListeners()
            },
            onHangUpRequest = { reason ->
                Log.i(TAG, "LiveCallScreener requested hangUp: ${PhoneNumberMask.maskText(reason)}")
                hangUp(appContext)
            },
            preconnectedEngine = engine,
            preconnectedConfig = config,
            callerNumber = activeCall?.details?.handle?.schemeSpecificPart.orEmpty(),
            contactName = activeContactDisplayName,
            engineModeName = activeEngineModeName
        )
        activeScreener = screener
        activeCapture = screener.capture
        activePlayer = screener.player
        screener.start()
    }

    fun handoffToOfflineAi(
        context: Context,
        fromScreener: LiveCallScreener,
        capture: CallAudioCapture,
        player: CallAudioPlayer,
        callerNumber: String,
        contactName: String,
        engineModeName: String,
        category: CallCategory,
        scamFlagged: Boolean,
        scamReason: String,
        priorTranscripts: List<String>,
        priorCallerTranscripts: List<String>,
        resolvedLanguage: SpeechLanguage
    ) {
        if (activeScreener !== fromScreener || !screeningActive || takenOverForCurrentCall) return
        val appContext = context.applicationContext
        val call = activeCall
        val hasActiveOrRingingCall = call != null &&
            (call.state == Call.STATE_RINGING || call.state == Call.STATE_ACTIVE)
        val modelCheck = OfflineModelAvailability.check(appContext)
        if (!OfflineModelLifecyclePolicy.shouldLoadModel(
                engineMode = ScreeningEngineMode.OFFLINE_AI,
                hasActiveOrRingingCall = hasActiveOrRingingCall
            ) || !modelCheck.ready
        ) {
            Log.w(TAG, "AUTO_HYBRID mid-call fallback: Offline AI unavailable (${modelCheck.detail}); handing off to OfflineMessageTaker")
            handoffToOfflineMessageTaker(
                context = appContext,
                fromScreener = fromScreener,
                capture = capture,
                player = player,
                callerNumber = callerNumber,
                contactName = contactName,
                engineModeName = engineModeName,
                category = category,
                priorTranscripts = priorTranscripts
            )
            return
        }

        val offlineEngine = OfflineSpeechEngine(appContext, KeystorePrefs(appContext).userScamKeywords())
        val baseConfig = buildSessionConfig(appContext)
        val config = baseConfig.copy(language = resolvedLanguage)
        activeScreener = null
        statusNote = "Cloud stalled — switching to Offline AI"
        val offlineScreener = LiveCallScreener(
            context = appContext,
            onStatusUpdate = { note ->
                statusNote = note
                notifyListeners()
            },
            onHangUpRequest = { reason ->
                Log.i(TAG, "LiveCallScreener (offline handoff) requested hangUp: ${PhoneNumberMask.maskText(reason)}")
                hangUp(appContext)
            },
            preconnectedEngine = offlineEngine,
            preconnectedConfig = config,
            callerNumber = callerNumber,
            contactName = contactName,
            engineModeName = engineModeName,
            engineAlreadyConnected = false,
            adoptedCapture = capture,
            adoptedPlayer = player,
            playGreetingOnStart = false,
            adoptedCategory = category,
            adoptedScamFlagged = scamFlagged,
            adoptedScamReason = scamReason,
            adoptedTranscriptLines = priorTranscripts,
            adoptedCallerTranscripts = priorCallerTranscripts
        )
        activeScreener = offlineScreener
        activeCapture = capture
        activePlayer = player
        offlineScreener.start()
        notifyListeners()
    }

    fun handoffToOfflineMessageTaker(
        context: Context,
        fromScreener: LiveCallScreener,
        capture: CallAudioCapture,
        player: CallAudioPlayer,
        callerNumber: String,
        contactName: String,
        engineModeName: String,
        category: CallCategory,
        priorTranscripts: List<String>
    ) {
        if (activeScreener !== fromScreener || !screeningActive || takenOverForCurrentCall) return
        val appContext = context.applicationContext
        activeScreener = null
        offlineActiveForCall = true
        val taker = OfflineMessageTaker(
            context = appContext,
            callerNumber = callerNumber,
            contactName = contactName,
            onStatusUpdate = { note ->
                statusNote = note
                notifyListeners()
            },
            onHangUpRequest = { reason ->
                Log.i(TAG, "OfflineMessageTaker (handoff) requested hangUp: ${PhoneNumberMask.maskText(reason)}")
                hangUp(appContext)
            },
            adoptedCapture = capture,
            adoptedPlayer = player,
            adoptedEngineModeName = engineModeName,
            adoptedCategory = category,
            adoptedTranscriptLines = priorTranscripts,
            playGreetingOnStart = false
        )
        activeOfflineTaker = taker
        activeCapture = capture
        activePlayer = player
        taker.start()
        notifyListeners()
    }

    private fun stopScreeningResources(context: Context) {
        offlineActiveForCall = false
        preparedEngine?.close("Screening resources stopped")
        preparedEngine = null
        preparedConfig = null
        val offlineTaker = activeOfflineTaker
        activeOfflineTaker = null
        offlineTaker?.stop()
        val screener = activeScreener
        activeScreener = null
        screener?.stop()
        activePlayer?.let {
            val belongsToActive = (screener != null && it === screener.player) ||
                (offlineTaker != null && it === offlineTaker.player)
            if (!belongsToActive) it.stopImmediate()
        }
        activeCapture?.let {
            val belongsToActive = (screener != null && it === screener.capture) ||
                (offlineTaker != null && it === offlineTaker.capture)
            if (!belongsToActive) it.stop()
        }
        activePlayer = null
        activeCapture = null
        try {
            context.stopService(Intent(context, JarvisCallService::class.java))
        } catch (_: Exception) {
        }
    }

    fun onTrimMemory(level: Int) {
        mainHandler.post {
            val preflightOffline = preflightEngine as? OfflineSpeechEngine
            val preparedOffline = preparedEngine as? OfflineSpeechEngine
            val screener = activeScreener
            val hasLoaded = (preflightOffline?.isModelLoaded == true) ||
                (preparedOffline?.isModelLoaded == true) ||
                (screener?.hasLoadedOfflineModel() == true)
            when (OfflineModelLifecyclePolicy.onMemoryTrim(
                trimLevel = level,
                isScreeningActive = screeningActive || preflightJob != null,
                hasLoadedModel = hasLoaded
            )) {
                OfflineModelLifecyclePolicy.TrimAction.KEEP -> Unit
                OfflineModelLifecyclePolicy.TrimAction.UNLOAD_IDLE -> {
                    Log.i(TAG, "Unloading idle offline STT model on trim level=$level")
                    preflightOffline?.close("Idle memory trim level=$level")
                    preparedOffline?.close("Idle memory trim level=$level")
                }
                OfflineModelLifecyclePolicy.TrimAction.UNLOAD_AND_FALLBACK -> {
                    val reason = "Android memory trim level=$level"
                    Log.w(TAG, "Low-memory trim during active offline screening; falling back to Message Taker ($reason)")
                    preflightOffline?.onLowMemoryPressure(reason)
                    preparedOffline?.onLowMemoryPressure(reason)
                    screener?.notifyLowMemoryIfOffline(reason)
                }
            }
        }
    }

    private fun notifyListeners() {
        val snap = currentSnapshot()
        mainHandler.post {
            for (l in listeners) {
                l.onCallChanged(snap)
            }
        }
    }
}
