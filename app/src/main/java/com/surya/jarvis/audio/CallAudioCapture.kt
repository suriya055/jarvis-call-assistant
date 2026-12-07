package com.surya.jarvis.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import com.surya.jarvis.call.PermissionAudit
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Captures remote caller audio using VOICE_DOWNLINK (preferred) with fallback to VOICE_CALL.
 * Resamples to 16 kHz mono PCM16 if the HAL provides another sample rate and flags near-zero silence.
 */
class CallAudioCapture(private val context: Context) {

    data class CaptureResult(
        val file: File,
        val sourceName: String,
        val halSampleRateHz: Int,
        val totalSamples16k: Int,
        val maxPeak: Int,
        val averageRms: Double,
        val silenceWatchdogTriggered: Boolean,
        val error: String?
    )

    interface Listener {
        fun onStatus(message: String)
        fun onLevel(rms: Double, peak: Int, elapsedMs: Long)
        fun onWarning(warning: String)
        fun onCaptureFinished(result: CaptureResult)
    }

    interface StreamListener {
        fun onStreamStarted(sourceName: String, halSampleRateHz: Int)
        fun onPcm16kFrame(pcm16Le: ByteArray, sampleCount: Int, rms: Double, peak: Int)
        fun onStreamError(message: String)
        fun onStreamStopped()
    }

    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null

    @Volatile
    private var activeRecord: AudioRecord? = null

    fun isRunning(): Boolean = running.get()

    fun startTenSecondCapture(outFile: File, listener: Listener) {
        if (!running.compareAndSet(false, true)) {
            listener.onWarning("Capture already running")
            return
        }

        workerThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            runCapture(durationMs = 10_000L, outFile = outFile, listener = listener)
        }, "JarvisAudioCapture").apply { start() }
    }

    @Volatile
    private var activeStreamListener: StreamListener? = null

    fun startStreamingCapture(listener: StreamListener) {
        if (!running.compareAndSet(false, true)) {
            listener.onStreamError("Capture already running")
            return
        }
        activeStreamListener = listener

        workerThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            runStreamingCapture()
        }, "JarvisAudioStreamCapture").apply { start() }
    }

    fun updateStreamListener(listener: StreamListener) {
        activeStreamListener = listener
    }

    fun stop() {
        running.set(false)
        try {
            activeRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            workerThread?.join(500)
        } catch (_: InterruptedException) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun runCapture(durationMs: Long, outFile: File, listener: Listener) {
        val hasRecord = PermissionAudit.hasPermission(context, Manifest.permission.RECORD_AUDIO)
        val hasCaptureOutput = PermissionAudit.hasPermission(context, "android.permission.CAPTURE_AUDIO_OUTPUT")
        if (!hasRecord || !hasCaptureOutput) {
            val msg = "Capture blocked: RECORD_AUDIO=$hasRecord, CAPTURE_AUDIO_OUTPUT=$hasCaptureOutput"
            Log.e(TAG, msg)
            listener.onWarning(msg)
            running.set(false)
            listener.onCaptureFinished(
                CaptureResult(outFile, "NONE", 0, 0, 0, 0.0, false, msg)
            )
            return
        }

        val opened = openBestAudioRecord()
        if (opened == null) {
            val msg = "AudioRecord uninitialized for VOICE_DOWNLINK and VOICE_CALL"
            Log.e(TAG, msg)
            listener.onWarning(msg)
            running.set(false)
            listener.onCaptureFinished(
                CaptureResult(outFile, "UNINITIALIZED", 0, 0, 0, 0.0, false, msg)
            )
            return
        }

        val (record, sourceName, halRate) = opened
        activeRecord = record
        listener.onStatus("Capture active: source=$sourceName, halRate=${halRate}Hz")
        Log.i(TAG, "Capture started: source=$sourceName, halRate=${halRate}Hz")

        val targetSamples = ((AudioConfig.SAMPLE_RATE_HZ * durationMs) / 1000L).toInt()
        val captureBuf16k = ShortArray(targetSamples)
        val halFrameSamples = maxOf(160, (halRate * AudioConfig.FRAME_DURATION_MS) / 1000)
        val readBuf = ShortArray(halFrameSamples)
        val resampledBuf = ShortArray(AudioConfig.FRAME_SAMPLES_16K * 4)

        var collected16k = 0
        var maxPeak = 0
        var rmsSum = 0.0
        var frameCount = 0
        var consecutiveSilentMs = 0L
        var silenceTriggered = false
        val startMs = System.currentTimeMillis()

        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                val msg = "AudioRecord failed to enter RECORDSTATE_RECORDING (state=${record.recordingState})"
                Log.e(TAG, msg)
                listener.onWarning(msg)
                return
            }

            while (running.get() && collected16k < targetSamples) {
                val n = record.read(readBuf, 0, readBuf.size)
                if (n < 0) {
                    val msg = "AudioRecord.read error: code=$n"
                    Log.e(TAG, msg)
                    listener.onWarning(msg)
                    break
                }
                if (n == 0) continue

                val outCount = AudioResampler.resampleMono16Bit(
                    readBuf,
                    n,
                    halRate,
                    AudioConfig.SAMPLE_RATE_HZ,
                    resampledBuf
                )

                var sumSq = 0.0
                var framePeak = 0
                for (i in 0 until outCount) {
                    val s = resampledBuf[i].toInt()
                    val a = abs(s)
                    if (a > framePeak) framePeak = a
                    sumSq += s.toDouble() * s.toDouble()
                }
                val rms = if (outCount > 0) sqrt(sumSq / outCount) else 0.0
                if (framePeak > maxPeak) maxPeak = framePeak
                rmsSum += rms
                frameCount++

                val toCopy = minOf(outCount, targetSamples - collected16k)
                System.arraycopy(resampledBuf, 0, captureBuf16k, collected16k, toCopy)
                collected16k += toCopy

                if (rms < AudioConfig.NEAR_ZERO_RMS_THRESHOLD) {
                    consecutiveSilentMs += AudioConfig.FRAME_DURATION_MS
                    if (!silenceTriggered && consecutiveSilentMs >= AudioConfig.SILENCE_WATCHDOG_MS) {
                        silenceTriggered = true
                        val warn = "SILENCE WATCHDOG: RMS stayed near zero (<${AudioConfig.NEAR_ZERO_RMS_THRESHOLD}) for 3s on $sourceName"
                        Log.e(TAG, warn)
                        listener.onWarning(warn)
                    }
                } else {
                    consecutiveSilentMs = 0L
                }

                listener.onLevel(rms, framePeak, System.currentTimeMillis() - startMs)
            }

            WavCodec.writePcm16Wav(outFile, captureBuf16k, collected16k, AudioConfig.SAMPLE_RATE_HZ, 1)
            val avgRms = if (frameCount > 0) rmsSum / frameCount else 0.0
            Log.i(TAG, "Capture complete: samples=$collected16k, maxPeak=$maxPeak, avgRms=${"%.1f".format(avgRms)}, file=${outFile.absolutePath}")
            listener.onCaptureFinished(
                CaptureResult(
                    file = outFile,
                    sourceName = sourceName,
                    halSampleRateHz = halRate,
                    totalSamples16k = collected16k,
                    maxPeak = maxPeak,
                    averageRms = avgRms,
                    silenceWatchdogTriggered = silenceTriggered,
                    error = null
                )
            )
        } catch (e: Exception) {
            val msg = "Capture exception: ${e.message}"
            Log.e(TAG, msg, e)
            listener.onWarning(msg)
            listener.onCaptureFinished(
                CaptureResult(outFile, sourceName, halRate, collected16k, maxPeak, 0.0, silenceTriggered, msg)
            )
        } finally {
            running.set(false)
            try {
                record.stop()
            } catch (_: Exception) {
            }
            try {
                record.release()
            } catch (_: Exception) {
            }
            activeRecord = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun runStreamingCapture() {
        val hasRecord = PermissionAudit.hasPermission(context, Manifest.permission.RECORD_AUDIO)
        val hasCaptureOutput = PermissionAudit.hasPermission(context, "android.permission.CAPTURE_AUDIO_OUTPUT")
        if (!hasRecord || !hasCaptureOutput) {
            running.set(false)
            activeStreamListener?.onStreamError("Capture blocked: RECORD_AUDIO=$hasRecord, CAPTURE_AUDIO_OUTPUT=$hasCaptureOutput")
            activeStreamListener?.onStreamStopped()
            return
        }

        val opened = openBestAudioRecord()
        if (opened == null) {
            running.set(false)
            activeStreamListener?.onStreamError("AudioRecord uninitialized for VOICE_DOWNLINK and VOICE_CALL")
            activeStreamListener?.onStreamStopped()
            return
        }

        val (record, sourceName, halRate) = opened
        activeRecord = record
        Log.i(TAG, "Streaming capture active: source=$sourceName, halRate=${halRate}Hz")
        activeStreamListener?.onStreamStarted(sourceName, halRate)

        val halFrameSamples = maxOf(160, (halRate * AudioConfig.FRAME_DURATION_MS) / 1000)
        val readBuf = ShortArray(halFrameSamples)
        val resampledBuf = ShortArray(AudioConfig.FRAME_SAMPLES_16K * 4)

        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                activeStreamListener?.onStreamError("AudioRecord failed to enter RECORDSTATE_RECORDING")
                return
            }

            while (running.get()) {
                val n = record.read(readBuf, 0, readBuf.size)
                if (n < 0) {
                    activeStreamListener?.onStreamError("AudioRecord.read error: code=$n")
                    break
                }
                if (n == 0) continue

                val outCount = AudioResampler.resampleMono16Bit(
                    readBuf,
                    n,
                    halRate,
                    AudioConfig.SAMPLE_RATE_HZ,
                    resampledBuf
                )
                if (outCount <= 0) continue

                var sumSq = 0.0
                var framePeak = 0
                for (i in 0 until outCount) {
                    val s = resampledBuf[i].toInt()
                    val a = abs(s)
                    if (a > framePeak) framePeak = a
                    sumSq += s.toDouble() * s.toDouble()
                }
                val rms = sqrt(sumSq / outCount.toDouble())
                val byteBuf = ByteArray(outCount * 2)
                java.nio.ByteBuffer.wrap(byteBuf)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .asShortBuffer()
                    .put(resampledBuf, 0, outCount)
                activeStreamListener?.onPcm16kFrame(byteBuf, outCount, rms, framePeak)
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.e(TAG, "Streaming capture exception: ${e.message}", e)
                activeStreamListener?.onStreamError("Streaming capture exception: ${e.message}")
            }
        } finally {
            running.set(false)
            try {
                record.stop()
            } catch (_: Exception) {
            }
            try {
                record.release()
            } catch (_: Exception) {
            }
            activeRecord = null
            activeStreamListener?.onStreamStopped()
        }
    }

    @SuppressLint("MissingPermission")
    private fun openBestAudioRecord(): Triple<AudioRecord, String, Int>? {
        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_DOWNLINK to "VOICE_DOWNLINK",
            MediaRecorder.AudioSource.VOICE_CALL to "VOICE_CALL"
        )
        val candidateRates = intArrayOf(16_000, 48_000, 8_000)

        for ((source, name) in sources) {
            for (rate in candidateRates) {
                val minBuf = AudioRecord.getMinBufferSize(rate, AudioConfig.CHANNEL_IN_CONFIG, AudioConfig.ENCODING)
                if (minBuf <= 0) continue
                val bufBytes = maxOf(minBuf, (rate * 2 * 40) / 1000 * 4)
                try {
                    val rec = AudioRecord(source, rate, AudioConfig.CHANNEL_IN_CONFIG, AudioConfig.ENCODING, bufBytes)
                    if (rec.state == AudioRecord.STATE_INITIALIZED) {
                        if (source == MediaRecorder.AudioSource.VOICE_CALL) {
                            Log.w(TAG, "VOICE_DOWNLINK unavailable; fell back to VOICE_CALL at ${rate}Hz")
                        }
                        return Triple(rec, name, rec.sampleRate)
                    } else {
                        Log.w(TAG, "AudioRecord uninitialized for $name @ ${rate}Hz (state=${rec.state})")
                        rec.release()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed opening AudioRecord $name @ ${rate}Hz: ${e.message}", e)
                }
            }
        }
        return null
    }

    companion object {
        private const val TAG = "JarvisAudioCapture"
    }
}
