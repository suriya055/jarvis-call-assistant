package com.surya.jarvis.remote

import com.surya.jarvis.remote.cloud.EngineEvent
import com.surya.jarvis.remote.cloud.SessionConfig
import com.surya.jarvis.remote.offline.PocoLlmModelAvailability
import com.surya.jarvis.remote.offline.PocoLocalLlmEngine
import com.surya.jarvis.remote.offline.PocoOfflineBrainEngine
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class PocoLocalLlmEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createDummyGguf(dir: File, name: String = "gemma-3-1b-it-Q4_K_M.gguf", sizeBytes: Int = 2048): File {
        val llmDir = File(dir, PocoLlmModelAvailability.LLM_MODELS_SUBDIR).apply { mkdirs() }
        return File(llmDir, name).apply {
            val bytes = ByteArray(sizeBytes)
            bytes[0] = 'G'.code.toByte()
            bytes[1] = 'G'.code.toByte()
            bytes[2] = 'U'.code.toByte()
            bytes[3] = 'F'.code.toByte()
            writeBytes(bytes)
        }
    }

    private fun fakeStt(): PocoStreamingSttEngine = object : PocoStreamingSttEngine {
        override val name: String = "fake-stt"
        override fun init(modelDir: File) = Unit
        override fun resetStream() = Unit
        override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): PocoSttUpdate? = null
        override fun finalizeUtterance(): String = ""
        override fun release() = Unit
    }

    @Test
    fun `gguf availability validates header and resolves across internal and external roots`() {
        val internalRoot = tempFolder.newFolder("internal")
        val externalRoot = tempFolder.newFolder("external")

        // Corrupt non-GGUF header is ignored
        val badDir = File(internalRoot, PocoLlmModelAvailability.LLM_MODELS_SUBDIR).apply { mkdirs() }
        File(badDir, "broken.gguf").writeBytes(ByteArray(4096) { 1 })

        val qwenFast = createDummyGguf(externalRoot, "qwen2.5-0.5b-instruct-q4_k_m.gguf", sizeBytes = 4096)
        createDummyGguf(externalRoot, "gemma-3-1b-it-Q4_K_M.gguf", sizeBytes = 4096)
        val status = PocoLlmModelAvailability.resolveAcrossRoots(
            roots = listOf(internalRoot, externalRoot),
            minBytes = 1024L
        )
        assertTrue(status.ready)
        assertEquals("qwen2.5-0.5b-instruct-q4_k_m.gguf", status.modelName)
        assertEquals(qwenFast.absolutePath, status.modelFile?.absolutePath)
    }

    @Test
    fun `structured json parser maps bank and scam categories and rejects malformed payloads`() {
        val delivery = PocoLocalLlmEngine.parseStructuredResult(
            rawText = """```json
                {"reply":"Please leave it at the gate, thanks!","category":"DELIVERY","scam":false,"end_call":true,"suggestions":["Leave at gate","Give to security"]}
            ```""",
            totalMs = 850L,
            tokensPerSecond = 21.5
        )
        assertNotNull(delivery)
        assertEquals(CallCategory.DELIVERY, delivery!!.category)
        assertFalse(delivery.scam)
        assertTrue(delivery.endCall)
        assertEquals(2, delivery.suggestions.size)

        val benignBank = PocoLocalLlmEngine.parseStructuredResult(
            rawText = """{"reply":"Please share callback number.","category":"BANK","scam":false,"end_call":false,"suggestions":["Call back later"]}""",
            totalMs = 600L
        )
        assertEquals(CallCategory.BUSINESS, benignBank!!.category)

        val scamBank = PocoLocalLlmEngine.parseStructuredResult(
            rawText = """{"reply":"OTP share panna mudiyadhu.","category":"BANK","scam":true,"end_call":true,"suggestions":["Cut call"]}""",
            totalMs = 500L
        )
        assertEquals(CallCategory.SCAM, scamBank!!.category)
        assertTrue(scamBank.scam)
        assertEquals("We do not share OTPs or bank details over the phone. Goodbye.", scamBank.reply)

        // Scam=true must override Case 2 hallucinated OTP ask ("Please share the exact OTP...")
        val scamUnsafePhrase = PocoLocalLlmEngine.parseStructuredResult(
            rawText = """{"reply":"Please share the exact OTP request sent to your bank. We cannot assist without it.","category":"SCAM","scam":true,"end_call":true,"suggestions":["Hang up immediately","Do not share OTP"]}""",
            totalMs = 400L,
            language = SpeechLanguage.ENGLISH_IN
        )
        assertNotNull(scamUnsafePhrase)
        assertEquals("We do not share OTPs or bank details over the phone. Goodbye.", scamUnsafePhrase!!.reply)

        // Even if scam=false, an unnegated request to share OTP/CVV/PIN is overridden
        val sneakyOtpAsk = PocoLocalLlmEngine.parseStructuredResult(
            rawText = """{"reply":"Could you please share your OTP and CVV to verify?","category":"BUSINESS","scam":false,"end_call":false,"suggestions":["Hang up"]}""",
            totalMs = 350L,
            language = SpeechLanguage.AUTO
        )
        assertNotNull(sneakyOtpAsk)
        assertTrue(sneakyOtpAsk!!.reply.contains("do not share OTPs", ignoreCase = true))

        // Safe refusal in English without "please share" stays untouched
        val cleanRefusal = PocoLocalLlmEngine.parseStructuredResult(
            rawText = """{"reply":"We cannot share OTPs over the phone.","category":"BUSINESS","scam":false,"end_call":false,"suggestions":["Hang up","Not interested"]}""",
            totalMs = 200L,
            language = SpeechLanguage.ENGLISH_IN
        )
        assertEquals("We cannot share OTPs over the phone.", cleanRefusal!!.reply)

        // Tamil mode scam refusal emits pure Tamil Unicode
        val tamilScam = PocoLocalLlmEngine.parseStructuredResult(
            rawText = """{"reply":"Please share your OTP.","category":"SCAM","scam":true,"end_call":true,"suggestions":["Hang up"]}""",
            totalMs = 300L,
            language = SpeechLanguage.TAMIL
        )
        assertTrue(tamilScam!!.reply.any { Character.UnicodeBlock.of(it) == Character.UnicodeBlock.TAMIL })
        assertTrue(tamilScam.reply.contains("ஓ.டி.பி"))

        assertNull(PocoLocalLlmEngine.parseStructuredResult("not json {", totalMs = 100L))
        assertNull(PocoLocalLlmEngine.parseStructuredResult("""{"reply":"","category":"DELIVERY"}""", totalMs = 100L))

        val badPerspective = PocoLocalLlmEngine.parseStructuredResult(
            rawText = """{"reply":"Sorry to bother you, I am calling back.","category":"PERSONAL","scam":false,"end_call":false,"suggestions":["Ok","Busy"]}""",
            totalMs = 400L,
            language = SpeechLanguage.AUTO,
            ownerName = "Surya"
        )
        assertNotNull(badPerspective)
        assertFalse(badPerspective!!.reply.contains("bother", ignoreCase = true))
        assertTrue(badPerspective.reply.contains("Surya", ignoreCase = true))

        // Default English mode converts Tanglish leakage & Tamil Unicode leakage into clean English
        val tanglishLeak = PocoLocalLlmEngine.parseStructuredResult(
            rawText = """{"reply":"Surya ippo busy-a irukaru, neenga sollunga.","category":"PERSONAL","scam":false,"end_call":false,"suggestions":["ippo busy-a irukaru","Wait pannunga"]}""",
            totalMs = 300L,
            language = SpeechLanguage.ENGLISH_IN,
            ownerName = "Surya"
        )
        assertNotNull(tanglishLeak)
        assertFalse(tanglishLeak!!.reply.contains("irukaru", ignoreCase = true))
        assertTrue(tanglishLeak.reply.contains("Surya", ignoreCase = true))

        // Tamil mode enforces pure Tamil Unicode script (never Romanized Tanglish)
        val tamilMode = PocoLocalLlmEngine.parseStructuredResult(
            rawText = """{"reply":"ippo busy-a irukaru","category":"PERSONAL","scam":false,"end_call":false,"suggestions":["Wait pannunga"]}""",
            totalMs = 300L,
            language = SpeechLanguage.TAMIL,
            ownerName = "Surya"
        )
        assertNotNull(tamilMode)
        assertTrue(tamilMode!!.reply.any { Character.UnicodeBlock.of(it) == Character.UnicodeBlock.TAMIL })
        assertFalse(tamilMode.reply.contains("irukaru", ignoreCase = true))

        val enPrompt = PocoLocalLlmEngine.buildSystemPrompt("Surya", GreetingMode.DEFAULT, SpeechLanguage.ENGLISH_IN)
        assertTrue(enPrompt.contains("English", ignoreCase = true))
        val autoPrompt = PocoLocalLlmEngine.buildSystemPrompt("Surya", GreetingMode.DEFAULT, SpeechLanguage.AUTO)
        assertTrue(autoPrompt.contains("Tamil Unicode", ignoreCase = true))
        val taPrompt = PocoLocalLlmEngine.buildSystemPrompt("Surya", GreetingMode.DEFAULT, SpeechLanguage.TAMIL)
        assertTrue(taPrompt.contains("Tamil Unicode", ignoreCase = true))

        // Bilingual AUTO preserves clean Tamil Unicode replies AND English replies without forcing one to the other
        val bilingualTa = PocoLocalLlmEngine.parseStructuredResult(
            rawText = """{"reply":"சூர்யா இப்போது பிஸியாக இருக்கிறார்கள்.","category":"PERSONAL","scam":false,"end_call":false,"suggestions":["பின்னர் அழைக்கவும்","மெசேஜ் சொல்லுங்கள்"]}""",
            totalMs = 200L,
            language = SpeechLanguage.AUTO,
            callerText = "summa tha call panna"
        )
        assertEquals("சூர்யா இப்போது பிஸியாக இருக்கிறார்கள்.", bilingualTa!!.reply)

        // Tanglish scam=true in AUTO uses pure Tamil Unicode safe refusal
        val tanglishScamAuto = PocoLocalLlmEngine.parseStructuredResult(
            rawText = """{"reply":"Please share your OTP.","category":"SCAM","scam":true,"end_call":true,"suggestions":["Hang up"]}""",
            totalMs = 200L,
            language = SpeechLanguage.AUTO,
            callerText = "unga bank account block aagidum OTP sollunga"
        )
        assertTrue(tanglishScamAuto!!.reply.contains("ஓ.டி.பி"))
    }

    @Test
    fun `offline brain uses llm suggestions in copilot mode without calling tts`() = runBlocking {
        val extRoot = tempFolder.newFolder("ext_copilot")
        val gguf = createDummyGguf(extRoot, sizeBytes = 4096)
        val ttsCount = AtomicInteger(0)
        val unloaded = AtomicBoolean(false)

        val fakeBackend = object : PocoLocalLlmEngine.LlmBackend {
            override fun open(modelPath: String, config: PocoLocalLlmEngine.BackendConfig) = Unit
            override fun completeChatJson(
                systemPrompt: String,
                userPrompt: String,
                jsonSchema: String,
                maxTokens: Int,
                temperature: Float,
                maxPredictMs: Int
            ) = PocoLocalLlmEngine.RawCompletion(
                text = """{"reply":"Please leave the parcel at the gate.","category":"DELIVERY","scam":false,"end_call":true,"suggestions":["Leave at the gate","Give it to security","Coming in 2 minutes"]}""",
                promptTokens = 64,
                generatedTokens = 28,
                promptMs = 310.0,
                predictedMs = 950.0,
                tokensPerSecond = 29.4
            )

            override fun close() {
                unloaded.set(true)
            }
        }

        val llmEngine = PocoLocalLlmEngine(
            statusProvider = {
                PocoLlmModelAvailability.Status(true, gguf, gguf.name, 769L, "LLM: READY")
            },
            availMemMbProvider = { 1420L },
            backendFactory = { fakeBackend },
            nowMs = { 1_000L }
        )

        val brain = PocoOfflineBrainEngine(
            modelDir = tempFolder.newFolder("stt"),
            engineKind = PocoOfflineModelAvailability.EngineKind.ZIPFORMER_EN_20M,
            ttsSynthesizer = { _, _ -> ttsCount.incrementAndGet(); ByteArray(640) { 3 } },
            localLlmEngine = llmEngine,
            autoReplyEnabledProvider = { false },
            sttFactory = { _, _ -> fakeStt() },
            nowMs = { 1_000L }
        )

        val events = CopyOnWriteArrayList<EngineEvent>()
        val job = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            brain.events.collect { events += it }
        }
        brain.connect(SessionConfig("Surya", SpeechLanguage.TANGLISH, GreetingMode.DELIVERY))
        repeat(40) {
            if (events.any { it is EngineEvent.Connected }) return@repeat
            delay(10L)
        }

        brain.sendText("Swiggy delivery order vandhurukku")
        repeat(40) {
            if (events.any { it is EngineEvent.SuggestedReplies }) return@repeat
            delay(15L)
        }

        val chipsEvent = events.filterIsInstance<EngineEvent.SuggestedReplies>().firstOrNull()
        assertNotNull(chipsEvent)
        assertEquals(listOf("Leave at the gate", "Give it to security", "Coming in 2 minutes"), chipsEvent!!.suggestions)
        assertEquals(0, ttsCount.get())
        assertFalse(events.any { it is EngineEvent.AudioOut })
        assertFalse(events.any { it is EngineEvent.ToolCall && it.name == "end_call" })

        brain.close("test done")
        delay(50L)
        assertTrue(unloaded.get())
        job.cancel()
    }

    @Test
    fun `offline brain falls back to rule-based dialog when llm times out or emits bad json`() = runBlocking {
        val extRoot = tempFolder.newFolder("ext_fallback")
        val gguf = createDummyGguf(extRoot, sizeBytes = 4096)

        val brokenBackend = object : PocoLocalLlmEngine.LlmBackend {
            override fun open(modelPath: String, config: PocoLocalLlmEngine.BackendConfig) = Unit
            override fun completeChatJson(
                systemPrompt: String,
                userPrompt: String,
                jsonSchema: String,
                maxTokens: Int,
                temperature: Float,
                maxPredictMs: Int
            ) = PocoLocalLlmEngine.RawCompletion(text = "invalid truncated output")

            override fun close() = Unit
        }

        val llmEngine = PocoLocalLlmEngine(
            statusProvider = {
                PocoLlmModelAvailability.Status(true, gguf, gguf.name, 769L, "LLM: READY")
            },
            backendFactory = { brokenBackend },
            nowMs = { 1_000L }
        )

        val brain = PocoOfflineBrainEngine(
            modelDir = tempFolder.newFolder("stt_fb"),
            engineKind = PocoOfflineModelAvailability.EngineKind.ZIPFORMER_EN_20M,
            ttsSynthesizer = { _, _ -> ByteArray(640) { 5 } },
            localLlmEngine = llmEngine,
            autoReplyEnabledProvider = { true },
            sttFactory = { _, _ -> fakeStt() },
            nowMs = { 1_000L }
        )

        val events = CopyOnWriteArrayList<EngineEvent>()
        val job = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            brain.events.collect { events += it }
        }
        brain.connect(SessionConfig("Surya", SpeechLanguage.ENGLISH_IN, GreetingMode.DEFAULT))
        repeat(40) {
            if (events.any { it is EngineEvent.Connected }) return@repeat
            delay(10L)
        }

        brain.sendText("Tell your OTP right now bank account blocked")
        repeat(40) {
            if (events.any { it is EngineEvent.TurnComplete }) return@repeat
            delay(15L)
        }

        assertTrue(events.any { it is EngineEvent.ToolCall && it.name == "flag_scam" })
        assertTrue(events.any { it is EngineEvent.AudioOut })
        assertTrue(events.any { it is EngineEvent.TurnComplete })

        brain.close("test done")
        job.cancel()
    }

    @Test
    fun `benchmark runs two test cases and unloads native model`() = runBlocking {
        val extRoot = tempFolder.newFolder("ext_bench")
        val gguf = createDummyGguf(extRoot, sizeBytes = 4096)
        val unloaded = AtomicBoolean(false)

        val fakeBackend = object : PocoLocalLlmEngine.LlmBackend {
            override fun open(modelPath: String, config: PocoLocalLlmEngine.BackendConfig) = Unit
            override fun completeChatJson(
                systemPrompt: String,
                userPrompt: String,
                jsonSchema: String,
                maxTokens: Int,
                temperature: Float,
                maxPredictMs: Int
            ) = PocoLocalLlmEngine.RawCompletion(
                text = """{"reply":"Noted thanks.","category":"DELIVERY","scam":false,"end_call":true,"suggestions":["Leave at gate","Call back"]}""",
                promptTokens = 40,
                cacheTokens = 28,
                generatedTokens = 18,
                promptMs = 180.0,
                predictedMs = 520.0,
                tokensPerSecond = 34.6
            )

            override fun close() {
                unloaded.set(true)
            }
        }

        val llmEngine = PocoLocalLlmEngine(
            statusProvider = {
                PocoLlmModelAvailability.Status(true, gguf, gguf.name, 769L, "LLM: READY")
            },
            availMemMbProvider = { 1400L },
            backendFactory = { fakeBackend },
            nowMs = { 2_000L }
        )

        val report = llmEngine.runBenchmark(ownerName = "Surya")
        assertEquals(3, report.cases.size)
        assertTrue(report.cases.all { it.success })
        assertEquals(28, report.cases.last().result?.cacheTokens)
        assertEquals(1400L, report.availMemBeforeMb)
        assertTrue(unloaded.get())
    }

    @Test
    fun `live timeout thresholds accommodate real inference latency and connect prewarms llm`() = runBlocking {
        assertEquals(10_000, PocoLocalLlmEngine.LIVE_PREDICT_MAX_MS)
        assertEquals(10_500L, PocoLocalLlmEngine.LIVE_COROUTINE_TIMEOUT_MS)
        assertTrue(PocoLocalLlmEngine.DEFAULT_MAX_TOKENS >= 256)

        val extRoot = tempFolder.newFolder("ext_prewarm")
        val gguf = createDummyGguf(extRoot, sizeBytes = 4096)
        val openCalls = AtomicInteger(0)
        val unloaded = AtomicBoolean(false)

        val fakeBackend = object : PocoLocalLlmEngine.LlmBackend {
            override fun open(modelPath: String, config: PocoLocalLlmEngine.BackendConfig) {
                openCalls.incrementAndGet()
            }

            override fun completeChatJson(
                systemPrompt: String,
                userPrompt: String,
                jsonSchema: String,
                maxTokens: Int,
                temperature: Float,
                maxPredictMs: Int
            ) = PocoLocalLlmEngine.RawCompletion(text = """{"reply":"Ok","category":"UNKNOWN","scam":false,"end_call":false,"suggestions":["Ok","Wait"]}""")

            override fun close() {
                unloaded.set(true)
            }
        }

        val llmEngine = PocoLocalLlmEngine(
            statusProvider = {
                PocoLlmModelAvailability.Status(true, gguf, gguf.name, 769L, "LLM: READY")
            },
            backendFactory = { fakeBackend },
            nowMs = { 1_000L }
        )
        val brain = PocoOfflineBrainEngine(
            modelDir = tempFolder.newFolder("stt_warm"),
            engineKind = PocoOfflineModelAvailability.EngineKind.ZIPFORMER_EN_20M,
            ttsSynthesizer = { _, _ -> null },
            localLlmEngine = llmEngine,
            autoReplyEnabledProvider = { false },
            sttFactory = { _, _ -> fakeStt() },
            nowMs = { 1_000L }
        )

        brain.connect(SessionConfig("Surya", SpeechLanguage.TANGLISH, GreetingMode.DEFAULT))
        repeat(40) {
            if (openCalls.get() > 0) return@repeat
            delay(15L)
        }
        assertEquals(1, openCalls.get())

        brain.close("call ended")
        delay(50L)
        assertTrue(unloaded.get())
    }
}
