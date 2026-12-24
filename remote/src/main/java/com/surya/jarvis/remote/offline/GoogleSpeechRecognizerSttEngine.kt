package com.surya.jarvis.remote.offline

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.surya.jarvis.shared.model.SpeechLanguage
import com.surya.jarvis.shared.protocol.ProtocolConstants
import java.io.File
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Streaming STT engine backed by Android's [SpeechRecognizer] (com.google.android.tts)
 * using [RecognizerIntent.EXTRA_AUDIO_SOURCE] (Android 13+ / API 33+).
 *
 * Supports Tamil (`ta-IN`), Indian English (`en-IN`), and Tanglish (`ta-IN` free-form).
 * Falls back to [fallbackEngine] if `EXTRA_AUDIO_SOURCE` is unsupported or recognition fails.
 */
class GoogleSpeechRecognizerSttEngine(
    private val context: Context,
    private val language: SpeechLanguage,
    private val fallbackEngine: PocoStreamingSttEngine? = null
) : PocoStreamingSttEngine {

    override val name: String = "google-tts-stt(${languageTagFor(language)})"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val appContext = context.applicationContext
    private val initialized = AtomicBoolean(false)

    private var recognizer: SpeechRecognizer? = null
    private var readPipe: ParcelFileDescriptor? = null
    private var writePipe: ParcelFileDescriptor? = null
    private var pipeOut: OutputStream? = null
    private var resultLatch: CountDownLatch? = null
    @Volatile
    private var latestPartial: String = ""
    @Volatile
    private var finalResult: String? = null
    @Volatile
    private var recognitionError: Int? = null
    private val fallbackBuffer = mutableListOf<ByteArray>()

    override fun init(modelDir: File) {
        fallbackEngine?.init(modelDir)
        initialized.set(true)
    }

    override fun resetStream() {
        closePipes()
        latestPartial = ""
        finalResult = null
        recognitionError = null
        fallbackBuffer.clear()
        fallbackEngine?.resetStream()

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return

        val latch = CountDownLatch(1)
        resultLatch = latch
        val pipe = ParcelFileDescriptor.createPipe()
        readPipe = pipe[0]
        writePipe = pipe[1]
        pipeOut = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTagFor(language))
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, ProtocolConstants.SAMPLE_RATE_HZ)
        }

        mainHandler.post {
            try {
                recognizer?.destroy()
                val sr = createGoogleRecognizer()
                recognizer = sr
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}

                    override fun onError(error: Int) {
                        recognitionError = error
                        Log.w(TAG, "SpeechRecognizer error=$error lang=${languageTagFor(language)}")
                        latch.countDown()
                    }

                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        finalResult = matches?.firstOrNull()?.trim().orEmpty()
                        latch.countDown()
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = matches?.firstOrNull()?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            latestPartial = text
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
                sr.startListening(intent)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to start Google SpeechRecognizer: ${t.message}")
                recognitionError = -1
                latch.countDown()
            }
        }
    }

    override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): PocoSttUpdate? {
        val len = length.coerceIn(0, pcm16Le.size)
        if (len <= 0) return null

        if (fallbackEngine != null) {
            fallbackBuffer.add(pcm16Le.copyOf(len))
        }

        try {
            pipeOut?.write(pcm16Le, 0, len)
        } catch (t: Throwable) {
            Log.w(TAG, "Pipe write failed: ${t.message}")
        }

        val partial = latestPartial
        return if (partial.isNotEmpty()) PocoSttUpdate(partial, isEndpoint = false) else null
    }

    override fun finalizeUtterance(): String {
        closePipes()
        try {
            resultLatch?.await(RESULT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }

        val text = finalResult?.takeIf { it.isNotBlank() } ?: latestPartial.takeIf { it.isNotBlank() }
        if (!text.isNullOrBlank()) {
            return text
        }

        if (fallbackEngine != null && fallbackBuffer.isNotEmpty()) {
            Log.i(TAG, "Falling back to ${fallbackEngine.name} after Google STT error=$recognitionError")
            fallbackEngine.resetStream()
            for (chunk in fallbackBuffer) {
                fallbackEngine.acceptPcm16k(chunk, chunk.size)
            }
            return fallbackEngine.finalizeUtterance()
        }
        return ""
    }

    override fun release() {
        closePipes()
        mainHandler.post {
            try {
                recognizer?.destroy()
            } catch (_: Throwable) {
            }
            recognizer = null
        }
        fallbackEngine?.release()
    }

    private fun createGoogleRecognizer(): SpeechRecognizer {
        return try {
            SpeechRecognizer.createSpeechRecognizer(
                appContext,
                ComponentName(GOOGLE_TTS_PKG, GOOGLE_RECOGNITION_SERVICE)
            )
        } catch (_: Throwable) {
            SpeechRecognizer.createSpeechRecognizer(appContext)
        }
    }

    private fun closePipes() {
        try {
            pipeOut?.flush()
            pipeOut?.close()
        } catch (_: Throwable) {
        }
        pipeOut = null
        try {
            writePipe?.close()
        } catch (_: Throwable) {
        }
        writePipe = null
        try {
            readPipe?.close()
        } catch (_: Throwable) {
        }
        readPipe = null
    }

    companion object {
        private const val TAG = "GoogleSpeechStt"
        private const val GOOGLE_TTS_PKG = "com.google.android.tts"
        private const val GOOGLE_RECOGNITION_SERVICE =
            "com.google.android.apps.speech.tts.googletts.service.GoogleTTSRecognitionService"
        private const val RESULT_TIMEOUT_MS = 4_000L

        fun isSupported(context: Context): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                SpeechRecognizer.isRecognitionAvailable(context)

        fun languageTagFor(language: SpeechLanguage): String = when (language) {
            SpeechLanguage.TAMIL -> "ta-IN"
            SpeechLanguage.ENGLISH_IN -> "en-IN"
            SpeechLanguage.TANGLISH,
            SpeechLanguage.AUTO -> "ta-IN"
        }
    }
}
