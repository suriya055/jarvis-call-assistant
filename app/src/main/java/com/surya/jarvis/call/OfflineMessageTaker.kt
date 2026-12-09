package com.surya.jarvis.call

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telecom.Call
import android.util.Log
import com.surya.jarvis.audio.AudioConfig
import com.surya.jarvis.audio.CallAudioCapture
import com.surya.jarvis.audio.CallAudioPlayer
import com.surya.jarvis.audio.EnergyVad
import com.surya.jarvis.audio.PlaybackDrainAwaiter
import com.surya.jarvis.audio.WavCodec
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.data.M1Prefs
import com.surya.jarvis.data.ScreeningEngineMode
import com.surya.jarvis.security.EncryptedCallLogStore
import com.surya.jarvis.security.EncryptedMessageStore
import com.surya.jarvis.security.KeystorePrefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-Kotlin state & timing policy for Stage 1 Offline Message Taker.
 */
class OfflineMessageSessionPolicy(
    private val initialSilenceTimeoutMs: Long = 8_000L,
    private val postPromptSilenceTimeoutMs: Long = 6_000L,
    private val postUtteranceGraceMs: Long = 1_500L
) {
    enum class Phase {
        PLAYING_GREETING,
        WAITING_INITIAL_SPEECH,
        PLAYING_STILL_THERE,
        WAITING_AFTER_STILL_THERE,
        CAPTURING_MESSAGE,
        COMPLETING,
        DONE
    }

    enum class Action {
        NONE,
        PLAY_STILL_THERE,
        FINISH_WITH_MESSAGE,
        FINISH_NO_MESSAGE
    }

    @Volatile
    var phase: Phase = Phase.PLAYING_GREETING
        private set

    private var waitStartedAtMs: Long = 0L
    private var lastUtteranceEndedAtMs: Long? = null
    private var speechActive: Boolean = false
    private var stillTherePlayed: Boolean = false

    @Synchronized
    fun onGreetingDrained(nowMs: Long) {
        if (phase != Phase.PLAYING_GREETING) return
        phase = Phase.WAITING_INITIAL_SPEECH
        waitStartedAtMs = nowMs
    }

    @Synchronized
    fun onStillThereDrained(nowMs: Long) {
        if (phase != Phase.PLAYING_STILL_THERE) return
        phase = Phase.WAITING_AFTER_STILL_THERE
        waitStartedAtMs = nowMs
    }

    @Synchronized
    fun onCallerSpeechStarted(nowMs: Long) {
        if (phase == Phase.COMPLETING || phase == Phase.DONE) return
        speechActive = true
        lastUtteranceEndedAtMs = null
        phase = Phase.CAPTURING_MESSAGE
    }

    @Synchronized
    fun onCallerUtteranceCompleted(nowMs: Long) {
        if (phase == Phase.COMPLETING || phase == Phase.DONE) return
        speechActive = false
        lastUtteranceEndedAtMs = nowMs
        phase = Phase.CAPTURING_MESSAGE
    }

    @Synchronized
    fun tick(nowMs: Long, hasCapturedSpeech: Boolean): Action {
        return when (phase) {
            Phase.PLAYING_GREETING, Phase.PLAYING_STILL_THERE, Phase.COMPLETING, Phase.DONE ->
                Action.NONE

            Phase.WAITING_INITIAL_SPEECH -> {
                if (!stillTherePlayed && nowMs - waitStartedAtMs >= initialSilenceTimeoutMs) {
                    stillTherePlayed = true
                    phase = Phase.PLAYING_STILL_THERE
                    Action.PLAY_STILL_THERE
                } else {
                    Action.NONE
                }
            }

            Phase.WAITING_AFTER_STILL_THERE -> {
                if (nowMs - waitStartedAtMs >= postPromptSilenceTimeoutMs) {
                    phase = Phase.COMPLETING
                    if (hasCapturedSpeech) Action.FINISH_WITH_MESSAGE else Action.FINISH_NO_MESSAGE
                } else {
                    Action.NONE
                }
            }

            Phase.CAPTURING_MESSAGE -> {
                val endedAt = lastUtteranceEndedAtMs
                if (!speechActive && endedAt != null && nowMs - endedAt >= postUtteranceGraceMs) {
                    phase = Phase.COMPLETING
                    if (hasCapturedSpeech) Action.FINISH_WITH_MESSAGE else Action.FINISH_NO_MESSAGE
                } else {
                    Action.NONE
                }
            }
        }
    }

    @Synchronized
    fun markDone() {
        phase = Phase.DONE
    }
}

/**
 * Stage 1 completely offline message taker (zero network, zero API key):
 * answers call -> plays cached greeting WAV -> captures caller speech via VOICE_DOWNLINK + EnergyVad ->
 * persists encrypted 16 kHz WAV -> plays cached goodbye WAV -> requests hang up.
 */
class OfflineMessageTaker(
    private val context: Context,
    private val callerNumber: String,
    private val contactName: String = "",
    private val onStatusUpdate: (String) -> Unit,
    private val onHangUpRequest: (String) -> Unit,
    private val adoptedCapture: CallAudioCapture? = null,
    private val adoptedPlayer: CallAudioPlayer? = null,
    private val adoptedEngineModeName: String = ScreeningEngineMode.OFFLINE_MESSAGE_ONLY.name,
    private val adoptedCategory: com.surya.jarvis.cloud.CallCategory = com.surya.jarvis.cloud.CallCategory.UNKNOWN,
    private val adoptedTranscriptLines: List<String> = emptyList(),
    private val playGreetingOnStart: Boolean = true
) {

    private val appContext = context.applicationContext
    private val m1Prefs = M1Prefs(appContext)
    private val ksPrefs = KeystorePrefs(appContext)
    private val mode: GreetingMode = ksPrefs.greetingMode
    private val language: SpeechLanguage = ksPrefs.language

    val capture = adoptedCapture ?: CallAudioCapture(appContext)
    val player = adoptedPlayer ?: CallAudioPlayer(appContext)

    private val vad = EnergyVad()
    private val policy = OfflineMessageSessionPolicy()
    private val messageStore = EncryptedMessageStore(
        directory = File(appContext.filesDir, "messages"),
        pairedCallLogsDir = File(appContext.filesDir, "call_logs")
    )
    private val callLogStore = EncryptedCallLogStore(
        directory = File(appContext.filesDir, "call_logs"),
        pairedMessagesDir = File(appContext.filesDir, "messages")
    )
    private val capturedUtterances = ByteArrayOutputStream()
    private val activeUtteranceFallback = ByteArrayOutputStream()
    private val captureLock = Any()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stopped = AtomicBoolean(false)
    private val finishing = AtomicBoolean(false)
    private val recordSaved = AtomicBoolean(false)
    @Volatile
    private var takenOver = false

    @Volatile
    private var playbackDrainSignal: CompletableDeferred<Unit>? = null

    @Volatile
    private var greetingStartedAtMs: Long = 0L

    private var timerJob: Job? = null
    private var maxCallRunnable: Runnable? = null

    fun start() {
        greetingStartedAtMs = SystemClock.elapsedRealtime()
        scheduleMaxCallCap()

        val playbackListener = object : CallAudioPlayer.Listener {
            override fun onPlaybackStatus(status: String) {
                Log.i(TAG, "Offline player status: $status")
            }

            override fun onRoutedDevice(description: String, isTelephony: Boolean) {
                Log.i(TAG, "Offline player routed -> $description (isTelephony=$isTelephony)")
                if (!isTelephony && !m1Prefs.acousticFallbackEnabled) {
                    finishAndHangUp(hasSpeech = false, reason = "AudioTrack not routed to TYPE_TELEPHONY")
                }
            }

            override fun onPlaybackError(error: String) {
                Log.e(TAG, "Offline player error: $error")
            }

            override fun onPlaybackFinished() {
                Log.i(TAG, "Offline player stream finished")
            }

            override fun onPlaybackDrained() {
                val now = SystemClock.elapsedRealtime()
                playbackDrainSignal?.complete(Unit)
                when (policy.phase) {
                    OfflineMessageSessionPolicy.Phase.PLAYING_GREETING -> {
                        Log.i(TAG, "Offline greeting drained in ${now - greetingStartedAtMs}ms; listening for message")
                        policy.onGreetingDrained(now)
                        onStatusUpdate("Offline message taker — listening")
                    }
                    OfflineMessageSessionPolicy.Phase.PLAYING_STILL_THERE -> {
                        Log.i(TAG, "Offline still-there prompt drained; waiting for caller")
                        policy.onStillThereDrained(now)
                    }
                    else -> Unit
                }
            }
        }

        if (adoptedPlayer != null && !playGreetingOnStart) {
            player.updateStreamListener(playbackListener)
            onStatusUpdate("Leave your message after the beep")
            CallController.updateLiveScreeningMeta(
                stateLabel = "Recording Message",
                category = adoptedCategory,
                scamFlagged = false,
                scamReason = ""
            )
            mainHandler.postDelayed({
                if (!stopped.get() && policy.phase == OfflineMessageSessionPolicy.Phase.PLAYING_GREETING) {
                    policy.onGreetingDrained(SystemClock.elapsedRealtime())
                    onStatusUpdate("Offline message taker — listening")
                }
            }, 3_500L)
        } else {
            player.startStream(
                label = "JarvisOfflineMsg",
                acousticFallbackEnabled = m1Prefs.acousticFallbackEnabled,
                listener = playbackListener
            )

            val greetingSamples = loadPromptSamples(PromptKind.GREETING)
            onStatusUpdate("Offline message taker — greeting")
            CallController.updateLiveScreeningMeta(
                stateLabel = CallScreeningState.Greeting.label,
                category = com.surya.jarvis.cloud.CallCategory.UNKNOWN,
                scamFlagged = false,
                scamReason = ""
            )
            player.enqueueShorts16k(greetingSamples)
        }

        val captureListener = object : CallAudioCapture.StreamListener {
            override fun onStreamStarted(sourceName: String, halSampleRateHz: Int) {
                Log.i(TAG, "Offline capture started: source=$sourceName halRate=${halSampleRateHz}Hz")
            }

            override fun onPcm16kFrame(pcm16Le: ByteArray, sampleCount: Int, rms: Double, peak: Int) {
                if (stopped.get() || finishing.get()) return
                val phase = policy.phase
                if (phase == OfflineMessageSessionPolicy.Phase.PLAYING_GREETING ||
                    phase == OfflineMessageSessionPolicy.Phase.PLAYING_STILL_THERE ||
                    phase == OfflineMessageSessionPolicy.Phase.COMPLETING ||
                    phase == OfflineMessageSessionPolicy.Phase.DONE
                ) {
                    return
                }

                val now = SystemClock.elapsedRealtime()
                val vadDecision = vad.processFrame(pcm16Le, sampleCount * 2)
                if (vadDecision.event == EnergyVad.Event.SPEECH_STARTED) {
                    policy.onCallerSpeechStarted(now)
                    synchronized(captureLock) {
                        activeUtteranceFallback.reset()
                        activeUtteranceFallback.write(pcm16Le, 0, sampleCount * 2)
                    }
                    onStatusUpdate("Offline message taker — recording message")
                    Log.i(TAG, "Offline caller speech started (threshold=${"%.1f".format(vadDecision.speechThresholdRms)})")
                } else if (vadDecision.isSpeechActive) {
                    synchronized(captureLock) {
                        activeUtteranceFallback.write(pcm16Le, 0, sampleCount * 2)
                    }
                }

                val totalCapturedNow = synchronized(captureLock) {
                    capturedUtterances.size() + activeUtteranceFallback.size()
                }
                if (totalCapturedNow >= MAX_MESSAGE_PCM_BYTES) {
                    Log.i(TAG, "Per-message 90s cap reached ($totalCapturedNow bytes); finishing message")
                    finishAndHangUp(hasSpeech = true, reason = "Offline message saved (90s limit)")
                    return
                }

                if (vadDecision.event == EnergyVad.Event.UTTERANCE_COMPLETE) {
                    val bytes = vadDecision.utterancePcm
                    synchronized(captureLock) {
                        if (bytes != null && bytes.isNotEmpty()) {
                            capturedUtterances.write(bytes)
                        } else if (activeUtteranceFallback.size() > 0) {
                            capturedUtterances.write(activeUtteranceFallback.toByteArray())
                        }
                        activeUtteranceFallback.reset()
                    }
                    policy.onCallerUtteranceCompleted(now)
                    Log.i(TAG, "Offline utterance complete (${vadDecision.utteranceMs}ms, reason=${vadDecision.endReason})")
                }
            }

            override fun onStreamError(message: String) {
                Log.e(TAG, "Offline capture error: $message")
                if (!stopped.get()) onStatusUpdate("Capture warning: $message")
            }

            override fun onStreamStopped() {
                Log.i(TAG, "Offline capture stopped")
            }
        }
        if (adoptedCapture != null) {
            capture.updateStreamListener(captureListener)
        } else {
            capture.startStreamingCapture(captureListener)
        }

        timerJob = scope.launch {
            while (isActive && !stopped.get() && !finishing.get()) {
                delay(200L)
                val now = SystemClock.elapsedRealtime()
                val hasSpeech = synchronized(captureLock) {
                    capturedUtterances.size() > 0 || activeUtteranceFallback.size() > 0
                }
                when (policy.tick(now, hasSpeech)) {
                    OfflineMessageSessionPolicy.Action.PLAY_STILL_THERE -> {
                        Log.i(TAG, "Offline silence timeout; playing still-there prompt")
                        onStatusUpdate("Offline message taker — checking if caller is there")
                        player.enqueueShorts16k(loadPromptSamples(PromptKind.STILL_THERE))
                    }
                    OfflineMessageSessionPolicy.Action.FINISH_WITH_MESSAGE -> {
                        finishAndHangUp(hasSpeech = true, reason = "Offline message saved")
                        break
                    }
                    OfflineMessageSessionPolicy.Action.FINISH_NO_MESSAGE -> {
                        finishAndHangUp(hasSpeech = false, reason = "No caller message left")
                        break
                    }
                    OfflineMessageSessionPolicy.Action.NONE -> Unit
                }
            }
        }
    }

    private fun finishAndHangUp(hasSpeech: Boolean, reason: String) {
        if (stopped.get() || !finishing.compareAndSet(false, true)) return
        policy.markDone()
        scope.launch {
            val savedMsg = if (hasSpeech) saveEncryptedMessageSafely() else null
            val savedDurationMs = savedMsg?.durationMs ?: 0L
            val closingKind = if (hasSpeech && savedDurationMs > 0L) {
                PromptKind.GOODBYE
            } else {
                PromptKind.GOODBYE_PLAIN
            }
            val closingSamples = loadPromptSamples(closingKind)
            if (!stopped.get() && CallController.currentSnapshot().state == Call.STATE_ACTIVE) {
                val signal = CompletableDeferred<Unit>()
                playbackDrainSignal = signal
                player.flushStream()
                player.enqueueShorts16k(closingSamples)
                val timeoutMs = EndCallPlaybackPolicy.cachedGoodbyeTimeoutMs(closingSamples.size)
                PlaybackDrainAwaiter.await(signal, timeoutMs)
                playbackDrainSignal = null
            }

            val logSummaryMsg = if (savedDurationMs > 0L) {
                "Saved encrypted voice message (${savedDurationMs / 1000.0}s)"
            } else {
                reason
            }
            val notifSummaryMsg = if (savedDurationMs > 0L) {
                "Saved encrypted message (${savedDurationMs / 1000.0}s) from ${PhoneNumberMask.maskNumber(callerNumber).ifBlank { "Unknown" }}"
            } else {
                reason
            }
            persistCallRecord(
                outcome = if (takenOver) "Taken Over" else if (savedDurationMs > 0L) "Message Saved" else "No Message",
                summary = logSummaryMsg,
                audioFileName = savedMsg?.audioFileName
            )
            onStatusUpdate(logSummaryMsg)
            if (savedDurationMs > 0L) {
                JarvisCallService.postAlertNotification(
                    appContext,
                    "Jarvis Offline Message Saved",
                    notifSummaryMsg
                )
            }
            mainHandler.post { onHangUpRequest(notifSummaryMsg) }
        }
    }

    private fun saveEncryptedMessageSafely(): EncryptedMessageStore.SavedMessage? {
        val pcmBytes = synchronized(captureLock) {
            if (activeUtteranceFallback.size() > 0) {
                capturedUtterances.write(activeUtteranceFallback.toByteArray())
                activeUtteranceFallback.reset()
            }
            capturedUtterances.toByteArray()
        }
        if (pcmBytes.size < AudioConfig.FRAME_BYTES_16K_MONO * 5) {
            return null
        }
        return try {
            val saved = messageStore.saveMessage(
                pcm16kLe = pcmBytes,
                callerNumber = callerNumber,
                timestampMs = System.currentTimeMillis(),
                mode = mode.name,
                language = language.name
            )
            Log.i(TAG, "Saved encrypted offline message id=${saved.id} durationMs=${saved.durationMs}")
            saved
        } catch (e: Exception) {
            Log.e(TAG, "Failed saving encrypted offline message", e)
            null
        }
    }

    private fun persistCallRecord(outcome: String, summary: String, audioFileName: String?) {
        if (!recordSaved.compareAndSet(false, true)) return
        try {
            callLogStore.saveRecord(
                timestampMs = System.currentTimeMillis(),
                callerNumber = callerNumber,
                contactName = contactName,
                engineMode = adoptedEngineModeName,
                category = adoptedCategory.name,
                categoryLabel = if (adoptedCategory == com.surya.jarvis.cloud.CallCategory.UNKNOWN) "Message" else adoptedCategory.displayLabel,
                scamFlagged = false,
                scamReason = "",
                outcome = outcome,
                summary = summary,
                transcriptLines = adoptedTranscriptLines,
                audioFileName = audioFileName
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed saving offline call record", e)
        }
    }

    fun markTakenOver() {
        takenOver = true
    }

    private fun loadPromptSamples(kind: PromptKind): ShortArray {
        val primary = ScreeningPolicy.assetPath(kind, mode, language)
        val fallback = ScreeningPolicy.assetPath(kind, mode, SpeechLanguage.ENGLISH_IN)
        return WavCodec.loadAssetWav16kMono(appContext, primary)
            ?: WavCodec.loadAssetWav16kMono(appContext, fallback)
            ?: WavCodec.generateSineTone16k(freqHz = 660.0, durationMs = 280, amplitude = 5000)
    }

    private fun scheduleMaxCallCap() {
        val capMs = m1Prefs.maxCallMinutes * 60_000L
        val r = Runnable {
            if (!stopped.get()) {
                val hasSpeech = synchronized(captureLock) {
                    capturedUtterances.size() > 0 || activeUtteranceFallback.size() > 0
                }
                finishAndHangUp(hasSpeech, "Offline max call duration reached")
            }
        }
        maxCallRunnable = r
        mainHandler.postDelayed(r, capMs)
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        maxCallRunnable?.let { mainHandler.removeCallbacks(it) }
        maxCallRunnable = null
        timerJob?.cancel()
        playbackDrainSignal?.complete(Unit)
        capture.stop()
        player.stopImmediate()
        if (!recordSaved.get()) {
            val savedMsg = saveEncryptedMessageSafely()
            persistCallRecord(
                outcome = if (takenOver) "Taken Over" else if (savedMsg != null) "Message Saved" else "Ended",
                summary = if (takenOver) "Call taken over by owner" else "Offline message session ended",
                audioFileName = savedMsg?.audioFileName
            )
        }
        scope.cancel()
        Log.i(TAG, "OfflineMessageTaker stopped cleanly")
    }

    companion object {
        private const val TAG = "JarvisOfflineTaker"
        const val MAX_MESSAGE_PCM_BYTES = AudioConfig.SAMPLE_RATE_HZ * 2 * 90 // 90 s max message
    }
}
