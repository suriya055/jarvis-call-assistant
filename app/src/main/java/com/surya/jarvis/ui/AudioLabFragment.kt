package com.surya.jarvis.ui

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.os.CountDownTimer
import android.telecom.Call
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import com.surya.jarvis.audio.AudioConfig
import com.surya.jarvis.audio.AudioDeviceInspector
import com.surya.jarvis.audio.CallAudioCapture
import com.surya.jarvis.audio.CallAudioPlayer
import com.surya.jarvis.audio.WavCodec
import com.surya.jarvis.call.CallController
import com.surya.jarvis.call.PermissionAudit
import com.surya.jarvis.data.M1Prefs
import com.surya.jarvis.databinding.FragmentAudioLabBinding
import java.io.File

class AudioLabFragment : Fragment(), CallController.Listener {

    private var _binding: FragmentAudioLabBinding? = null
    private val binding get() = _binding!!

    private var capture: CallAudioCapture? = null
    private var player: CallAudioPlayer? = null
    private var localDumpTrack: AudioTrack? = null
    private var t4Timer: CountDownTimer? = null

    private val dumpFile: File
        get() = File(requireContext().filesDir, "audio_lab_capture.wav")

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentAudioLabBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val ctx = requireContext().applicationContext
        capture = CallAudioCapture(ctx)
        player = CallAudioPlayer(ctx)
        CallController.registerAudioHandles(capture, player)

        refreshDiagnostics()

        binding.btnRefreshDevices.setOnClickListener { refreshDiagnostics() }
        binding.btnMuteToggleLab.setOnClickListener {
            CallController.toggleMute()
        }
        binding.btnSetMicMuted.setOnClickListener {
            CallController.setMuted(true)
        }
        binding.btnSetMicUnmuted.setOnClickListener {
            CallController.setMuted(false)
        }

        binding.btnStartCapture10s.setOnClickListener { startCapture() }
        binding.btnPlayLocalDump.setOnClickListener { playDumpLocally() }
        binding.btnPlayTone1k.setOnClickListener { playToneAndTtsIntoCall() }
        binding.btnStopPlayback.setOnClickListener {
            player?.stopImmediate()
            stopLocalDumpTrack()
            binding.tvPlaybackStatus.text = "Playback stopped immediately"
        }
        binding.btnT4Retest.setOnClickListener { startT4Retest() }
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
        if (_binding == null) return
        binding.tvMicStateLab.text = if (!snapshot.hasCall) {
            "Call Mic: no active call"
        } else {
            "Call Mic: ${if (snapshot.isMuted) "MUTED" else "UNMUTED"}"
        }
    }

    private fun refreshDiagnostics() {
        val ctx = context ?: return
        val report = PermissionAudit.auditAll(ctx, "AudioLab")
        binding.tvPermStatus.text = report.toDisplayString()
        binding.tvDeviceList.text = AudioDeviceInspector.formatAllDevices(ctx)
    }

    private fun startCapture() {
        val cap = capture ?: return
        clearError()
        binding.tvCaptureStatus.text = "Starting 10s capture..."
        binding.progressRms.progress = 0

        cap.startTenSecondCapture(dumpFile, object : CallAudioCapture.Listener {
            override fun onStatus(message: String) {
                activity?.runOnUiThread {
                    if (_binding != null) binding.tvCaptureStatus.text = message
                }
            }

            override fun onLevel(rms: Double, peak: Int, elapsedMs: Long) {
                activity?.runOnUiThread {
                    if (_binding == null) return@runOnUiThread
                    val sec = elapsedMs / 1000.0
                    binding.progressRms.progress = rms.toInt().coerceIn(0, binding.progressRms.max)
                    binding.tvCaptureStatus.text =
                        "Recording ${"%.1f".format(sec)}s / 10s | RMS=${"%.0f".format(rms)} | Peak=$peak"
                }
            }

            override fun onWarning(warning: String) {
                activity?.runOnUiThread {
                    if (_binding != null) showError(warning)
                }
            }

            override fun onCaptureFinished(result: CallAudioCapture.CaptureResult) {
                activity?.runOnUiThread {
                    if (_binding == null) return@runOnUiThread
                    if (result.error != null) {
                        showError(result.error)
                        binding.tvCaptureStatus.text = "Capture failed: ${result.error}"
                    } else {
                        binding.tvCaptureStatus.text =
                            "Saved ${result.file.name} (${result.sourceName} @ ${result.halSampleRateHz}Hz)\n" +
                                "Samples=${result.totalSamples16k}, MaxPeak=${result.maxPeak}, AvgRMS=${"%.1f".format(result.averageRms)}" +
                                if (result.silenceWatchdogTriggered) "\nWARNING: 3s silence detected!" else ""
                    }
                }
            }
        })
    }

    private fun playToneAndTtsIntoCall() {
        val p = player ?: return
        val ctx = context ?: return
        clearError()
        val acousticFallback = M1Prefs(ctx).acousticFallbackEnabled
        val micMuted = CallController.currentSnapshot().isMuted

        binding.tvPlaybackStatus.text = "Preparing 13s 1kHz tone + TTS (~15s, micMuted=$micMuted)..."
        Thread {
            val tone = WavCodec.generateSineTone16k(freqHz = 1000.0, durationMs = 13_000, amplitude = 10_000)
            val gap = ShortArray(AudioConfig.SAMPLE_RATE_HZ / 2) // 0.5s gap
            val (ttsSamples, ttsSource) = WavCodec.generateLocalTtsSample16k(ctx)
            val combined = ShortArray(tone.size + gap.size + ttsSamples.size)
            System.arraycopy(tone, 0, combined, 0, tone.size)
            System.arraycopy(gap, 0, combined, tone.size, gap.size)
            System.arraycopy(ttsSamples, 0, combined, tone.size + gap.size, ttsSamples.size)

            p.playPcm16k(
                samples16k = combined,
                label = "15s 1kHz+TTS (micMuted=$micMuted, $ttsSource)",
                acousticFallbackEnabled = acousticFallback,
                listener = object : CallAudioPlayer.Listener {
                    override fun onPlaybackStatus(status: String) {
                        activity?.runOnUiThread {
                            if (_binding != null) binding.tvPlaybackStatus.text = status
                        }
                    }

                    override fun onRoutedDevice(description: String, isTelephony: Boolean) {
                        activity?.runOnUiThread {
                            if (_binding != null) {
                                binding.tvPlaybackStatus.append("\ngetRoutedDevice(): $description\ntelephony=$isTelephony")
                            }
                        }
                    }

                    override fun onPlaybackError(error: String) {
                        activity?.runOnUiThread {
                            if (_binding != null) showError(error)
                        }
                    }

                    override fun onPlaybackFinished() {
                        activity?.runOnUiThread {
                            if (_binding != null) binding.tvPlaybackStatus.append("\nPlayback finished")
                        }
                    }
                }
            )
        }.start()
    }

    private fun playDumpLocally() {
        if (!dumpFile.exists()) {
            showError("No capture WAV found yet at ${dumpFile.name}")
            return
        }
        clearError()
        stopLocalDumpTrack()
        Thread {
            try {
                val pcm = WavCodec.readWavAs16kMono(dumpFile)
                if (pcm.isEmpty()) return@Thread
                val minBuf = AudioTrack.getMinBufferSize(
                    AudioConfig.SAMPLE_RATE_HZ,
                    AudioConfig.CHANNEL_OUT_MONO_CONFIG,
                    AudioConfig.ENCODING
                )
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(AudioConfig.SAMPLE_RATE_HZ)
                            .setChannelMask(AudioConfig.CHANNEL_OUT_MONO_CONFIG)
                            .setEncoding(AudioConfig.ENCODING)
                            .build()
                    )
                    .setBufferSizeInBytes(maxOf(minBuf, 4096))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                localDumpTrack = track
                track.play()
                track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                track.stop()
                track.release()
                localDumpTrack = null
            } catch (e: Exception) {
                Log.e(TAG, "Failed playing local WAV dump", e)
            }
        }.start()
    }

    private fun stopLocalDumpTrack() {
        try {
            localDumpTrack?.pause()
            localDumpTrack?.flush()
            localDumpTrack?.release()
        } catch (_: Exception) {
        }
        localDumpTrack = null
    }

    private fun showError(msg: String) {
        binding.tvAudioError.visibility = View.VISIBLE
        binding.tvAudioError.text = msg
    }

    private fun clearError() {
        binding.tvAudioError.visibility = View.GONE
        binding.tvAudioError.text = ""
    }

    private fun startT4Retest() {
        val snap = CallController.currentSnapshot()
        if (!snap.hasCall || snap.state != Call.STATE_ACTIVE) {
            val msg = "T4 Retest requires an active call (STATE_ACTIVE). Current state=${snap.state}"
            binding.tvT4RetestStatus.text = msg
            Log.w(TAG, msg)
            return
        }
        t4Timer?.cancel()
        CallController.setMuted(true)
        Log.i(TAG, "T4 retest started on STATE_ACTIVE: forced setMuted(true)")
        t4Timer = object : CountDownTimer(10_000L, 1_000L) {
            override fun onTick(millisUntilFinished: Long) {
                if (_binding == null) return
                val cur = CallController.currentSnapshot()
                val sec = (millisUntilFinished + 999) / 1000
                if (!cur.hasCall || cur.state != Call.STATE_ACTIVE) {
                    cancel()
                    binding.tvT4RetestStatus.text = "T4 Retest aborted: call left STATE_ACTIVE"
                    return
                }
                binding.tvT4RetestStatus.text =
                    "T4 Retest (${sec}s): isMuted=${cur.isMuted} | state=ACTIVE\nSpeak near Redmi 7A mic — second phone must hear silence."
            }

            override fun onFinish() {
                if (_binding == null) return
                val cur = CallController.currentSnapshot()
                Log.i(TAG, "T4 retest finished: isMuted=${cur.isMuted}, state=${cur.state}")
                binding.tvT4RetestStatus.text =
                    "T4 Retest complete (isMuted=${cur.isMuted}). Report whether second phone heard silence."
            }
        }.start()
    }

    override fun onDestroyView() {
        t4Timer?.cancel()
        t4Timer = null
        stopLocalDumpTrack()
        _binding = null
        super.onDestroyView()
    }

    companion object {
        private const val TAG = "JarvisAudioLab"
    }
}
