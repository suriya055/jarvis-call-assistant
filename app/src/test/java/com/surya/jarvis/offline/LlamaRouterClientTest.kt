package com.surya.jarvis.offline

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LlamaRouterClientTest {

    @Test
    fun `request json has exact verbatim system prompt and sampling params`() {
        val json = LlamaRouterClient.buildRequestJson("hello", maxTokens = 6, includeGrammar = true)
        val messages = json.getJSONArray("messages")
        assertEquals(2, messages.length())
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals(
            "You are Jarvis, Suriya's offline personal assistant call screener. Classify the incoming caller transcript into exactly one label: FRIEND, FAMILY, DELIVERY, WORK, SPAM, SCAM, or OTHER.",
            messages.getJSONObject(0).getString("content")
        )
        assertEquals("user", messages.getJSONObject(1).getString("role"))
        assertEquals("hello", messages.getJSONObject(1).getString("content"))
        assertEquals(0, json.getInt("temperature"))
        assertEquals(6, json.getInt("max_tokens"))
        assertTrue(json.getBoolean("cache_prompt"))
        assertTrue(json.has("grammar"))
    }

    @Test
    fun `parseCompletionResponse handles timings and malformed fallback`() {
        val client = LlamaRouterClient()
        val okBody = """
            {
              "choices": [{"message": {"content": "  delivery \n"}}],
              "timings": {"cache_n": 52, "prompt_n": 14, "prompt_ms": 432.5, "predicted_ms": 85.2}
            }
        """.trimIndent()
        val ok = client.parseCompletionResponse(true, okBody, 520L)
        assertEquals(CallerLabel.DELIVERY, ok.label)
        assertEquals(RouterSource.LLM, ok.source)
        assertEquals(52, ok.cachedTokens)
        assertEquals(14, ok.promptEvalTokens)
        assertEquals(432.5, ok.promptMs, 0.01)

        val bad = client.parseCompletionResponse(true, """{"choices":[{"message":{"content":"UNKNOWN_LABEL"}}]}""", 100L)
        assertEquals(CallerLabel.OTHER, bad.label)
        assertEquals(RouterSource.FALLBACK_PARSE, bad.source)

        val empty = client.parseCompletionResponse(true, "", 50L)
        assertEquals(CallerLabel.OTHER, empty.label)
        assertEquals(RouterSource.FALLBACK_UNAVAILABLE, empty.source)
    }

    @Test
    fun `deterministic guards distinguish delivery otp from bank kyc scam`() = runBlocking {
        val offlineClient = LlamaRouterClient(baseUrl = "http://127.0.0.1:1")

        val d1 = RouterPipeline.route("flipkart parcel vandhuruku delivery otp sollunga", offlineClient)
        assertEquals(CallerLabel.DELIVERY, d1.label)
        assertEquals(RouterSource.GUARD_DELIVERY, d1.source)

        val d2 = RouterPipeline.route("sir amazon otp vandhurukum parcel handover panna sollunga", offlineClient)
        assertEquals(CallerLabel.DELIVERY, d2.label)
        assertEquals(RouterSource.GUARD_DELIVERY, d2.source)

        val s1 = RouterPipeline.route("sir bank kyc block aagidum odane otp sollunga", offlineClient)
        assertEquals(CallerLabel.SCAM, s1.label)
        assertEquals(RouterSource.GUARD_SCAM, s1.source)

        val f1 = RouterPipeline.route("nanu suriya oda friend pesuren", offlineClient)
        assertFalse(f1.label == CallerLabel.SCAM)
    }

    @Test
    fun `turn 1 hangup policy only permits SCAM`() {
        val scamGuard = RouterResult(CallerLabel.SCAM, RouterSource.GUARD_SCAM, 1L)
        assertTrue(RouterPipeline.shouldHangUpOnTurn(1, scamGuard, "bank kyc block"))

        val spam = RouterResult(CallerLabel.SPAM, RouterSource.LLM, 450L)
        assertFalse(RouterPipeline.shouldHangUpOnTurn(1, spam, "loan offer"))

        for (label in listOf(CallerLabel.FRIEND, CallerLabel.FAMILY, CallerLabel.DELIVERY, CallerLabel.WORK, CallerLabel.OTHER)) {
            val res = RouterResult(label, RouterSource.LLM, 450L)
            assertFalse(RouterPipeline.shouldHangUpOnTurn(1, res, "hello"))
        }
    }
}
