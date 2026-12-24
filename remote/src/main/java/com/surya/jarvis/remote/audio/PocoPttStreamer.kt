package com.surya.jarvis.remote.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import com.surya.jarvis.shared.audio.PcmChunkFramer
import com.surya.jarvis.shared.protocol.ProtocolConstants
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Push-to-Talk (PTT) microphone capture helper running on POCO while the user holds Hold-to-Talk.
 * Captures 16 kHz mono PCM16 using VOICE_COMMUNICATION (with AEC + NS when supported) and slices
 * output into fixed 640-byte (20 ms) chunks for BRAIN_TO_CALLER relay.
 */
class PocoPttStreamer(
    private val onPcmFrame640: (ByteArray) -> Unit,
    private val onCaptureError: (String) -> Unit = {}
) {

    private val running = AtomicBoolean(false)
    private var captureThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null

    val isCapturing: Boolean
        get() = running.get()

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        val minBuf = AudioRecord.getMinBufferSize(
            ProtocolConstants.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(ProtocolConstants.AUDIO_FRAME_PCM_BYTES * 8)

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                ProtocolConstants.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf
            )
        } catch (t: Throwable) {
            running.set(false)
            Log.e(TAG, "Failed creating AudioRecord for PTT", t)
            onCaptureError("AudioRecord init failed: ${t.message}")
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            running.set(false)
            runCatching { record.release() }
            onCaptureError("AudioRecord not initialized")
            return false
        }

        val sessionId = record.audioSessionId
        if (AcousticEchoCanceler.isAvailable()) {
            runCatching {
                AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }.getOrNull()?.let { echoCanceler = it }
        }
        if (NoiseSuppressor.isAvailable()) {
            runCatching {
                NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }.getOrNull()?.let { noiseSuppressor = it }
        }

        audioRecord = record
        return try {
            record.startRecording()
            Log.i(TAG, "[PTT_START] sampleRate=16000 aec=${echoCanceler != null} ns=${noiseSuppressor != null}")
            val framer = PcmChunkFramer()
            val readBuf = ByteArray(ProtocolConstants.AUDIO_FRAME_PCM_BYTES * 2)
            captureThread = Thread({
                try {
                    while (running.get()) {
                        val read = record.read(readBuf, 0, readBuf.size)
                        if (read > 0) {
                            for (chunk640 in framer.push(readBuf, 0, read)) {
                                if (!running.get()) break
                                onPcmFrame640(chunk640)
                            }
                        } else if (read < 0) {
                            Log.w(TAG, "AudioRecord read error=$read")
                            break
                        }
                    }
                    framer.flushPadded()?.let { tail ->
                        onPcmFrame640(tail)
                    }
                } catch (t: Throwable) {
                    if (running.get()) {
                        Log.e(TAG, "PTT capture loop error", t)
                    }
                }
            }, "jarvis-ptt-capture").apply { start() }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed starting AudioRecord", t)
            stop()
            onCaptureError("Could not start mic capture: ${t.message}")
            false
        }
    }

    fun stop() {
        val wasRunning = running.getAndSet(false)
        val rec = audioRecord
        audioRecord = null
        runCatching { rec?.stop() }
        val thread = captureThread
        captureThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(250L) }
        }
        runCatching { rec?.release() }
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        if (wasRunning) {
            Log.i(TAG, "[PTT_STOP] Mic capture stopped")
        }
    }

    companion object {
        private const val TAG = "PocoPttStreamer"
    }
}
