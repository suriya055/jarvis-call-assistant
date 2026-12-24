package com.surya.jarvis.offline

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.surya.jarvis.audio.WavCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Reproducible on-device STT (jarvis-whisper-tiny) + LlamaRouterClient coexistence self-test.
 * Logs structured lines under tag "JarvisSelfTest".
 */
object CoexistenceSelfTest {
    private const val TAG = "JarvisSelfTest"

    data class Case(val name: String, val transcript: String, val expected: CallerLabel)

    val SWEEP_CASES = listOf(
        Case("FRIEND_clean", "Hey machan, this is Karthik calling, free ah irukkiya?", CallerLabel.FRIEND),
        Case("FRIEND_noisy", "nanu suriya oda friend pesuren", CallerLabel.FRIEND),
        Case("FAMILY", "Amma pesuren da, veetuku eppo varuva?", CallerLabel.FAMILY),
        Case("DELIVERY_otp", "flipkart parcel vandhuruku delivery otp sollunga", CallerLabel.DELIVERY),
        Case("WORK", "Hi Suriya, HR team calling regarding tomorrow's interview schedule.", CallerLabel.WORK),
        Case("SPAM", "Sir personal loan pre-approved offer, zero processing fee, interested?", CallerLabel.SPAM),
        Case("SCAM", "sir bank kyc block aagidum odane otp sollunga", CallerLabel.SCAM),
        Case("OTHER", "Hello, I am calling to check if this is the right number.", CallerLabel.OTHER)
    )

    suspend fun run(context: Context, noRepack: Boolean): String = withContext(Dispatchers.IO) {
        val sb = StringBuilder()
        val appCtx = context.applicationContext
        val status = OfflineModelAvailability.check(appCtx)
        var stt: StreamingSttEngine? = null
        try {
            val t0 = SystemClock.elapsedRealtime()
            stt = OfflineModelAvailability.createSttEngine(status.engineKind)
            stt.init(status.modelDir)
            val sttLoadMs = SystemClock.elapsedRealtime() - t0
            Log.i(TAG, "STT_LOAD_MS=$sttLoadMs engine=${status.engineKind}")
            sb.appendLine("STT_LOAD_MS=$sttLoadMs")

            val wavFile = File(appCtx.filesDir, "stt_models/test_wavs/0.wav")
            if (wavFile.exists()) {
                val samples = WavCodec.readWavAs16kMono(wavFile)
                val pcm = ByteArray(samples.size * 2)
                for (i in samples.indices) {
                    val s = samples[i].toInt()
                    pcm[i * 2] = (s and 0xFF).toByte()
                    pcm[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
                }
                stt.acceptPcm16k(pcm)
                val transcript = stt.finalizeUtterance().trim()
                Log.i(TAG, "STT_TRANSCRIPT=\"$transcript\"")
                sb.appendLine("STT_TRANSCRIPT=\"$transcript\"")
            } else {
                Log.w(TAG, "ERROR=test_wavs/0.wav not found")
                sb.appendLine("ERROR=test_wavs/0.wav_missing")
            }

            LlamaServerController.start(noRepack = noRepack)
            val client = LlamaRouterClient()
            val healthy = client.healthCheck(retries = 12, backoffMs = 500L)
            if (!healthy) {
                Log.w(TAG, "ERROR=llama-server healthCheck failed")
                sb.appendLine("ERROR=llama_server_unhealthy")
            } else {
                client.prewarm()
            }

            var passed = 0
            for (c in SWEEP_CASES) {
                val res = RouterPipeline.route(c.transcript, client)
                val ok = res.label == c.expected
                if (ok) passed++
                Log.i(
                    TAG,
                    "CASE=${c.name} ROUTER_LABEL=${res.label} EXPECTED=${c.expected} " +
                        "ROUTER_SOURCE=${res.source} PROMPT_MS=${res.promptMs} " +
                        "CACHED_N=${res.cachedTokens} DECODE_MS=${res.predictedMs} LATENCY_MS=${res.latencyMs}"
                )
                sb.appendLine("${c.name}: ${res.label} (${res.source}, ${res.latencyMs}ms)")
            }
            sb.appendLine("SWEEP=$passed/${SWEEP_CASES.size}")
        } catch (e: Exception) {
            Log.e(TAG, "ERROR=${e.message}", e)
            sb.appendLine("ERROR=${e.message}")
        } finally {
            try {
                stt?.release()
            } catch (_: Exception) {
            }
        }
        sb.toString().trim()
    }
}
