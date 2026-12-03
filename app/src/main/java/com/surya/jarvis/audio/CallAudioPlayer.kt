package com.surya.jarvis.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.telecom.Call
import android.util.Log
import com.surya.jarvis.call.CallController
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Plays 16 kHz mono PCM16 into cellular uplink using USAGE_CALL_ASSISTANT + TYPE_TELEPHONY.
 * Supports immediate stop (<100 ms) and optional user-enabled speakerphone acoustic fallback.
 */
class CallAudioPlayer(private val context: Context) {

    interface Listener {
        fun onPlaybackStatus(status: String)
        fun onRoutedDevice(description: String, isTelephony: Boolean)
        fun onPlaybackError(error: String)
        fun onPlaybackFinished()
    }

    private val playing = AtomicBoolean(false)
    private var playThread: Thread? = null

    @Volatile
    private var activeTrack: AudioTrack? = null

    private data class TrackConfig(
        val sampleRateHz: Int,
        val channelMask: Int,
        val channels: Int
    )

    fun isPlaying(): Boolean = playing.get()

    fun playPcm16k(
        samples16k: ShortArray,
        label: String,
        acousticFallbackEnabled: Boolean,
        listener: Listener
    ) {
        stopImmediate()
        if (!playing.compareAndSet(false, true)) return

        playThread = Thread({
            runPlayback(samples16k, label, acousticFallbackEnabled, listener)
        }, "JarvisAudioPlayer").apply { start() }
    }

    fun stopImmediate() {
        playing.set(false)
        val track = activeTrack
        activeTrack = null
        if (track != null) {
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                }
                track.flush()
                track.stop()
            } catch (_: Exception) {
            } finally {
                try {
                    track.release()
                } catch (_: Exception) {
                }
            }
        }
        try {
            playThread?.join(100)
        } catch (_: InterruptedException) {
        }
        playThread = null
    }

    private fun runPlayback(
        samples16k: ShortArray,
        label: String,
        acousticFallbackEnabled: Boolean,
        listener: Listener
    ) {
        val startSnap = CallController.currentSnapshot()
        if (!startSnap.hasCall || startSnap.state != Call.STATE_ACTIVE) {
            val err = "Playback blocked: call is not in STATE_ACTIVE (hasCall=${startSnap.hasCall}, state=${startSnap.state})"
            Log.w(TAG, err)
            listener.onPlaybackError(err)
            playing.set(false)
            listener.onPlaybackFinished()
            return
        }

        val telephonyDevice = AudioDeviceInspector.findTelephonyOutput(context)
        var useAcousticFallback = false
        if (telephonyDevice == null) {
            val err = "TYPE_TELEPHONY output device not found in AudioManager.getDevices()"
            Log.e(TAG, err)
            listener.onPlaybackError(err)
            if (!acousticFallbackEnabled) {
                playing.set(false)
                listener.onPlaybackFinished()
                return
            }
            useAcousticFallback = true
        }

        val trackResult = if (!useAcousticFallback) {
            openTelephonyTrack(telephonyDevice!!)
        } else {
            openAcousticFallbackTrack()
        }

        if (trackResult == null) {
            val err = "Failed to initialize AudioTrack for ${if (useAcousticFallback) "acoustic fallback" else "TYPE_TELEPHONY"}"
            Log.e(TAG, err)
            listener.onPlaybackError(err)
            playing.set(false)
            listener.onPlaybackFinished()
            return
        }

        var (track, cfg) = trackResult
        activeTrack = track

        try {
            if (useAcousticFallback) {
                CallController.setSpeakerphone(true)
                listener.onPlaybackStatus("Playing [$label] via ACOUSTIC FALLBACK (speakerphone)")
            } else {
                listener.onPlaybackStatus("Playing [$label] via TYPE_TELEPHONY (${cfg.sampleRateHz}Hz, ch=${cfg.channels})")
            }

            track.play()
            val routed = track.routedDevice
            val routedDesc = AudioDeviceInspector.formatDevice(routed)
            val isTelephonyRouted = routed?.type == AudioDeviceInfo.TYPE_TELEPHONY
            Log.i(TAG, "[$label] getRoutedDevice() -> $routedDesc (isTelephony=$isTelephonyRouted)")
            listener.onRoutedDevice(routedDesc, isTelephonyRouted)

            if (!useAcousticFallback && !isTelephonyRouted) {
                val warn = "AudioTrack routed to ${AudioDeviceInspector.typeName(routed?.type ?: -1)} instead of TYPE_TELEPHONY!"
                Log.e(TAG, warn)
                listener.onPlaybackError(warn)
                if (!acousticFallbackEnabled) {
                    return
                }
                // Switch cleanly to user-enabled acoustic fallback
                track.pause()
                track.flush()
                track.release()
                val fallback = openAcousticFallbackTrack() ?: return
                track = fallback.first
                cfg = fallback.second
                activeTrack = track
                CallController.setSpeakerphone(true)
                track.play()
                listener.onRoutedDevice(AudioDeviceInspector.formatDevice(track.routedDevice), false)
            }

            // Stream in 20 ms chunks using pre-allocated buffers
            val resampledBuf = ShortArray(AudioConfig.FRAME_SAMPLES_16K * 6)
            val stereoBuf = ShortArray(AudioConfig.FRAME_SAMPLES_16K * 12)
            var offset = 0
            while (playing.get() && offset < samples16k.size) {
                val snap = CallController.currentSnapshot()
                if (!snap.hasCall || snap.state != Call.STATE_ACTIVE) {
                    Log.w(TAG, "Call state changed away from ACTIVE (hasCall=${snap.hasCall}, state=${snap.state}); stopping track immediately")
                    break
                }
                val chunkLen = minOf(AudioConfig.FRAME_SAMPLES_16K, samples16k.size - offset)
                val slice = samples16k.copyOfRange(offset, offset + chunkLen)
                val resampledCount = AudioResampler.resampleMono16Bit(
                    slice,
                    chunkLen,
                    AudioConfig.SAMPLE_RATE_HZ,
                    cfg.sampleRateHz,
                    resampledBuf
                )
                val written = if (cfg.channels == 2) {
                    val stereoCount = AudioResampler.monoToStereo(resampledBuf, resampledCount, stereoBuf)
                    track.write(stereoBuf, 0, stereoCount, AudioTrack.WRITE_BLOCKING)
                } else {
                    track.write(resampledBuf, 0, resampledCount, AudioTrack.WRITE_BLOCKING)
                }
                if (written < 0) {
                    Log.e(TAG, "AudioTrack.write failed: $written")
                    listener.onPlaybackError("AudioTrack.write error $written")
                    break
                }
                offset += chunkLen
            }
        } catch (e: Exception) {
            Log.e(TAG, "Playback error: ${e.message}", e)
            listener.onPlaybackError("Playback error: ${e.message}")
        } finally {
            playing.set(false)
            val t = activeTrack
            activeTrack = null
            if (t != null) {
                try {
                    t.stop()
                } catch (_: Exception) {
                }
                try {
                    t.release()
                } catch (_: Exception) {
                }
            }
            listener.onPlaybackFinished()
        }
    }

    private fun openTelephonyTrack(telephonyDevice: AudioDeviceInfo): Pair<AudioTrack, TrackConfig>? {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        // Try 16000 Hz mono first, then 48000 Hz stereo (matching Port 12 incall_music_uplink),
        // without PERFORMANCE_MODE_LOW_LATENCY so AudioPolicyManager does not force FAST/primary.
        val candidates = listOf(
            TrackConfig(16_000, AudioConfig.CHANNEL_OUT_MONO_CONFIG, 1),
            TrackConfig(48_000, AudioConfig.CHANNEL_OUT_STEREO_CONFIG, 2),
            TrackConfig(16_000, AudioConfig.CHANNEL_OUT_STEREO_CONFIG, 2),
            TrackConfig(48_000, AudioConfig.CHANNEL_OUT_MONO_CONFIG, 1)
        )

        for (cfg in candidates) {
            val minBuf = AudioTrack.getMinBufferSize(cfg.sampleRateHz, cfg.channelMask, AudioConfig.ENCODING)
            if (minBuf <= 0) continue
            val bufBytes = maxOf(minBuf, (cfg.sampleRateHz * cfg.channels * 2 * 40) / 1000)
            val format = AudioFormat.Builder()
                .setSampleRate(cfg.sampleRateHz)
                .setChannelMask(cfg.channelMask)
                .setEncoding(AudioConfig.ENCODING)
                .build()

            try {
                val track = AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                if (track.state == AudioTrack.STATE_INITIALIZED) {
                    val preferredOk = track.setPreferredDevice(telephonyDevice)
                    Log.i(
                        TAG,
                        "Opened AudioTrack (${cfg.sampleRateHz}Hz ch=${cfg.channels}, usage=USAGE_MEDIA, no LOW_LATENCY), setPreferredDevice=$preferredOk"
                    )
                    return track to cfg
                } else {
                    Log.w(TAG, "AudioTrack uninitialized for ${cfg.sampleRateHz}Hz ch=${cfg.channels}")
                    track.release()
                }
            } catch (e: Exception) {
                Log.w(TAG, "AudioTrack config rejected (${cfg.sampleRateHz}Hz ch=${cfg.channels}): ${e.message}")
            }
        }
        return null
    }

    private fun openAcousticFallbackTrack(): Pair<AudioTrack, TrackConfig>? {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val cfg = TrackConfig(16_000, AudioConfig.CHANNEL_OUT_MONO_CONFIG, 1)
        val minBuf = AudioTrack.getMinBufferSize(cfg.sampleRateHz, cfg.channelMask, AudioConfig.ENCODING)
        val format = AudioFormat.Builder()
            .setSampleRate(cfg.sampleRateHz)
            .setChannelMask(cfg.channelMask)
            .setEncoding(AudioConfig.ENCODING)
            .build()
        return try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuf, 4096))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (track.state == AudioTrack.STATE_INITIALIZED) track to cfg else {
                track.release(); null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Acoustic fallback AudioTrack failed", e)
            null
        }
    }

    companion object {
        private const val TAG = "JarvisAudioPlayer"
    }
}
