package com.surya.jarvis.remote

import com.surya.jarvis.remote.cloud.EngineEvent
import com.surya.jarvis.remote.cloud.SessionConfig
import com.surya.jarvis.remote.offline.PocoDebugWavWriter
import com.surya.jarvis.remote.offline.PocoEnergyVad
import com.surya.jarvis.remote.offline.PocoOfflineBrainEngine
import com.surya.jarvis.remote.offline.PocoOfflineDialogManager
import com.surya.jarvis.remote.offline.PocoOfflineModelAvailability
import com.surya.jarvis.remote.offline.PocoSttUpdate
import com.surya.jarvis.remote.offline.PocoStreamingSttEngine
import com.surya.jarvis.shared.model.CallCategory
import com.surya.jarvis.shared.model.GreetingMode
import com.surya.jarvis.shared.model.SpeechLanguage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

class PocoOfflineDialogManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `offline dialog classifies delivery and generates pure tamil unicode for tanglish caller`() {
        val dm = PocoOfflineDialogManager(
            ownerName = "Surya",
            mode = GreetingMode.DELIVERY,
            configuredLanguage = SpeechLanguage.TANGLISH
        )
        val decision = dm.onTranscript("Sir Swiggy delivery parcel vandhurukku", isFinal = true, nowMs = 1_000L)
        assertTrue(decision is PocoOfflineDialogManager.Decision.ReplyAndEnd)
        val end = decision as PocoOfflineDialogManager.Decision.ReplyAndEnd
        assertEquals(CallCategory.DELIVERY, end.category)
        assertTrue(end.replyText.any { Character.UnicodeBlock.of(it) == Character.UnicodeBlock.TAMIL })
        assertTrue(end.replyText.contains("பார்சலை") || end.replyText.contains("கேட்"))
    }

    @Test
    fun `offline dialog flags otp scam request immediately`() {
        val dm = PocoOfflineDialogManager(
            ownerName = "Surya",
            mode = GreetingMode.DEFAULT,
            configuredLanguage = SpeechLanguage.ENGLISH_IN
        )
        val decision = dm.onTranscript("Please tell your OTP immediately your bank account is blocked", isFinal = true, nowMs = 2_000L)
        assertTrue(decision is PocoOfflineDialogManager.Decision.ReplyAndEnd)
        val end = decision as PocoOfflineDialogManager.Decision.ReplyAndEnd
        assertTrue(end.isScam)
        assertEquals(CallCategory.SCAM, end.category)
    }

    @Test
    fun `offline brain engine emits transcript classify tool and tts audio`() = runBlocking {
        val modelDir = tempFolder.newFolder("dummy_model")
        val fakeStt = object : PocoStreamingSttEngine {
            override val name: String = "fake-stt"
            override fun init(modelDir: File) = Unit
            override fun resetStream() = Unit
            override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): PocoSttUpdate? = null
            override fun finalizeUtterance(): String = ""
            override fun release() = Unit
        }
        val engine = PocoOfflineBrainEngine(
            modelDir = modelDir,
            engineKind = PocoOfflineModelAvailability.EngineKind.ZIPFORMER_EN_20M,
            ttsSynthesizer = { _, _ -> ByteArray(1_280) { 9 } },
            sttFactory = { _, _ -> fakeStt },
            nowMs = { 1_000L }
        )

        val collected = CopyOnWriteArrayList<EngineEvent>()
        val job = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            engine.events.collect { collected += it }
        }

        engine.connect(
            SessionConfig(
                ownerName = "Surya",
                language = SpeechLanguage.ENGLISH_IN,
                greetingMode = GreetingMode.DELIVERY
            )
        )
        repeat(40) {
            if (collected.any { it is EngineEvent.Connected }) return@repeat
            delay(15L)
        }
        engine.sendText("Hi this is Amazon courier calling for delivery")
        repeat(40) {
            if (collected.any { it is EngineEvent.TurnComplete }) return@repeat
            delay(15L)
        }

        assertTrue(collected.any { it is EngineEvent.Connected })
        assertTrue(collected.any { it is EngineEvent.CallerTranscript && it.isFinal })
        assertTrue(collected.any { it is EngineEvent.ToolCall && it.name == "classify_call" })
        assertTrue(collected.any { it is EngineEvent.AudioOut })
        assertTrue(collected.any { it is EngineEvent.TurnComplete })

        engine.close("test done")
        job.cancel()
    }

    @Test
    fun `blank whisper noise tokens are ignored without triggering speak slowly reply`() = runBlocking {
        val modelDir = tempFolder.newFolder("dummy_noise_model")
        val fakeStt = object : PocoStreamingSttEngine {
            override val name: String = "fake-stt"
            override fun init(modelDir: File) = Unit
            override fun resetStream() = Unit
            override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): PocoSttUpdate? = null
            override fun finalizeUtterance(): String = ""
            override fun release() = Unit
        }
        val engine = PocoOfflineBrainEngine(
            modelDir = modelDir,
            engineKind = PocoOfflineModelAvailability.EngineKind.ZIPFORMER_EN_20M,
            ttsSynthesizer = { _, _ -> ByteArray(640) { 1 } },
            sttFactory = { _, _ -> fakeStt },
            nowMs = { 1_000L }
        )

        val collected = CopyOnWriteArrayList<EngineEvent>()
        val job = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            engine.events.collect { collected += it }
        }

        engine.connect(SessionConfig("Surya", SpeechLanguage.TANGLISH, GreetingMode.DEFAULT))
        repeat(40) {
            if (collected.any { it is EngineEvent.Connected }) return@repeat
            delay(15L)
        }

        engine.sendText("[BLANK_AUDIO]")
        engine.sendText("(music)")
        engine.sendText("Thank you for watching.")
        delay(80L)

        assertTrue(collected.none { it is EngineEvent.CallerTranscript })
        assertTrue(collected.none { it is EngineEvent.JarvisTranscript })
        assertTrue(collected.none { it is EngineEvent.AudioOut })

        engine.close("test done")
        job.cancel()
    }

    @Test
    fun `simple greeting prompts in pure tamil unicode or crisp english instead of speak slowly`() {
        val dmTa = PocoOfflineDialogManager(
            ownerName = "Surya",
            mode = GreetingMode.DEFAULT,
            configuredLanguage = SpeechLanguage.TAMIL
        )
        val decisionTa = dmTa.onTranscript("Vanakkam", isFinal = true, nowMs = 2_000L)
        assertTrue(decisionTa is PocoOfflineDialogManager.Decision.PromptAndContinue)
        val promptTa = decisionTa as PocoOfflineDialogManager.Decision.PromptAndContinue
        assertTrue(!promptTa.replyText.contains("slow", ignoreCase = true))
        assertTrue(promptTa.replyText.any { Character.UnicodeBlock.of(it) == Character.UnicodeBlock.TAMIL })

        // Tanglish caller with Default (Auto) replies in pure Tamil Unicode (never Romanized Tanglish)
        val dmAutoTa = PocoOfflineDialogManager(
            ownerName = "Surya",
            mode = GreetingMode.DEFAULT,
            configuredLanguage = SpeechLanguage.AUTO
        )
        val decisionAutoTa = dmAutoTa.onTranscript("Summa tha call panna", isFinal = true, nowMs = 3_000L)
        assertTrue(decisionAutoTa is PocoOfflineDialogManager.Decision.ReplyAndEnd || decisionAutoTa is PocoOfflineDialogManager.Decision.PromptAndContinue)
        val autoTaReply = when (decisionAutoTa) {
            is PocoOfflineDialogManager.Decision.ReplyAndEnd -> decisionAutoTa.replyText
            is PocoOfflineDialogManager.Decision.PromptAndContinue -> decisionAutoTa.replyText
            else -> ""
        }
        assertTrue(!autoTaReply.contains("irukanga", ignoreCase = true))
        assertTrue(autoTaReply.any { Character.UnicodeBlock.of(it) == Character.UnicodeBlock.TAMIL })

        // English caller with Default (Auto) replies in fluent English
        val dmAutoEn = PocoOfflineDialogManager(
            ownerName = "Surya",
            mode = GreetingMode.DEFAULT,
            configuredLanguage = SpeechLanguage.AUTO
        )
        val decisionAutoEn = dmAutoEn.onTranscript("Hello I have a question", isFinal = true, nowMs = 3_000L)
        assertTrue(decisionAutoEn is PocoOfflineDialogManager.Decision.PromptAndContinue)
        val autoEnReply = (decisionAutoEn as PocoOfflineDialogManager.Decision.PromptAndContinue).replyText
        assertTrue(autoEnReply.contains("Surya", ignoreCase = true))
    }

    @Test
    fun `whisper language mapping, vad pre-roll, and debug wav rolling buffer work cleanly`() {
        assertEquals("en", PocoOfflineModelAvailability.whisperLanguageFor(SpeechLanguage.ENGLISH_IN))
        assertEquals("", PocoOfflineModelAvailability.whisperLanguageFor(SpeechLanguage.TAMIL))
        assertEquals("", PocoOfflineModelAvailability.whisperLanguageFor(SpeechLanguage.AUTO))
        assertEquals("", PocoOfflineModelAvailability.whisperLanguageFor(SpeechLanguage.TANGLISH))

        // VAD pre-roll retains audio immediately preceding speech onset
        val vad = PocoEnergyVad(endSilenceMs = 400L)
        val quietFrame = ByteArray(640) { 1 }
        repeat(4) { vad.processFrame(quietFrame) }
        val loudFrame = ByteArray(640).apply {
            for (i in indices step 2) {
                this[i] = 0
                this[i + 1] = 30
            }
        }
        var utt: ByteArray? = null
        repeat(20) { vad.processFrame(loudFrame) }
        repeat(25) {
            val d = vad.processFrame(quietFrame)
            if (d.event == PocoEnergyVad.Event.UTTERANCE_COMPLETE) {
                utt = d.utterancePcm
            }
        }
        assertTrue((utt?.size ?: 0) > 20 * 640) // includes pre-roll + hangover

        // Debug WAV writer retains only the last 3 utterances
        val debugDir = tempFolder.newFolder("debug_stt_test")
        var wall = 1_000L
        val writer = PocoDebugWavWriter(debugDir, maxFilesToKeep = 3) { wall++ }
        repeat(5) {
            val saved = writer.saveUtterance(ByteArray(3_200) { it.toByte() })
            assertTrue(saved.fileName.endsWith(".wav"))
            assertEquals(100L, saved.durationMs)
        }
        val kept = debugDir.listFiles { f -> f.name.endsWith(".wav") }?.toList().orEmpty()
        assertEquals(3, kept.size)
        assertTrue(kept.all { it.length() == 44L + 3_200L })
    }
}
