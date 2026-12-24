package com.surya.jarvis.remote.offline

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.surya.jarvis.shared.model.CallCategory
import com.surya.jarvis.shared.model.GreetingMode
import com.surya.jarvis.shared.model.SpeechLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.ladenthin.llama.LlamaModel
import net.ladenthin.llama.args.LoadMode
import net.ladenthin.llama.args.ReasoningFormat
import net.ladenthin.llama.parameters.ChatRequest
import net.ladenthin.llama.parameters.ModelParameters
import org.json.JSONObject
import java.io.File

/**
 * Local on-device llama.cpp runner (`net.ladenthin:llama-android:6.0.0`, arm64-v8a) for POCO M8 5G.
 * Lazily loads (or pre-warms on CALL_START) GGUF via MMAP (mlock disabled) with `n_ctx=1024`,
 * `n_predict=64`, `threads=4`, pinned slot `0` prompt KV caching, structured JSON replies, and
 * automatic unload when idle/closed.
 */
class PocoLocalLlmEngine(
    private val statusProvider: () -> PocoLlmModelAvailability.Status,
    private val availMemMbProvider: () -> Long? = { null },
    private val backendFactory: () -> LlmBackend = { LlamaAndroidBackend() },
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val allCandidatesProvider: () -> List<PocoLlmModelAvailability.Status> = { listOf(statusProvider()) }
) {

    constructor(context: Context) : this(
        statusProvider = { PocoLlmModelAvailability.check(context) },
        availMemMbProvider = { readAvailableMemoryMb(context) },
        allCandidatesProvider = { PocoLlmModelAvailability.listAllCandidates(context) }
    )

    data class BackendConfig(
        val ctxSize: Int = DEFAULT_CTX_SIZE,
        val threads: Int = DEFAULT_THREADS,
        val maxTokens: Int = DEFAULT_MAX_TOKENS,
        val temperature: Float = DEFAULT_TEMPERATURE
    )

    data class RawCompletion(
        val text: String,
        val promptTokens: Long = 0L,
        val cacheTokens: Int = 0,
        val generatedTokens: Long = 0L,
        val promptMs: Double = 0.0,
        val predictedMs: Double = 0.0,
        val tokensPerSecond: Double = 0.0
    )

    interface LlmBackend {
        fun open(modelPath: String, config: BackendConfig)
        fun completeChatJson(
            systemPrompt: String,
            userPrompt: String,
            jsonSchema: String,
            maxTokens: Int,
            temperature: Float,
            maxPredictMs: Int
        ): RawCompletion
        fun close()
    }

    class LlamaAndroidBackend : LlmBackend {
        @Volatile
        private var model: LlamaModel? = null

        override fun open(modelPath: String, config: BackendConfig) {
            close()
            val params = ModelParameters()
                .setModel(modelPath)
                .setCtxSize(config.ctxSize)
                .setThreads(config.threads)
                .setThreadsBatch(config.threads)
                .setPredict(config.maxTokens)
                .setTemp(config.temperature)
                .setParallel(1)
                .enableSwaFull()
                .setCacheReuse(256)
                .setSlotPromptSimilarity(0.3f)
                .setLoadMode(LoadMode.MMAP)
                .skipWarmup()
                .disableLog()
            model = LlamaModel(params)
        }

        override fun completeChatJson(
            systemPrompt: String,
            userPrompt: String,
            jsonSchema: String,
            maxTokens: Int,
            temperature: Float,
            maxPredictMs: Int
        ): RawCompletion {
            val activeModel = model ?: error("LlamaModel is not loaded")
            val request = ChatRequest.empty()
                .appendMessage("system", systemPrompt)
                .appendMessage("user", userPrompt)
                .withInferenceCustomizer { p ->
                    p.withNPredict(maxTokens)
                        .withTemperature(temperature)
                        .withSlotId(0)
                        .withCachePrompt(true)
                        .withCacheReuse(256)
                        .withReasoningFormat(ReasoningFormat.NONE)
                        .withReasoningBudgetTokens(0)
                        .withChatTemplateKwargs(mapOf("enable_thinking" to "false"))
                        .withTMaxPredictMs(maxPredictMs)
                        .withJsonSchema(jsonSchema)
                }
            val response = activeModel.chat(request)
            val content = response.firstContent.orEmpty()
            val timings = runCatching { response.timings }.getOrNull()
            return RawCompletion(
                text = content,
                promptTokens = timings?.promptN ?: 0L,
                cacheTokens = timings?.cacheN ?: 0,
                generatedTokens = timings?.predictedN ?: 0L,
                promptMs = timings?.promptMs ?: 0.0,
                predictedMs = timings?.predictedMs ?: 0.0,
                tokensPerSecond = timings?.predictedPerSecond ?: 0.0
            )
        }

        override fun close() {
            val current = model
            model = null
            runCatching { current?.close() }
        }
    }

    data class LlmTurnResult(
        val reply: String,
        val category: CallCategory,
        val scam: Boolean,
        val endCall: Boolean,
        val suggestions: List<String>,
        val totalMs: Long,
        val promptMs: Double,
        val predictedMs: Double,
        val tokensPerSecond: Double,
        val promptTokens: Long,
        val cacheTokens: Int,
        val generatedTokens: Long,
        val rawJson: String
    )

    data class BenchmarkCaseReport(
        val label: String,
        val success: Boolean,
        val totalMs: Long,
        val loadMs: Long,
        val result: LlmTurnResult?,
        val error: String? = null
    )

    data class BenchmarkReport(
        val modelName: String,
        val modelSizeMb: Long,
        val availMemBeforeMb: Long?,
        val availMemAfterLoadMb: Long?,
        val loadMs: Long,
        val cases: List<BenchmarkCaseReport>
    ) {
        fun formatSummary(): String {
            if (cases.isEmpty()) return "No benchmark cases run ($modelName)"
            val avgTok = cases.mapNotNull { it.result?.tokensPerSecond }.filter { it > 0.0 }
                .takeIf { it.isNotEmpty() }?.average() ?: 0.0
            val okCount = cases.count { it.success }
            return "$modelName: $okCount/${cases.size} OK · load ${loadMs}ms · ${"%.1f".format(avgTok)} tok/s · mem ${availMemBeforeMb ?: -1}->${availMemAfterLoadMb ?: -1}MB"
        }
    }

    private val mutex = Mutex()
    private var backend: LlmBackend? = null
    private var loadedModelPath: String? = null
    private var lastLoadMs: Long = 0L

    fun isAvailable(): Boolean = statusProvider().ready

    fun status(): PocoLlmModelAvailability.Status = statusProvider()

    suspend fun warmUp(): Boolean = withContext(Dispatchers.IO) {
        val st = statusProvider()
        val modelFile = st.modelFile
        if (!st.ready || modelFile == null) return@withContext false
        val t0 = nowMs()
        return@withContext mutex.withLock {
            runCatching {
                ensureLoadedLocked(modelFile)
                val elapsed = (nowMs() - t0).coerceAtLeast(0L)
                safeLogI("[LLM_WARM] Pre-warmed ${modelFile.name} in ${elapsed}ms")
                true
            }.onFailure {
                safeLogE("[LLM_WARM] Pre-warm failed: ${it.message}", it)
            }.getOrDefault(false)
        }
    }

    suspend fun unload() = withContext(Dispatchers.IO) {
        mutex.withLock {
            unloadLocked()
        }
    }

    private fun unloadLocked() {
        runCatching { backend?.close() }
        backend = null
        loadedModelPath = null
        lastLoadMs = 0L
        safeLogI("[LLM_MEM] Unloaded native llama model")
    }

    suspend fun generateCallTurn(
        callerText: String,
        recentContext: String,
        ownerName: String,
        greetingMode: GreetingMode,
        language: SpeechLanguage,
        nativeMaxPredictMs: Int = LIVE_PREDICT_MAX_MS,
        coroutineTimeoutMs: Long = LIVE_COROUTINE_TIMEOUT_MS
    ): LlmTurnResult? {
        val cleanInput = callerText.trim()
        if (cleanInput.isBlank()) return null
        val st = statusProvider()
        val modelFile = st.modelFile
        if (!st.ready || modelFile == null) return null

        val result = withTimeoutOrNull(coroutineTimeoutMs) {
            withContext(Dispatchers.IO) {
                mutex.withLock {
                    runInferenceLocked(
                        modelFile = modelFile,
                        callerText = cleanInput,
                        recentContext = recentContext,
                        ownerName = ownerName,
                        greetingMode = greetingMode,
                        language = language,
                        nativeMaxPredictMs = nativeMaxPredictMs
                    )
                }
            }
        }
        if (result == null) {
            safeLogI("[LLM_TIMEOUT] Generation exceeded ${coroutineTimeoutMs}ms -> falling back to rules")
        }
        return result
    }

    suspend fun runBenchmark(ownerName: String = "Surya"): BenchmarkReport = withContext(Dispatchers.IO) {
        val candidates = allCandidatesProvider().filter { it.ready && it.modelFile != null }
            .ifEmpty {
                val st = statusProvider()
                if (st.ready && st.modelFile != null) listOf(st) else emptyList()
            }
        if (candidates.isEmpty()) {
            val st = statusProvider()
            safeLogI("[LLM_BENCH] Skipped: ${st.detail}")
            return@withContext BenchmarkReport(
                modelName = "none",
                modelSizeMb = 0L,
                availMemBeforeMb = availMemMbProvider(),
                availMemAfterLoadMb = null,
                loadMs = 0L,
                cases = emptyList()
            )
        }

        val prompts = listOf(
            Triple(
                "English Delivery",
                "Hi sir, Swiggy delivery boy here, I am at the main gate with your order.",
                "" to (GreetingMode.DELIVERY to SpeechLanguage.AUTO)
            ),
            Triple(
                "Tanglish OTP Scam",
                "Sir unga bank account block aagidum, udane 6 digit OTP sollunga.",
                "" to (GreetingMode.DEFAULT to SpeechLanguage.AUTO)
            ),
            Triple(
                "Turn 2 (KV Cache)",
                "Illanga sir verification mudikka last 4 digits mattum sollunga.",
                "Caller: Sir unga bank account block aagidum, udane 6 digit OTP sollunga. | Jarvis: தொலைபேசியில் ஓ.டி.பி அல்லது வங்கி விவரங்களை நாங்கள் பகிர மாட்டோம்." to
                    (GreetingMode.DEFAULT to SpeechLanguage.AUTO)
            )
        )

        mutex.withLock {
            var primaryModelName = candidates.first().modelName
            var primarySizeMb = candidates.first().sizeMb
            var primaryMemBefore: Long? = null
            var primaryMemAfter: Long? = null
            var primaryLoadMs = 0L
            val allCaseReports = mutableListOf<BenchmarkCaseReport>()

            for ((modelIdx, st) in candidates.withIndex()) {
                val modelFile = st.modelFile ?: continue
                val memBefore = availMemMbProvider()
                unloadLocked()
                val loadStart = nowMs()
                val loadedOk = runCatching { ensureLoadedLocked(modelFile) }
                    .onFailure { safeLogE("[LLM_BENCH] Model load failed (${st.modelName})", it) }
                    .isSuccess
                val loadMs = (nowMs() - loadStart).coerceAtLeast(0L)
                val memAfterLoad = availMemMbProvider()

                if (modelIdx == 0) {
                    primaryModelName = st.modelName
                    primarySizeMb = st.sizeMb
                    primaryMemBefore = memBefore
                    primaryMemAfter = memAfterLoad
                    primaryLoadMs = loadMs
                }

                safeLogI(
                    "[LLM_BENCH] model=${st.modelName} sizeMb=${st.sizeMb} loadMs=$loadMs " +
                        "availMemBeforeMb=${memBefore ?: -1} availMemAfterLoadMb=${memAfterLoad ?: -1} loaded=$loadedOk"
                )
                if (!loadedOk) continue

                for ((caseName, text, ctxAndMode) in prompts) {
                    val (ctx, modeLang) = ctxAndMode
                    val label = if (candidates.size > 1) "${st.modelName} · $caseName" else caseName
                    val start = nowMs()
                    var errMsg: String? = null
                    val parsed = withTimeoutOrNull(BENCHMARK_COROUTINE_TIMEOUT_MS) {
                        runCatching {
                            runInferenceLocked(
                                modelFile = modelFile,
                                callerText = text,
                                recentContext = ctx,
                                ownerName = ownerName,
                                greetingMode = modeLang.first,
                                language = modeLang.second,
                                nativeMaxPredictMs = BENCHMARK_PREDICT_MAX_MS
                            )
                        }.onFailure { errMsg = it.message }.getOrNull()
                    }
                    val totalMs = (nowMs() - start).coerceAtLeast(0L)
                    if (parsed == null && errMsg == null) {
                        errMsg = "Timeout (>${BENCHMARK_COROUTINE_TIMEOUT_MS}ms) or invalid JSON"
                    }
                    safeLogI(
                        "[LLM_BENCH] model=${st.modelName} case=\"$caseName\" ok=${parsed != null} totalMs=$totalMs " +
                            "prefillMs=${parsed?.promptMs ?: -1.0} genMs=${parsed?.predictedMs ?: -1.0} " +
                            "tokPerSec=${parsed?.tokensPerSecond ?: -1.0} cacheTok=${parsed?.cacheTokens ?: -1} " +
                            "promptTok=${parsed?.promptTokens ?: -1} genTok=${parsed?.generatedTokens ?: -1} " +
                            "json=${parsed?.rawJson ?: "ERR:$errMsg"}"
                    )
                    allCaseReports += BenchmarkCaseReport(
                        label = label,
                        success = parsed != null,
                        totalMs = totalMs,
                        loadMs = loadMs,
                        result = parsed,
                        error = errMsg
                    )
                }
            }

            unloadLocked()
            return@withLock BenchmarkReport(
                modelName = if (candidates.size > 1) candidates.joinToString(" vs ") { it.modelName } else primaryModelName,
                modelSizeMb = primarySizeMb,
                availMemBeforeMb = primaryMemBefore,
                availMemAfterLoadMb = primaryMemAfter,
                loadMs = primaryLoadMs,
                cases = allCaseReports
            )
        }
    }

    private fun ensureLoadedLocked(modelFile: File) {
        val path = modelFile.absolutePath
        if (backend != null && loadedModelPath == path) return
        unloadLocked()
        val t0 = nowMs()
        val instance = backendFactory()
        instance.open(path, BackendConfig())
        backend = instance
        loadedModelPath = path
        lastLoadMs = (nowMs() - t0).coerceAtLeast(0L)
        safeLogI("[LLM_LOAD] Loaded ${modelFile.name} in ${lastLoadMs}ms (mmap=true, mlock=false)")
    }

    private fun runInferenceLocked(
        modelFile: File,
        callerText: String,
        recentContext: String,
        ownerName: String,
        greetingMode: GreetingMode,
        language: SpeechLanguage,
        nativeMaxPredictMs: Int
    ): LlmTurnResult? {
        return try {
            ensureLoadedLocked(modelFile)
            val active = backend ?: return null
            val tStart = nowMs()
            val sysPrompt = buildSystemPrompt(ownerName, greetingMode, language)
            val usrPrompt = buildUserPrompt(callerText, recentContext)
            val raw = active.completeChatJson(
                systemPrompt = sysPrompt,
                userPrompt = usrPrompt,
                jsonSchema = CALL_RESPONSE_SCHEMA,
                maxTokens = DEFAULT_MAX_TOKENS,
                temperature = DEFAULT_TEMPERATURE,
                maxPredictMs = nativeMaxPredictMs
            )
            val replyLang = PocoReplyLanguagePolicy.resolveReplyLanguage(language)
            val totalMs = (nowMs() - tStart).coerceAtLeast(0L)
            val parsed = parseStructuredResult(
                rawText = raw.text,
                totalMs = totalMs,
                promptMs = raw.promptMs,
                predictedMs = raw.predictedMs,
                tokensPerSecond = raw.tokensPerSecond,
                promptTokens = raw.promptTokens,
                cacheTokens = raw.cacheTokens,
                generatedTokens = raw.generatedTokens,
                language = replyLang,
                ownerName = ownerName,
                greetingMode = greetingMode,
                callerText = callerText
            )
            safeLogI(
                "[LLM_TURN] replyLang=$replyLang ok=${parsed != null} totalMs=$totalMs prefillMs=${raw.promptMs} genMs=${raw.predictedMs} " +
                    "cacheTok=${raw.cacheTokens} promptTok=${raw.promptTokens} genTok=${raw.generatedTokens} tokPerSec=${raw.tokensPerSecond}" +
                    if (parsed == null) " rawClip=${raw.text.replace('\n', ' ').take(160)}" else ""
            )
            parsed
        } catch (t: Throwable) {
            safeLogE("[LLM_ERR] Inference failed: ${t.message}", t)
            null
        }
    }

    private fun safeLogI(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }

    private fun safeLogE(msg: String, t: Throwable? = null) {
        runCatching { Log.e(TAG, msg, t) }
    }

    companion object {
        private const val TAG = "PocoLocalLlmEngine"

        const val DEFAULT_CTX_SIZE = 1024
        const val DEFAULT_THREADS = 4
        const val DEFAULT_MAX_TOKENS = 256
        const val DEFAULT_TEMPERATURE = 0.2f

        const val LIVE_PREDICT_MAX_MS = 10_000
        const val LIVE_COROUTINE_TIMEOUT_MS = 10_500L
        const val BENCHMARK_PREDICT_MAX_MS = 12_000
        const val BENCHMARK_COROUTINE_TIMEOUT_MS = 12_500L

        val CALL_RESPONSE_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "reply": { "type": "string" },
                "category": { "type": "string", "enum": ["DELIVERY", "SPAM", "BANK", "BUSINESS", "PERSONAL", "SCAM", "UNKNOWN"] },
                "scam": { "type": "boolean" },
                "end_call": { "type": "boolean" },
                "suggestions": {
                  "type": "array",
                  "items": { "type": "string" },
                  "minItems": 2,
                  "maxItems": 3
                }
              },
              "required": ["reply", "category", "scam", "end_call", "suggestions"],
              "additionalProperties": false
            }
        """.trimIndent()

        fun buildSystemPrompt(
            ownerName: String,
            mode: GreetingMode,
            language: SpeechLanguage
        ): String {
            return when (PocoReplyLanguagePolicy.resolveReplyLanguage(language)) {
                SpeechLanguage.TAMIL ->
                    "Screen calls for $ownerName (${mode.name}). Reply in 1 polite Tamil Unicode sentence ONLY (no Tanglish, ban 'sorry to bother'). OTP/PIN/KYC: scam=true,end_call=true. JSON only."
                SpeechLanguage.ENGLISH_IN ->
                    "Screen calls for $ownerName (${mode.name}). Reply in 1 crisp English sentence ONLY (no Tanglish, ban 'sorry to bother'). OTP/PIN/KYC: scam=true,end_call=true. JSON only."
                else ->
                    "Screen calls for $ownerName (${mode.name}). English caller->1-sentence English reply. Tamil/Tanglish caller->1-sentence pure Tamil Unicode reply (never Tanglish). Ban 'sorry to bother'. OTP/PIN/KYC: scam=true,end_call=true. JSON only."
            }
        }

        fun buildUserPrompt(callerText: String, recentContext: String): String {
            return if (recentContext.isBlank()) {
                "Caller: \"$callerText\""
            } else {
                "History: $recentContext\nCaller: \"$callerText\""
            }
        }

        fun sanitizeAssistantReply(
            rawReply: String,
            ownerName: String = "Surya",
            language: SpeechLanguage = SpeechLanguage.AUTO,
            category: CallCategory = CallCategory.UNKNOWN,
            scam: Boolean = false,
            endCall: Boolean = false,
            callerText: String = ""
        ): String = PocoReplyLanguagePolicy.sanitizeReply(
            rawReply = rawReply,
            targetLanguage = PocoReplyLanguagePolicy.resolveReplyLanguage(language),
            ownerName = ownerName,
            category = category,
            scam = scam,
            endCall = endCall,
            callerText = callerText
        )

        fun parseStructuredResult(
            rawText: String,
            totalMs: Long,
            promptMs: Double = 0.0,
            predictedMs: Double = 0.0,
            tokensPerSecond: Double = 0.0,
            promptTokens: Long = 0L,
            cacheTokens: Int = 0,
            generatedTokens: Long = 0L,
            language: SpeechLanguage = SpeechLanguage.AUTO,
            ownerName: String = "Surya",
            greetingMode: GreetingMode = GreetingMode.DEFAULT,
            callerText: String = ""
        ): LlmTurnResult? {
            val jsonBody = extractJsonObject(rawText) ?: return null
            return try {
                val obj = JSONObject(jsonBody)
                val scam = obj.optBoolean("scam", false)
                val endCall = obj.optBoolean("end_call", false)
                val categoryRaw = obj.optString("category", "UNKNOWN").trim().uppercase()
                val category = mapCategory(categoryRaw, scam)

                val targetLang = PocoReplyLanguagePolicy.resolveReplyLanguage(language)
                val rawReply = obj.optString("reply", "").trim()
                val reply = sanitizeAssistantReply(
                    rawReply = rawReply,
                    ownerName = ownerName,
                    language = targetLang,
                    category = category,
                    scam = scam,
                    endCall = endCall,
                    callerText = callerText
                )
                if (reply.isBlank()) return null

                val suggArr = obj.optJSONArray("suggestions")
                val rawSuggestions = buildList {
                    if (suggArr != null) {
                        for (i in 0 until suggArr.length()) {
                            val s = suggArr.optString(i, "").trim().take(64)
                            if (s.isNotBlank()) add(s)
                        }
                    }
                }
                val preferTamilChips = PocoReplyLanguagePolicy.containsTamilUnicode(reply) ||
                    (targetLang == SpeechLanguage.TAMIL) ||
                    (targetLang != SpeechLanguage.ENGLISH_IN && PocoReplyLanguagePolicy.isTamilOrTanglishText(callerText))
                val suggestions = PocoReplyLanguagePolicy.sanitizeSuggestions(
                    rawSuggestions = rawSuggestions,
                    targetLanguage = targetLang,
                    category = category,
                    mode = greetingMode,
                    preferTamilOnFallback = preferTamilChips
                )

                LlmTurnResult(
                    reply = reply,
                    category = category,
                    scam = scam,
                    endCall = endCall,
                    suggestions = suggestions,
                    totalMs = totalMs,
                    promptMs = promptMs,
                    predictedMs = predictedMs,
                    tokensPerSecond = tokensPerSecond,
                    promptTokens = promptTokens,
                    cacheTokens = cacheTokens,
                    generatedTokens = generatedTokens,
                    rawJson = obj.toString()
                )
            } catch (_: Throwable) {
                null
            }
        }

        fun mapCategory(rawCategory: String, scamFlag: Boolean): CallCategory {
            if (scamFlag) return CallCategory.SCAM
            return when (rawCategory.trim().uppercase()) {
                "DELIVERY" -> CallCategory.DELIVERY
                "SPAM" -> CallCategory.SPAM
                "BANK", "BUSINESS" -> CallCategory.BUSINESS
                "PERSONAL" -> CallCategory.PERSONAL
                "SCAM" -> CallCategory.SCAM
                else -> CallCategory.UNKNOWN
            }
        }

        private fun extractJsonObject(raw: String): String? {
            val cleaned = raw.trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            val start = cleaned.indexOf('{')
            val end = cleaned.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            return cleaned.substring(start, end + 1)
        }

        fun readAvailableMemoryMb(context: Context): Long? {
            return try {
                val am = context.getSystemService(ActivityManager::class.java) ?: return null
                val info = ActivityManager.MemoryInfo()
                am.getMemoryInfo(info)
                info.availMem / (1024L * 1024L)
            } catch (_: Throwable) {
                null
            }
        }
    }
}
