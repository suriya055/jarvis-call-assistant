package com.surya.jarvis.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.telecom.CallAudioState
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.surya.jarvis.call.CallController
import com.surya.jarvis.cloud.CallCategory
import com.surya.jarvis.databinding.ActivityCallBinding
import java.util.Locale

class CallActivity : AppCompatActivity(), CallController.Listener {

    private lateinit var binding: ActivityCallBinding
    private val transcriptAdapter = SimulatorTranscriptAdapter()
    private val uiHandler = Handler(Looper.getMainLooper())
    private var keypadVisible = false
    private var activeConnectTimeMs = 0L

    private val timerTicker = object : Runnable {
        override fun run() {
            if (activeConnectTimeMs > 0L) {
                val sec = ((System.currentTimeMillis() - activeConnectTimeMs) / 1000L).coerceAtLeast(0L)
                binding.tvCallTimer.text = String.format(Locale.US, "%02d:%02d", sec / 60L, sec % 60L)
                binding.tvCallTimer.visibility = View.VISIBLE
                uiHandler.postDelayed(this, 1000L)
            } else {
                binding.tvCallTimer.visibility = View.GONE
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)

        binding = ActivityCallBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.rvLiveTranscript.layoutManager = LinearLayoutManager(this)
        binding.rvLiveTranscript.adapter = transcriptAdapter

        binding.btnAnswerNormal.setOnClickListener { CallController.answerNormal() }
        binding.btnDecline.setOnClickListener { CallController.hangUp(this) }
        binding.btnScreenWithJarvis.setOnClickListener { CallController.answerAndStartScreening(this) }
        binding.btnMute.setOnClickListener { CallController.toggleMute() }
        binding.btnSpeaker.setOnClickListener {
            val isSpeaker = CallController.currentSnapshot().audioRoute == CallAudioState.ROUTE_SPEAKER
            CallController.setSpeakerphone(!isSpeaker)
        }
        binding.btnInCallKeypad.setOnClickListener {
            keypadVisible = !keypadVisible
            binding.layoutInCallKeypad.visibility = if (keypadVisible) View.VISIBLE else View.GONE
            binding.btnInCallKeypad.text = if (keypadVisible) "Hide Pad" else "Keypad"
        }
        binding.btnTakeOver.setOnClickListener { CallController.takeOver(this) }
        binding.btnHangUp.setOnClickListener { CallController.hangUp(this) }
        binding.btnOpenAudioLab.setOnClickListener {
            startActivity(Intent(this, AudioLabActivity::class.java))
        }

        wireDtmfKeypad()
    }

    private fun wireDtmfKeypad() {
        val g = binding.inCallDialpad
        val keys = listOf(
            g.key1 to '1', g.key2 to '2', g.key3 to '3',
            g.key4 to '4', g.key5 to '5', g.key6 to '6',
            g.key7 to '7', g.key8 to '8', g.key9 to '9',
            g.keyStar to '*', g.key0 to '0', g.keyHash to '#'
        )
        for ((v, ch) in keys) {
            v.setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                CallController.playDtmfTone(ch)
                uiHandler.postDelayed({ CallController.stopDtmfTone() }, 120L)
                binding.tvDtmfEntered.append(ch.toString())
            }
        }
    }

    override fun onStart() {
        super.onStart()
        CallController.registerListener(this)
    }

    override fun onStop() {
        uiHandler.removeCallbacks(timerTicker)
        CallController.unregisterListener(this)
        super.onStop()
    }

    override fun onCallChanged(snapshot: CallController.UiCallSnapshot) {
        if (!snapshot.hasCall) {
            activeConnectTimeMs = 0L
            uiHandler.removeCallbacks(timerTicker)
            finish()
            return
        }

        val name = snapshot.displayName.ifBlank { "Unknown Caller" }
        binding.tvCallerName.text = name
        binding.tvCallerNumber.text = snapshot.number
        binding.tvCallStatusNote.text = snapshot.statusNote
        AvatarHelper.bind(
            tvInitials = binding.tvCallAvatar,
            ivPhoto = null,
            name = name,
            number = snapshot.number,
            isScam = snapshot.scamFlagged
        )

        val isRinging = snapshot.state == Call.STATE_RINGING
        val isDialing = snapshot.state == Call.STATE_DIALING ||
            snapshot.state == Call.STATE_CONNECTING ||
            snapshot.state == Call.STATE_SELECT_PHONE_ACCOUNT

        binding.tvCallBadge.text = when {
            snapshot.isScreening -> "SCREENING · ${snapshot.screeningStateLabel}"
            snapshot.isTakenOver -> "TAKEN OVER"
            isRinging -> "INCOMING CALL"
            isDialing -> "DIALING…"
            snapshot.isOutgoing -> "OUTGOING CALL"
            else -> "IN CALL"
        }

        if (snapshot.state == Call.STATE_ACTIVE) {
            val connMs = snapshot.connectTimeMillis.takeIf { it > 0L } ?: System.currentTimeMillis()
            if (activeConnectTimeMs == 0L) {
                activeConnectTimeMs = connMs
                uiHandler.removeCallbacks(timerTicker)
                uiHandler.post(timerTicker)
            }
        } else {
            activeConnectTimeMs = 0L
            uiHandler.removeCallbacks(timerTicker)
            binding.tvCallTimer.visibility = View.GONE
        }

        if (snapshot.isScreening || snapshot.category != CallCategory.UNKNOWN) {
            binding.tvCategoryBadge.visibility = View.VISIBLE
            binding.tvCategoryBadge.text = snapshot.category.displayLabel
        } else {
            binding.tvCategoryBadge.visibility = View.GONE
        }
        if (snapshot.scamFlagged || snapshot.category == CallCategory.SCAM) {
            binding.tvScamAlertBanner.visibility = View.VISIBLE
            binding.tvScamAlertBanner.text = snapshot.scamReason.ifBlank {
                "OTP / Scam Call Warning"
            }
        } else {
            binding.tvScamAlertBanner.visibility = View.GONE
        }

        val bubbles = snapshot.liveTranscripts.map { line ->
            SimBubble(
                id = line.id,
                fromJarvis = line.fromJarvis,
                text = line.text,
                isPartial = line.isPartial
            )
        }
        if (bubbles.isNotEmpty()) {
            binding.rvLiveTranscript.visibility = View.VISIBLE
            transcriptAdapter.submitAll(bubbles)
            binding.rvLiveTranscript.scrollToPosition(bubbles.size - 1)
        } else {
            binding.rvLiveTranscript.visibility = View.GONE
        }

        binding.layoutRingingActions.visibility = if (isRinging) View.VISIBLE else View.GONE
        binding.btnScreenWithJarvis.visibility =
            if (!snapshot.isOutgoing && !snapshot.isTakenOver && !snapshot.isScreening && (isRinging || snapshot.state == Call.STATE_ACTIVE)) {
                View.VISIBLE
            } else {
                View.GONE
            }
        binding.layoutInCallControls.visibility = if (!isRinging) View.VISIBLE else View.GONE
        binding.layoutScreeningActions.visibility = if (!isRinging) View.VISIBLE else View.GONE
        binding.btnTakeOver.visibility =
            if (snapshot.isScreening && !snapshot.isTakenOver) View.VISIBLE else View.GONE
        if (isRinging && keypadVisible) {
            keypadVisible = false
            binding.layoutInCallKeypad.visibility = View.GONE
        }

        binding.btnMute.text = if (snapshot.isMuted) "Unmute" else "Mute"
        binding.btnSpeaker.text =
            if (snapshot.audioRoute == CallAudioState.ROUTE_SPEAKER) "Earpiece" else "Speaker"
    }
}
