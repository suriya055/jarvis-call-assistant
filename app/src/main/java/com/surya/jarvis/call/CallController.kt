package com.surya.jarvis.call

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.VideoProfile
import android.telephony.PhoneNumberUtils
import android.util.Log
import com.surya.jarvis.audio.CallAudioCapture
import com.surya.jarvis.audio.CallAudioPlayer
import com.surya.jarvis.data.M1Prefs
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Single-process coordinator bridging JarvisInCallService, JarvisCallService, CallActivity, and Audio Lab.
 */
object CallController {

    private const val TAG = "JarvisCallCtrl"

    data class UiCallSnapshot(
        val hasCall: Boolean,
        val number: String,
        val displayName: String,
        val state: Int,
        val isScreening: Boolean,
        val isMuted: Boolean,
        val audioRoute: Int,
        val statusNote: String
    )

    interface Listener {
        fun onCallChanged(snapshot: UiCallSnapshot)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()

    private var serviceRef: WeakReference<InCallService>? = null
    private var activeCall: Call? = null
    private var audioState: CallAudioState? = null

    @Volatile
    private var screeningActive: Boolean = false

    @Volatile
    private var statusNote: String = "Idle"

    private var activeCapture: CallAudioCapture? = null
    private var activePlayer: CallAudioPlayer? = null
    private var autoScreenTask: Runnable? = null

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
        activeCall = call
        screeningActive = false
        val number = call.details.handle?.schemeSpecificPart.orEmpty()
        val contact = ContactsLookup.lookupByNumber(context, number)
        val isEmergency = PhoneNumberUtils.isEmergencyNumber(number)

        Log.i(TAG, "onCallAdded number=$number state=${call.state} emergency=$isEmergency inContacts=${contact?.isInContacts == true} starred=${contact?.isStarred == true}")

        if (call.state == Call.STATE_RINGING) {
            val prefs = M1Prefs(context)
            val shouldSkip = isEmergency || (prefs.skipContactsAndStarred && contact != null)
            if (!prefs.autoScreenUnknown || shouldSkip) {
                statusNote = when {
                    isEmergency -> "Emergency call — screening bypassed"
                    contact != null -> "Known contact (${contact.displayName}) — normal ring"
                    else -> "Auto-screen disabled — normal ring"
                }
            } else {
                val delayMs = prefs.ringDelaySec * 1000L
                statusNote = "Unknown caller — auto-screening in ${prefs.ringDelaySec}s"
                scheduleAutoScreen(context.applicationContext, call, delayMs)
            }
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
        }
        if (newState == Call.STATE_ACTIVE && screeningActive) {
            Log.i(TAG, "Call reached STATE_ACTIVE while screeningActive=true; re-applying setMuted(true)")
            setMuted(true)
        }
        if (newState == Call.STATE_DISCONNECTED || newState == Call.STATE_DISCONNECTING) {
            stopScreeningResources(context)
            statusNote = "Call ended"
        }
        notifyListeners()
    }

    fun onCallRemoved(context: Context, call: Call) {
        if (call == activeCall) {
            cancelAutoScreen()
            activePlayer?.stopImmediate()
            activeCapture?.stop()
            stopScreeningResources(context)
            activeCall = null
            screeningActive = false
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
        cancelAutoScreen()
        screeningActive = true
        statusNote = "Screening active (mic muted)"
        if (call.state == Call.STATE_RINGING) {
            call.answer(VideoProfile.STATE_AUDIO_ONLY)
        }
        setMuted(true)
        JarvisCallService.start(context.applicationContext)
        notifyListeners()
    }

    fun answerNormal() {
        cancelAutoScreen()
        screeningActive = false
        statusNote = "Answered normally"
        activeCall?.answer(VideoProfile.STATE_AUDIO_ONLY)
        setMuted(false)
        notifyListeners()
    }

    fun hangUp(context: Context) {
        cancelAutoScreen()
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
        cancelAutoScreen()
        stopScreeningResources(context)
        screeningActive = false
        setMuted(false)
        serviceRef?.get()?.setAudioRoute(CallAudioState.ROUTE_EARPIECE)
        val elapsed = System.currentTimeMillis() - t0
        statusNote = "Taken over (${elapsed}ms) — two-way earpiece audio"
        Log.i(TAG, "Take Over completed in ${elapsed}ms")
        notifyListeners()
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

    fun registerAudioHandles(capture: CallAudioCapture?, player: CallAudioPlayer?) {
        if (capture != null) activeCapture = capture
        if (player != null) activePlayer = player
    }

    fun currentSnapshot(): UiCallSnapshot {
        val call = activeCall
        val number = call?.details?.handle?.schemeSpecificPart.orEmpty()
        val displayName = call?.details?.callerDisplayName?.takeIf { it.isNotBlank() } ?: number
        return UiCallSnapshot(
            hasCall = call != null,
            number = number,
            displayName = displayName,
            state = call?.state ?: Call.STATE_DISCONNECTED,
            isScreening = screeningActive,
            isMuted = audioState?.isMuted == true,
            audioRoute = audioState?.route ?: CallAudioState.ROUTE_EARPIECE,
            statusNote = statusNote
        )
    }

    private fun scheduleAutoScreen(appContext: Context, targetCall: Call, delayMs: Long) {
        cancelAutoScreen()
        val task = Runnable {
            if (activeCall == targetCall && targetCall.state == Call.STATE_RINGING) {
                Log.i(TAG, "Auto-screen ring delay elapsed (${delayMs}ms); answering call")
                answerAndStartScreening(appContext)
            }
        }
        autoScreenTask = task
        mainHandler.postDelayed(task, delayMs)
    }

    private fun cancelAutoScreen() {
        autoScreenTask?.let { mainHandler.removeCallbacks(it) }
        autoScreenTask = null
    }

    private fun stopScreeningResources(context: Context) {
        activePlayer?.stopImmediate()
        activeCapture?.stop()
        try {
            context.stopService(Intent(context, JarvisCallService::class.java))
        } catch (_: Exception) {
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
