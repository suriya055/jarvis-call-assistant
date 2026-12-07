package com.surya.jarvis.ui

import android.app.ActivityManager
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import com.surya.jarvis.audio.AudioConfig
import com.surya.jarvis.audio.WavCodec
import com.surya.jarvis.call.PromptKind
import com.surya.jarvis.call.ScreeningPolicy
import com.surya.jarvis.cloud.EngineEvent
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.SessionConfig
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.offline.OfflineSpeechEngine
import com.surya.jarvis.offline.SherpaOnnxSttEngine
import com.surya.jarvis.offline.SherpaWhisperSttEngine
import com.surya.jarvis.offline.SttBenchmarkRunner
import com.surya.jarvis.offline.SttFixture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Lockscreen-friendly host so Audio Lab can be opened directly from CallActivity during a live call.
 */
class AudioLabActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)

        val containerId = View.generateViewId()
        setContentView(FrameLayout(this).apply { id = containerId })

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(containerId, AudioLabFragment())
                .commit()
        }

        if (intent?.getBooleanExtra(EXTRA_RUN_STT_BENCHMARK, false) == true) {
            Thread({ runSttBenchmark() }, "JarvisSttBench").start()
        } else if (intent?.getBooleanExtra(EXTRA_RUN_WHISPER_LENGTH_BENCH, false) == true) {
            Thread({ runWhisperLengthBenchmark() }, "JarvisWhisperLenBench").start()
        } else if (intent?.getBooleanExtra(EXTRA_RUN_OFFLINE_ENGINE_BENCH, false) == true) {
            Thread({ runOfflineEngineTurnBench() }, "JarvisOfflineBench").start()
        }
    }

    private fun runOfflineEngineTurnBench() = runBlocking {
        val engine = OfflineSpeechEngine(applicationContext)
        val collectorScope = CoroutineScope(Dispatchers.IO)
        var firstAudioAtMs = -1L
        var vadEndAtMs = -1L
        var lastCallerText = ""
        var lastTool = ""
        var audioBytesOut = 0

        val turnDone = kotlinx.coroutines.CompletableDeferred<Unit>()
        val job: Job = collectorScope.launch {
            engine.events.collect { ev ->
                when (ev) {
                    is EngineEvent.CallerTranscript -> if (ev.isFinal) lastCallerText = ev.text
                    is EngineEvent.ToolCall -> lastTool = "${ev.name}(${ev.args.optString("reason")})"
                    is EngineEvent.AudioOut -> {
                        if (firstAudioAtMs < 0L) firstAudioAtMs = SystemClock.elapsedRealtime()
                        audioBytesOut += ev.pcm16k.size
                    }
                    EngineEvent.TurnComplete -> turnDone.complete(Unit)
                    else -> Unit
                }
            }
        }

        try {
            val memAvailBeforeKb = readMemAvailableKb()
            val pssBeforeKb = readProcessPssKb()
            val initStart = SystemClock.elapsedRealtime()
            engine.connect(
                SessionConfig(
                    apiKey = "",
                    modelId = "",
                    ownerName = "Surya",
                    language = SpeechLanguage.ENGLISH_IN,
                    greetingMode = GreetingMode.DELIVERY
                )
            )
            withTimeout(15_000L) { engine.events.first { it == EngineEvent.Connected } }
            val initMs = SystemClock.elapsedRealtime() - initStart
            val memAvailAfterLoadKb = readMemAvailableKb()
            val pssAfterLoadKb = readProcessPssKb()

            val samples = WavCodec.loadAssetWav16kMono(
                this@AudioLabActivity,
                ScreeningPolicy.assetPath(PromptKind.GREETING, GreetingMode.DELIVERY, SpeechLanguage.ENGLISH_IN)
            ) ?: ShortArray(0)
            val pcm = ByteArray(samples.size * 2)
            ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)

            var offset = 0
            while (offset < pcm.size) {
                val len = minOf(AudioConfig.FRAME_BYTES_16K_MONO, pcm.size - offset)
                engine.sendAudioAndReport(pcm.copyOfRange(offset, offset + len), len)
                offset += len
            }
            vadEndAtMs = SystemClock.elapsedRealtime()
            engine.onCallerUtteranceForwarded()
            withTimeout(20_000L) { turnDone.await() }
            val turnLatencyMs = (firstAudioAtMs - vadEndAtMs).coerceAtLeast(0L)
            val memAvailAfterTurnKb = readMemAvailableKb()
            val pssAfterTurnKb = readProcessPssKb()
            engine.close("Benchmark unload check")
            val memAvailAfterUnloadKb = readMemAvailableKb()
            val pssAfterUnloadKb = readProcessPssKb()
            Log.i(
                TAG,
                "OFFLINE_ENGINE_BENCH initMs=$initMs turnLatencyMs=$turnLatencyMs " +
                    "memAvailBeforeKb=$memAvailBeforeKb memAvailAfterLoadKb=$memAvailAfterLoadKb " +
                    "memAvailAfterTurnKb=$memAvailAfterTurnKb memAvailAfterUnloadKb=$memAvailAfterUnloadKb " +
                    "pssBeforeKb=$pssBeforeKb pssAfterLoadKb=$pssAfterLoadKb " +
                    "pssAfterTurnKb=$pssAfterTurnKb pssAfterUnloadKb=$pssAfterUnloadKb " +
                    "callerText=\"$lastCallerText\" tool=$lastTool audioBytesOut=$audioBytesOut " +
                    "summary=\"${engine.latestSummaryText}\""
            )
        } catch (t: Throwable) {
            Log.e(TAG, "OFFLINE_ENGINE_BENCH failed", t)
        } finally {
            job.cancel()
            engine.close("Benchmark complete")
        }
    }

    private fun runWhisperLengthBenchmark() {
        val baseDir = File(filesDir, "stt_models")
        val whisperDir = File(baseDir, "jarvis-whisper-tiny")
        val speechSource = File(File(baseDir, "test_wavs"), "1.wav")
            .takeIf { it.exists() }
            ?.let { WavCodec.readWavAs16kMono(it) }
            ?: WavCodec.loadAssetWav16kMono(
                this@AudioLabActivity,
                ScreeningPolicy.assetPath(PromptKind.GREETING, GreetingMode.DEFAULT, SpeechLanguage.ENGLISH_IN)
            )
            ?: ShortArray(0)

        if (speechSource.isEmpty()) {
            Log.e(TAG, "WHISPER_LEN_BENCH no source WAV samples available")
            return
        }

        val fixtures = listOf(2, 5, 10).map { sec ->
            SttFixture(
                label = "len_${sec}s",
                samples16k = sliceOrTileSamples(speechSource, AudioConfig.SAMPLE_RATE_HZ * sec),
                referenceText = ""
            )
        }

        val engines = listOf(
            SherpaWhisperSttEngine(numThreads = 4, language = "en"),
            SherpaWhisperSttEngine(numThreads = 8, language = "en")
        )
        Log.i(TAG, "WHISPER_LEN_BENCH starting threads=4,8 lengths=2s,5s,10s")
        for (engine in engines) {
            try {
                val report = SttBenchmarkRunner.run(engine, whisperDir, fixtures)
                Log.i(
                    TAG,
                    "WHISPER_LEN_BENCH engine=${report.engineName} initMs=${report.initMs} " +
                        "pssBeforeKb=${report.pssBeforeKb} pssAfterLoadKb=${report.pssAfterLoadKb} " +
                        "pssPeakKb=${report.pssPeakKb} avgRtf=${"%.3f".format(report.avgRtf)} " +
                        "avgFinalizeMs=${report.avgFinalizeMs}"
                )
                report.samples.forEach { sample ->
                    Log.i(
                        TAG,
                        "WHISPER_LEN_SAMPLE engine=${report.engineName} label=${sample.label} " +
                            "audioMs=${sample.audioDurationMs} decodeMs=${sample.decodeMs} " +
                            "finalizeMs=${sample.finalizeMs} rtf=${"%.3f".format(sample.rtf)} " +
                            "transcript=\"${sample.transcript}\""
                    )
                }
            } catch (t: Throwable) {
                Log.e(TAG, "WHISPER_LEN_BENCH failed for ${engine.name}", t)
            }
        }
        Log.i(TAG, "WHISPER_LEN_BENCH complete")
    }

    private fun sliceOrTileSamples(source: ShortArray, targetSamples: Int): ShortArray {
        if (source.isEmpty() || targetSamples <= 0) return ShortArray(0)
        if (source.size >= targetSamples) return source.copyOf(targetSamples)
        return ShortArray(targetSamples) { i -> source[i % source.size] }
    }

    private fun readProcessPssKb(): Int {
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        return info.totalPss
    }

    private fun readMemAvailableKb(): Long {
        return try {
            File("/proc/meminfo").useLines { lines ->
                val line = lines.firstOrNull { it.startsWith("MemAvailable:") } ?: return -1L
                Regex("""\d+""").find(line)?.value?.toLongOrNull() ?: -1L
            }
        } catch (_: Throwable) {
            val am = getSystemService(ACTIVITY_SERVICE) as? ActivityManager ?: return -1L
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            mi.availMem / 1024L
        }
    }

    private fun runSttBenchmark() {
        val baseDir = File(filesDir, "stt_models")
        val wavDir = File(baseDir, "test_wavs")
        val fixtures = buildList {
            File(wavDir, "0.wav").takeIf { it.exists() }?.let { file ->
                add(
                    SttFixture(
                        label = "test_0",
                        samples16k = WavCodec.readWavAs16kMono(file),
                        referenceText = "AFTER EARLY NIGHTFALL THE YELLOW LAMPS WOULD LIGHT UP HERE AND THERE THE SQUALID QUARTER OF THE BROTHELS"
                    )
                )
            }
            File(wavDir, "1.wav").takeIf { it.exists() }?.let { file ->
                add(
                    SttFixture(
                        label = "test_1",
                        samples16k = WavCodec.readWavAs16kMono(file),
                        referenceText = "GOD AS A DIRECT CONSEQUENCE OF THE SIN WHICH MAN THUS PUNISHED HAD GIVEN HER A LOVELY CHILD WHOSE PLACE WAS ON THAT SAME DISHONOURED BOSOM TO CONNECT HER PARENT FOR EVER WITH THE RACE AND DESCENT OF MORTALS AND TO BE FINALLY A BLESSED SOUL IN HEAVEN"
                    )
                )
            }
            WavCodec.loadAssetWav16kMono(
                this@AudioLabActivity,
                ScreeningPolicy.assetPath(PromptKind.GREETING, GreetingMode.DEFAULT, SpeechLanguage.ENGLISH_IN)
            )?.let { samples ->
                add(
                    SttFixture(
                        label = "greeting_default_en",
                        samples16k = samples,
                        referenceText = ScreeningPolicy.greetingText(GreetingMode.DEFAULT, SpeechLanguage.ENGLISH_IN)
                    )
                )
            }
            WavCodec.loadAssetWav16kMono(
                this@AudioLabActivity,
                ScreeningPolicy.assetPath(PromptKind.GREETING, GreetingMode.DELIVERY, SpeechLanguage.ENGLISH_IN)
            )?.let { samples ->
                add(
                    SttFixture(
                        label = "greeting_delivery_en",
                        samples16k = samples,
                        referenceText = ScreeningPolicy.greetingText(GreetingMode.DELIVERY, SpeechLanguage.ENGLISH_IN)
                    )
                )
            }
            WavCodec.loadAssetWav16kMono(
                this@AudioLabActivity,
                ScreeningPolicy.assetPath(PromptKind.SCAM_REFUSAL, GreetingMode.DEFAULT, SpeechLanguage.ENGLISH_IN)
            )?.let { samples ->
                add(
                    SttFixture(
                        label = "scam_refusal_en",
                        samples16k = samples,
                        referenceText = "I cannot help with this request, and I am ending this call now. Goodbye."
                    )
                )
            }
            WavCodec.loadAssetWav16kMono(
                this@AudioLabActivity,
                ScreeningPolicy.assetPath(PromptKind.GOODBYE, GreetingMode.DEFAULT, SpeechLanguage.ENGLISH_IN)
            )?.let { samples ->
                add(
                    SttFixture(
                        label = "goodbye_en",
                        samples16k = samples,
                        referenceText = "Got it, thank you. I will pass that along right away. Goodbye."
                    )
                )
            }
        }

        val runs = listOf(
            SherpaWhisperSttEngine(numThreads = 2, language = "") to File(baseDir, "jarvis-whisper-tiny"),
            SherpaWhisperSttEngine(numThreads = 2, language = "en") to File(baseDir, "jarvis-whisper-tiny"),
            SherpaOnnxSttEngine(numThreads = 2) to File(baseDir, "sherpa-zipformer-en-20m")
        )

        Log.i(TAG, "STT_BENCHMARK starting fixtures=${fixtures.size}")
        for ((engine, dir) in runs) {
            try {
                val report = SttBenchmarkRunner.run(engine, dir, fixtures)
                Log.i(
                    TAG,
                    "STT_BENCHMARK engine=${report.engineName} initMs=${report.initMs} " +
                        "pssBeforeKb=${report.pssBeforeKb} pssAfterLoadKb=${report.pssAfterLoadKb} " +
                        "pssPeakKb=${report.pssPeakKb} avgRtf=${"%.3f".format(report.avgRtf)} " +
                        "avgFinalizeMs=${report.avgFinalizeMs} avgWer=${"%.3f".format(report.avgWer)}"
                )
                report.samples.forEach { sample ->
                    Log.i(
                        TAG,
                        "STT_BENCHMARK_SAMPLE engine=${report.engineName} label=${sample.label} " +
                            "audioMs=${sample.audioDurationMs} decodeMs=${sample.decodeMs} " +
                            "finalizeMs=${sample.finalizeMs} firstPartialAudioMs=${sample.firstPartialAudioMs ?: -1} " +
                            "rtf=${"%.3f".format(sample.rtf)} wer=${"%.3f".format(sample.wer)} " +
                            "transcript=\"${sample.transcript}\""
                    )
                }
            } catch (t: Throwable) {
                Log.e(TAG, "STT_BENCHMARK failed for ${engine.name}", t)
            }
        }
        Log.i(TAG, "STT_BENCHMARK complete")
    }

    companion object {
        private const val TAG = "JarvisSttBench"
        const val EXTRA_RUN_STT_BENCHMARK = "run_stt_benchmark"
        const val EXTRA_RUN_WHISPER_LENGTH_BENCH = "run_whisper_length_bench"
        const val EXTRA_RUN_OFFLINE_ENGINE_BENCH = "run_offline_engine_bench"
    }
}
