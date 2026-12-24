package com.surya.jarvis.remote.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import com.surya.jarvis.shared.audio.BoundedAudioFrameQueue
import com.surya.jarvis.shared.protocol.ProtocolConstants
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Plays incoming caller 16 kHz mono PCM16 audio on POCO's speaker/earpiece when user enables Listen.
 * Muted by default to avoid acoustic feedback.
 */
class PocoMonitorPlayer {

    private val enabled = AtomicBoolean(false)
    private val queue = BoundedAudioFrameQueue<ByteArray>(capacity = 25)
    private val writerExecutor = Executors.newSingleThreadExecutor()
    private val draining = AtomicBoolean(false)

    @Volatile
    private var track: AudioTrack? = null

    fun setEnabled(enable: Boolean) {
        val was = enabled.getAndSet(enable)
        if (!enable && was) {
            stopAndFlush()
        } else if (enable && !was) {
            ensureTrack()
        }
        Log.i(TAG, "Listen caller monitor enabled=$enable")
    }

    fun isEnabled(): Boolean = enabled.get()

    fun enqueueCallerPcm16k(pcm16kLe: ByteArray) {
        if (!enabled.get() || pcm16kLe.isEmpty()) return
        queue.enqueue(pcm16kLe)
        drainAsync()
    }

    fun stopAndFlush() {
        queue.clear()
        val t = track
        track = null
        if (t != null) {
            runCatching { t.pause() }
            runCatching { t.flush() }
            runCatching { t.release() }
        }
    }

    fun release() {
        enabled.set(false)
        stopAndFlush()
        writerExecutor.shutdownNow()
    }

    private fun ensureTrack(): AudioTrack? {
        track?.let { return it }
        return synchronized(this) {
            track?.let { return it }
            val minBuf = AudioTrack.getMinBufferSize(
                ProtocolConstants.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(ProtocolConstants.AUDIO_FRAME_PCM_BYTES * 8)

            val created = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(ProtocolConstants.SAMPLE_RATE_HZ)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(minBuf)
                    .build()
            }.getOrNull() ?: return null

            runCatching { created.play() }
            track = created
            created
        }
    }

    private fun drainAsync() {
        if (!draining.compareAndSet(false, true)) return
        writerExecutor.execute {
            try {
                while (enabled.get()) {
                    val pcm = queue.poll() ?: break
                    val t = ensureTrack() ?: break
                    t.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                }
            } finally {
                draining.set(false)
                if (enabled.get() && queue.stats().queuedFrames > 0) {
                    drainAsync()
                }
            }
        }
    }

    companion object {
        private const val TAG = "PocoMonitorPlayer"
    }
}
