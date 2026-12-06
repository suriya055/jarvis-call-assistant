package com.surya.jarvis.ui

import android.content.Intent
import android.os.Bundle
import android.telecom.Call
import android.telecom.CallAudioState
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.surya.jarvis.call.CallController
import com.surya.jarvis.cloud.CallCategory
import com.surya.jarvis.databinding.ActivityCallBinding

class CallActivity : AppCompatActivity(), CallController.Listener {

    private lateinit var binding: ActivityCallBinding
    private val transcriptAdapter = SimulatorTranscriptAdapter()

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
        binding.btnTakeOver.setOnClickListener { CallController.takeOver(this) }
        binding.btnHangUp.setOnClickListener { CallController.hangUp(this) }
        binding.btnOpenAudioLab.setOnClickListener {
            startActivity(Intent(this, AudioLabActivity::class.java))
        }
    }

    override fun onStart() {
        super.onStart()
        CallController.registerListener(this)
    }

    override fun onStop() {
        CallController.unregisterListener(this)
        super.onStop()
    }

    override fun onCallChanged(snapshot: CallController.UiCallSnapshot) {
        if (!snapshot.hasCall) {
            finish()
            return
        }

        binding.tvCallerName.text = snapshot.displayName.ifBlank { "Unknown Caller" }
        binding.tvCallerNumber.text = snapshot.number
        binding.tvCallStatusNote.text = snapshot.statusNote

        val isRinging = snapshot.state == Call.STATE_RINGING
        binding.tvCallBadge.text = when {
            snapshot.isScreening -> "SCREENING · ${snapshot.screeningStateLabel}"
            snapshot.isTakenOver -> "TAKEN OVER"
            isRinging -> "INCOMING CALL"
            else -> "ACTIVE CALL"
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
            if (!snapshot.isTakenOver && (isRinging || !snapshot.isScreening)) View.VISIBLE else View.GONE
        binding.layoutInCallControls.visibility = if (!isRinging) View.VISIBLE else View.GONE
        binding.layoutScreeningActions.visibility = if (!isRinging) View.VISIBLE else View.GONE

        binding.btnMute.text = if (snapshot.isMuted) "Unmute" else "Mute"
        binding.btnSpeaker.text =
            if (snapshot.audioRoute == CallAudioState.ROUTE_SPEAKER) "Earpiece" else "Speaker"
    }
}
