package com.surya.jarvis.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.telecom.Call
import android.util.Log
import com.surya.jarvis.call.CallController
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Plays 16 kHz mono PCM16 into cellular uplink using USAGE_MEDIA + TYPE_TELEPHONY.
 * Supports immediate stop (<100 ms) and optional user-enabled speakerphone acoustic fallback.
 */
class CallAudioPlayer(private val context: Context) {

    interface Listener {
        fun onPlaybackStatus(status: String)
        fun onRoutedDevice(description: String, isTelephony: Boolean)
        fun onPlaybackError(error: String)
        fun onPlaybackFinished()
        fun onPlaybackDrained() = Unit
    }

    private val playing = AtomicBoolean(false)
    private val streamWriting = AtomicBoolean(false)
    private val flushRequested = AtomicBoolean(false)
    private val lastAudioWriteMs = AtomicLong(0L)
    private val playbackFramesWritten = AtomicLong(0L)
    private val streamQueue = LinkedBlockingQueue<ShortArray>(512)
    @Volatile
    private var drainGate: PlaybackQueueDrainGate? = null
    private var playThread: Thread? = null

    @Volatile
    private var activeTrack: AudioTrack? = null

    internal data class TrackConfig(
        val sampleRateHz: Int,
        val channelMask: Int,
        val channels: Int
    )

    fun isPlaying(): Boolean = playing.get()

    /** True while live audio chunks are queued or actively being written into AudioTrack. */
    fun isActivelyWriting(): Boolean {
        if (!playing.get()) return false
        if (streamWriting.get() || streamQueue.isNotEmpty()) return true
        return (System.currentTimeMillis() - lastAudioWriteMs.get()) < 160L
    }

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

    /**
     * Opens a persistent Port 12 (USAGE_MEDIA + TYPE_TELEPHONY, 16 kHz mono, no LOW_LATENCY)
     * AudioTrack stream for live conversational chunks and cached WAV prompts.
     */
    @Volatile
    private var activeStreamListener: Listener? = null

    fun startStream(
        label: String,
        acousticFallbackEnabled: Boolean,
        listener: Listener
    ) {
        stopImmediate()
        streamQueue.clear()
        flushRequested.set(false)
        playbackFramesWritten.set(0L)
        drainGate = PlaybackQueueDrainGate()
        activeStreamListener = listener
        if (!playing.compareAndSet(false, true)) return

        playThread = Thread({
            runStreamingPlayback(label, acousticFallbackEnabled)
        }, "JarvisAudioStreamPlayer").apply { start() }
    }

    fun updateStreamListener(listener: Listener) {
        activeStreamListener = listener
    }

    fun enqueuePcm16kBytes(pcm16Le: ByteArray) {
        enqueuePcmAtSampleRate(pcm16Le, AudioConfig.SAMPLE_RATE_HZ)
    }

    fun enqueuePcmAtSampleRate(pcmLe: ByteArray, sampleRateHz: Int) {
        if (!playing.get() || pcmLe.size < 2) return
        val count = pcmLe.size / 2
        val shorts = ShortArray(count)
        ByteBuffer.wrap(pcmLe, 0, count * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
        if (sampleRateHz <= 0 || sampleRateHz == AudioConfig.SAMPLE_RATE_HZ) {
            enqueueShorts16k(shorts)
        } else {
            val outLen = ((count.toLong() * AudioConfig.SAMPLE_RATE_HZ) / sampleRateHz).toInt().coerceAtLeast(1) + 16
            val resampled = ShortArray(outLen)
            val written = AudioResampler.resampleMono16Bit(shorts, count, sampleRateHz, AudioConfig.SAMPLE_RATE_HZ, resampled)
            if (written > 0) enqueueShorts16k(resampled.copyOf(written))
        }
    }

    fun enqueueShorts16k(samples16k: ShortArray) {
        if (!playing.get() || samples16k.isEmpty()) return
        drainGate?.onAudioQueued()
        // Enqueue in 20 ms (320 sample) slices so barge-in flushes within <= 20 ms
        var offset = 0
        while (offset < samples16k.size && playing.get()) {
            val end = minOf(offset + AudioConfig.FRAME_SAMPLES_16K, samples16k.size)
            val slice = samples16k.copyOfRange(offset, end)
            if (!streamQueue.offer(slice)) {
                streamQueue.poll()
                streamQueue.offer(slice)
            }
            offset = end
        }
    }

    fun flushStream() {
        flushRequested.set(true)
        streamQueue.clear()
        drainGate?.onAudioFlushed()
        streamWriting.set(false)
        lastAudioWriteMs.set(0L)
        playbackFramesWritten.set(0L)
        val track = activeTrack ?: return
        try {
            track.pause()
            track.flush()
        } catch (_: Exception) {
        }
    }

    fun stopImmediate() {
        playing.set(false)
        streamWriting.set(false)
        streamQueue.clear()
        lastAudioWriteMs.set(0L)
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

    private fun runStreamingPlayback(
        label: String,
        acousticFallbackEnabled: Boolean
    ) {
        val startSnap = CallController.currentSnapshot()
        if (!startSnap.hasCall || startSnap.state != Call.STATE_ACTIVE) {
            val err = "Stream blocked: call not in STATE_ACTIVE (state=${startSnap.state})"
            Log.w(TAG, err)
            activeStreamListener?.onPlaybackError(err)
            playing.set(false)
            activeStreamListener?.onPlaybackFinished()
            return
        }

        val telephonyDevice = AudioDeviceInspector.findTelephonyOutput(context)
        val trackResult = if (telephonyDevice != null) {
            openTelephonyTrack(telephonyDevice)
        } else if (acousticFallbackEnabled) {
            openAcousticFallbackTrack()
        } else {
            null
        }

        if (trackResult == null) {
            val err = "Failed opening AudioTrack stream for [$label]"
            Log.e(TAG, err)
            activeStreamListener?.onPlaybackError(err)
            playing.set(false)
            activeStreamListener?.onPlaybackFinished()
            return
        }

        var (track, cfg) = trackResult
        activeTrack = track

        try {
            awaitStreamPrebuffer()
            if (!playing.get()) return

            track.play()
            val routed = track.routedDevice
            val routedDesc = AudioDeviceInspector.formatDevice(routed)
            val isTelephonyRouted = routed?.type == AudioDeviceInfo.TYPE_TELEPHONY
            Log.i(TAG, "[$label stream] getRoutedDevice() -> $routedDesc (isTelephony=$isTelephonyRouted, rate=${cfg.sampleRateHz}Hz, ch=${cfg.channels})")
            activeStreamListener?.onRoutedDevice(routedDesc, isTelephonyRouted)

            val resampledBuf = ShortArray(AudioConfig.FRAME_SAMPLES_16K * 6)
            val stereoBuf = ShortArray(AudioConfig.FRAME_SAMPLES_16K * 12)
            val underrunLogThrottle = UnderrunLogThrottle(
                initialCount = track.underrunCount,
                startedAtMs = System.currentTimeMillis()
            )
            var trackPausedForIdle = false
            var idleEmptySinceMs = 0L

            while (playing.get()) {
                val snap = CallController.currentSnapshot()
                if (!snap.hasCall || snap.state != Call.STATE_ACTIVE) {
                    Log.w(TAG, "Call left STATE_ACTIVE (${snap.state}); stopping AudioTrack stream immediately")
                    break
                }

                val slice = streamQueue.poll(40, TimeUnit.MILLISECONDS)
                val now = System.currentTimeMillis()
                underrunLogThrottle.sample(track.underrunCount, now)?.let { stats ->
                    Log.i(
                        TAG,
                        "[$label stream] AudioTrack underruns=${stats.count} delta=${stats.delta}"
                    )
                }
                if (slice == null) {
                    streamWriting.set(false)
                    if (idleEmptySinceMs == 0L) idleEmptySinceMs = now
                    val playedFrames = track.playbackHeadPosition.toLong() and 0xffffffffL
                    val drainedNow = drainGate?.onQueueDrained(
                        queueEmpty = streamQueue.isEmpty(),
                        writerIdle = !streamWriting.get(),
                        nowMs = now,
                        playbackHeadReachedEnd = playedFrames >= playbackFramesWritten.get()
                    ) == true
                    if (drainedNow) {
                        activeStreamListener?.onPlaybackDrained()
                    }
                    // Pause idle AudioTrack after >300ms empty queue so AudioFlinger does not hit BUFFER TIMEOUT / restoreTrack_l
                    if (!trackPausedForIdle && streamQueue.isEmpty() &&
                        (drainedNow || (now - idleEmptySinceMs >= IDLE_PAUSE_THRESHOLD_MS))
                    ) {
                        runCatching {
                            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                                track.pause()
                                track.flush()
                            }
                            playbackFramesWritten.set(0L)
                            trackPausedForIdle = true
                        }
                    }
                    continue
                }
                idleEmptySinceMs = 0L
                if (flushRequested.getAndSet(false)) {
                    streamWriting.set(false)
                    continue
                }
                if (trackPausedForIdle || track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    runCatching { track.play() }
                    trackPausedForIdle = false
                }

                streamWriting.set(true)
                lastAudioWriteMs.set(now)

                val resampledCount = AudioResampler.resampleMono16Bit(
                    slice,
                    slice.size,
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
                    Log.e(TAG, "Stream AudioTrack.write failed: $written")
                    activeStreamListener?.onPlaybackError("AudioTrack.write error $written")
                    break
                }
                playbackFramesWritten.addAndGet(written.toLong() / cfg.channels)
            }
        } catch (e: Exception) {
            if (playing.get()) {
                Log.e(TAG, "Streaming playback error: ${e.message}", e)
                activeStreamListener?.onPlaybackError("Streaming playback error: ${e.message}")
            }
        } finally {
            playing.set(false)
            streamWriting.set(false)
            streamQueue.clear()
            drainGate = null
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
            activeStreamListener?.onPlaybackFinished()
        }
    }

    private fun openTelephonyTrack(telephonyDevice: AudioDeviceInfo): Pair<AudioTrack, TrackConfig>? {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        // Try 16000 Hz mono first, then 48000 Hz stereo (matching Port 12 incall_music_uplink),
        // without PERFORMANCE_MODE_LOW_LATENCY so AudioPolicyManager does not force FAST/primary.
        val candidates = preferredTelephonyConfigs()

        for (cfg in candidates) {
            val minBuf = AudioTrack.getMinBufferSize(cfg.sampleRateHz, cfg.channelMask, AudioConfig.ENCODING)
            if (minBuf <= 0) continue
            val bufBytes = maxOf(minBuf * 4, (cfg.sampleRateHz * cfg.channels * 2 * 40) / 1000)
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
                    track.setVolume(AudioTrack.getMaxVolume())
                    Log.i(
                        TAG,
                        "Opened AudioTrack (${cfg.sampleRateHz}Hz ch=${cfg.channels}, usage=USAGE_MEDIA, no LOW_LATENCY, vol=${AudioTrack.getMaxVolume()}), setPreferredDevice=$preferredOk"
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

    private fun awaitStreamPrebuffer() {
        val deadline = System.currentTimeMillis() + STREAM_PREBUFFER_TIMEOUT_MS
        while (
            playing.get() &&
            streamQueue.size < STREAM_PREBUFFER_FRAMES &&
            System.currentTimeMillis() < deadline
        ) {
            try {
                Thread.sleep(PREBUFFER_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
        Log.i(TAG, "Stream prebuffer ready: frames=${streamQueue.size}")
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
        private const val STREAM_PREBUFFER_FRAMES = 10
        private const val STREAM_PREBUFFER_TIMEOUT_MS = 1_000L
        private const val PREBUFFER_POLL_MS = 5L
        private const val IDLE_PAUSE_THRESHOLD_MS = 300L

        internal fun preferredTelephonyConfigs(): List<TrackConfig> = listOf(
            TrackConfig(AudioConfig.SAMPLE_RATE_HZ, AudioConfig.CHANNEL_OUT_MONO_CONFIG, 1),
            TrackConfig(48_000, AudioConfig.CHANNEL_OUT_STEREO_CONFIG, 2),
            TrackConfig(AudioConfig.SAMPLE_RATE_HZ, AudioConfig.CHANNEL_OUT_STEREO_CONFIG, 2),
            TrackConfig(48_000, AudioConfig.CHANNEL_OUT_MONO_CONFIG, 1)
        )
    }
}

internal class UnderrunLogThrottle(
    private val intervalMs: Long = 1_000L,
    initialCount: Int,
    startedAtMs: Long
) {
    data class Snapshot(val count: Int, val delta: Int)

    private var lastLogMs = startedAtMs
    private var lastCount = initialCount

    fun sample(count: Int, nowMs: Long): Snapshot? {
        if (nowMs - lastLogMs < intervalMs) return null

        val snapshot = Snapshot(count, count - lastCount)
        lastCount = count
        lastLogMs = nowMs
        return snapshot
    }
}
