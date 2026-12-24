package com.surya.jarvis.offline

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

enum class CallerLabel {
    FRIEND, FAMILY, DELIVERY, WORK, SPAM, SCAM, OTHER;

    companion object {
        fun parseOrOther(raw: String?): Pair<CallerLabel, Boolean> {
            val token = raw?.trim()?.uppercase()?.split(Regex("\\s+"))?.firstOrNull().orEmpty()
            if (token.isEmpty()) return OTHER to false
            return values().firstOrNull { it.name == token }?.let { it to true } ?: (OTHER to false)
        }
    }
}

enum class RouterSource {
    GUARD_SCAM,
    GUARD_DELIVERY,
    LLM,
    FALLBACK_UNAVAILABLE,
    FALLBACK_PARSE
}

data class RouterResult(
    val label: CallerLabel,
    val source: RouterSource,
    val latencyMs: Long,
    val cachedTokens: Int = 0,
    val promptEvalTokens: Int = 0,
    val promptMs: Double = 0.0,
    val predictedMs: Double = 0.0,
    val rawOutput: String = "",
    val timedOut: Boolean = false
)

/**
 * Thread-safe, single-slot (-np 1) client for local llama-server on 127.0.0.1:8080.
 */
class LlamaRouterClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val client: OkHttpClient = defaultOkHttpClient()
) {
    private val mutex = Mutex()
    @Volatile
    private var omitGrammarField = false

    suspend fun healthCheck(retries: Int = 3, backoffMs: Long = 250L): Boolean = withContext(Dispatchers.IO) {
        var attempt = 0
        while (attempt < retries) {
            try {
                val req = Request.Builder()
                    .url("$baseUrl/health")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string().orEmpty()
                        if (body.contains("ok", ignoreCase = true)) {
                            return@withContext true
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "healthCheck attempt ${attempt + 1} failed: ${e.message}")
            }
            attempt++
            if (attempt < retries) delay(backoffMs * attempt)
        }
        false
    }

    suspend fun prewarm(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                val payload = buildRequestJson(userContent = "hello", maxTokens = 1, includeGrammar = !omitGrammarField)
                val req = Request.Builder()
                    .url("$baseUrl/v1/chat/completions")
                    .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful && resp.code == 400 && !omitGrammarField) {
                        omitGrammarField = true
                        return@withContext false
                    }
                    resp.isSuccessful
                }
            } catch (e: Exception) {
                Log.w(TAG, "prewarm failed: ${e.message}")
                false
            }
        }
    }

    suspend fun classify(transcript: String): RouterResult = withContext(Dispatchers.IO) {
        val cleaned = transcript.trim()
        if (cleaned.isEmpty()) {
            return@withContext RouterResult(
                label = CallerLabel.OTHER,
                source = RouterSource.FALLBACK_PARSE,
                latencyMs = 0L,
                rawOutput = ""
            )
        }

        mutex.withLock {
            val startNs = System.nanoTime()
            try {
                val payload = buildRequestJson(
                    userContent = cleaned,
                    maxTokens = MAX_TOKENS,
                    includeGrammar = !omitGrammarField
                )
                val req = Request.Builder()
                    .url("$baseUrl/v1/chat/completions")
                    .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()

                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful && resp.code == 400 && !omitGrammarField) {
                        omitGrammarField = true
                        val retryPayload = buildRequestJson(
                            userContent = cleaned,
                            maxTokens = MAX_TOKENS,
                            includeGrammar = false
                        )
                        val retryReq = Request.Builder()
                            .url("$baseUrl/v1/chat/completions")
                            .post(retryPayload.toString().toRequestBody(JSON_MEDIA_TYPE))
                            .build()
                        client.newCall(retryReq).execute().use { retryResp ->
                            return@withContext parseCompletionResponse(
                                retryResp.isSuccessful,
                                retryResp.body?.string().orEmpty(),
                                elapsedMs(startNs)
                            )
                        }
                    }
                    return@withContext parseCompletionResponse(
                        resp.isSuccessful,
                        resp.body?.string().orEmpty(),
                        elapsedMs(startNs)
                    )
                }
            } catch (e: SocketTimeoutException) {
                Log.w(TAG, "classify timed out: ${e.message}")
                RouterResult(
                    label = CallerLabel.OTHER,
                    source = RouterSource.FALLBACK_UNAVAILABLE,
                    latencyMs = elapsedMs(startNs),
                    timedOut = true
                )
            } catch (e: IOException) {
                safeLogW("classify unavailable: ${e.message}")
                RouterResult(
                    label = CallerLabel.OTHER,
                    source = RouterSource.FALLBACK_UNAVAILABLE,
                    latencyMs = elapsedMs(startNs)
                )
            } catch (e: Exception) {
                safeLogE("classify error: ${e.message}", e)
                RouterResult(
                    label = CallerLabel.OTHER,
                    source = RouterSource.FALLBACK_UNAVAILABLE,
                    latencyMs = elapsedMs(startNs)
                )
            }
        }
    }

    internal fun parseCompletionResponse(
        isSuccessful: Boolean,
        body: String,
        latencyMs: Long
    ): RouterResult {
        if (!isSuccessful || body.isBlank()) {
            return RouterResult(
                label = CallerLabel.OTHER,
                source = RouterSource.FALLBACK_UNAVAILABLE,
                latencyMs = latencyMs,
                rawOutput = body
            )
        }
        return try {
            val json = JSONObject(body)
            val choices = json.optJSONArray("choices")
            val content = choices?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content", "")
                .orEmpty()
            val (label, valid) = CallerLabel.parseOrOther(content)
            val timings = json.optJSONObject("timings")
            val cachedN = timings?.optInt("cache_n", 0) ?: 0
            val promptN = timings?.optInt("prompt_n", 0) ?: 0
            val promptMs = timings?.optDouble("prompt_ms", 0.0) ?: 0.0
            val predictedMs = timings?.optDouble("predicted_ms", 0.0) ?: 0.0
            RouterResult(
                label = label,
                source = if (valid) RouterSource.LLM else RouterSource.FALLBACK_PARSE,
                latencyMs = latencyMs,
                cachedTokens = cachedN,
                promptEvalTokens = promptN,
                promptMs = promptMs,
                predictedMs = predictedMs,
                rawOutput = content.trim()
            )
        } catch (e: Exception) {
            Log.w(TAG, "parseCompletionResponse failed: ${e.message}")
            RouterResult(
                label = CallerLabel.OTHER,
                source = RouterSource.FALLBACK_PARSE,
                latencyMs = latencyMs,
                rawOutput = body
            )
        }
    }

    companion object {
        private const val TAG = "LlamaRouterClient"
        const val DEFAULT_BASE_URL = "http://127.0.0.1:8080"
        const val SYSTEM_PROMPT =
            "You are Jarvis, Suriya's offline personal assistant call screener. Classify the incoming caller transcript into exactly one label: FRIEND, FAMILY, DELIVERY, WORK, SPAM, SCAM, or OTHER."
        const val GRAMMAR_GBNF =
            "root ::= \"FRIEND\" | \"FAMILY\" | \"DELIVERY\" | \"WORK\" | \"SPAM\" | \"SCAM\" | \"OTHER\""
        const val MAX_TOKENS = 6
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun buildRequestJson(
            userContent: String,
            maxTokens: Int = MAX_TOKENS,
            includeGrammar: Boolean = true
        ): JSONObject {
            val messages = JSONArray()
                .put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
                .put(JSONObject().put("role", "user").put("content", userContent))
            return JSONObject()
                .put("messages", messages)
                .put("temperature", 0)
                .put("max_tokens", maxTokens)
                .put("cache_prompt", true)
                .apply {
                    if (includeGrammar) {
                        put("grammar", GRAMMAR_GBNF)
                    }
                }
        }

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(1500L, TimeUnit.MILLISECONDS)
            .readTimeout(3500L, TimeUnit.MILLISECONDS)
            .writeTimeout(1500L, TimeUnit.MILLISECONDS)
            .build()

        private fun elapsedMs(startNs: Long): Long =
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(0L)

        private fun safeLogW(msg: String) {
            try { Log.w(TAG, msg) } catch (_: Throwable) {}
        }

        private fun safeLogE(msg: String, t: Throwable) {
            try { Log.e(TAG, msg, t) } catch (_: Throwable) {}
        }
    }
}
