package com.surya.jarvis.ui

import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import com.surya.jarvis.audio.WavCodec
import com.surya.jarvis.call.PromptKind
import com.surya.jarvis.call.ScreeningPolicy
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.offline.SherpaOnnxSttEngine
import com.surya.jarvis.offline.SttBenchmarkRunner
import com.surya.jarvis.offline.SttFixture
import java.io.File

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
    }
}
