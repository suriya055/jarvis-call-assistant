package com.surya.jarvis

import com.surya.jarvis.cloud.EngineEvent
import com.surya.jarvis.cloud.GeminiLiveProtocol
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.SetupCompleteGate
import com.surya.jarvis.cloud.SessionConfig
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.audio.StreamingPcm16Resampler
import com.surya.jarvis.call.ScreeningPolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

class GeminiLiveParserTest {

    @Test
    fun buildSetupJsonIncludesModelToolsAndOwnerPrompt() {
        val json = JSONObject(
            GeminiLiveProtocol.buildSetupJson(
                SessionConfig(
                    apiKey = "test-key",
                    modelId = "gemini-2.5-flash-native-audio-preview-12-2025",
                    ownerName = "Surya",
                    language = SpeechLanguage.TANGLISH,
                    greetingMode = GreetingMode.DELIVERY,
                    textOnlyMode = true
                )
            )
        )

        val setup = json.getJSONObject("setup")
        assertEquals("models/gemini-2.5-flash-native-audio-preview-12-2025", setup.getString("model"))
        // native-audio models always request AUDIO + outputAudioTranscription even in simulator text mode
        val genConfig = setup.getJSONObject("generationConfig")
        assertEquals("AUDIO", genConfig.getJSONArray("responseModalities").getString(0))
        assertTrue(setup.has("outputAudioTranscription"))
        val systemText = setup.getJSONObject("systemInstruction")
            .getJSONArray("parts").getJSONObject(0).getString("text")
        assertTrue(systemText.contains("Surya"))
        assertTrue(systemText.contains("The pre-rendered greeting has already been spoken"))
        assertTrue(systemText.contains("Use Tanglish only"))
        assertFalse(systemText.contains("unless caller switches"))
        assertTrue(setup.getJSONArray("tools").length() > 0)

        val nonNativeTextSetup = JSONObject(
            GeminiLiveProtocol.buildSetupJson(
                SessionConfig(
                    apiKey = "test-key",
                    modelId = "gemini-2.0-flash-live-001",
                    ownerName = "Surya",
                    language = SpeechLanguage.TANGLISH,
                    greetingMode = GreetingMode.DELIVERY,
                    textOnlyMode = true
                )
            )
        ).getJSONObject("setup").getJSONObject("generationConfig")
        assertEquals("TEXT", nonNativeTextSetup.getJSONArray("responseModalities").getString(0))

        val audioSetup = JSONObject(
            GeminiLiveProtocol.buildSetupJson(
                SessionConfig(
                    apiKey = "test-key",
                    modelId = "gemini-2.5-flash-native-audio-preview-12-2025",
                    ownerName = "Surya",
                    language = SpeechLanguage.TANGLISH,
                    greetingMode = GreetingMode.DEFAULT,
                    voiceName = "Charon",
                    textOnlyMode = false
                )
            )
        ).getJSONObject("setup").getJSONObject("generationConfig")
        assertEquals("AUDIO", audioSetup.getJSONArray("responseModalities").getString(0))
        assertEquals(
            "Charon",
            audioSetup.getJSONObject("speechConfig")
                .getJSONObject("voiceConfig")
                .getJSONObject("prebuiltVoiceConfig")
                .getString("voiceName")
        )
    }

    @Test
    fun buildTextTurnAndToolResponseJsonAreWellFormed() {
        val textTurn = JSONObject(GeminiLiveProtocol.buildTextTurnJson("Delivering your parcel"))
        val clientContent = textTurn.getJSONObject("clientContent")
        assertTrue(clientContent.getBoolean("turnComplete"))
        assertEquals(
            "Delivering your parcel",
            clientContent.getJSONArray("turns").getJSONObject(0)
                .getJSONArray("parts").getJSONObject(0).getString("text")
        )

        val modelTurn = JSONObject(GeminiLiveProtocol.buildModelTurnJson("Cached greeting already spoken"))
            .getJSONObject("clientContent")
        assertFalse(modelTurn.getBoolean("turnComplete"))
        assertEquals(
            "model",
            modelTurn.getJSONArray("turns").getJSONObject(0).getString("role")
        )
        assertEquals(
            "Cached greeting already spoken",
            modelTurn.getJSONArray("turns").getJSONObject(0)
                .getJSONArray("parts").getJSONObject(0).getString("text")
        )

        val toolResponse = JSONObject(
            GeminiLiveProtocol.buildToolResponseJson(
                callId = "call-42",
                name = "set_category",
                resultJson = JSONObject().put("status", "ok")
            )
        )
        val resp = toolResponse.getJSONObject("toolResponse")
            .getJSONArray("functionResponses").getJSONObject(0)
        assertEquals("call-42", resp.getString("id"))
        assertEquals("set_category", resp.getString("name"))
        assertEquals("ok", resp.getJSONObject("response").getString("status"))
    }

    @Test
    fun reducedThinkingSetupUsesZeroBudgetAndDisablesThoughtInclusion() {
        val config = SessionConfig(
            apiKey = "test-key",
            modelId = "gemini-2.5-flash-native-audio-preview-12-2025",
            ownerName = "Test Owner",
            language = SpeechLanguage.AUTO,
            greetingMode = GreetingMode.DEFAULT,
            reduceGeminiThinking = true
        )
        val enabledSetup = JSONObject(GeminiLiveProtocol.buildSetupJson(config))
            .getJSONObject("setup")
            .getJSONObject("generationConfig")
            .getJSONObject("thinkingConfig")
        assertEquals(0, enabledSetup.getInt("thinkingBudget"))
        assertFalse(enabledSetup.getBoolean("includeThoughts"))

        val disabledSetup = JSONObject(GeminiLiveProtocol.buildSetupJson(config.copy(reduceGeminiThinking = false)))
            .getJSONObject("setup")
            .getJSONObject("generationConfig")
        assertFalse(disabledSetup.has("thinkingConfig"))
    }

    @Test
    fun greetingHistoryDoesNotRequestReplyAndWaitsForSetupComplete() {
        val greeting =
            "Hello, this is Jarvis, an AI assistant answering this call. May I ask who is calling and what it is regarding?"
        val gate = SetupCompleteGate()
        val sent = mutableListOf<String>()

        assertFalse(gate.runIfReady {
            sent += GeminiLiveProtocol.buildModelTurnJson(greeting)
        })
        assertTrue(sent.isEmpty())

        val setupEvents = GeminiLiveProtocol.parseServerMessage("""{"setupComplete":{}}""")
        assertTrue(setupEvents.contains(EngineEvent.Connected))
        gate.markComplete()

        assertTrue(gate.runIfReady {
            sent += GeminiLiveProtocol.buildModelTurnJson(greeting)
        })
        assertEquals(1, sent.size)

        val clientContent = JSONObject(sent.single()).getJSONObject("clientContent")
        assertFalse(clientContent.getBoolean("turnComplete"))
        val turn = clientContent.getJSONArray("turns").getJSONObject(0)
        assertEquals("model", turn.getString("role"))
        assertEquals(
            greeting,
            turn.getJSONArray("parts").getJSONObject(0).getString("text")
        )
    }

    @Test
    fun simulatorDiagnosticPreservesThoughtAndOutputTextButOmitsAudioAndSessionHandle() {
        val raw = """
            {
              "serverContent": {
                "modelTurn": {
                  "parts": [
                    {"text": "**Categorizing Delivery Request**", "thought": true},
                    {"inlineData": {"mimeType": "audio/pcm;rate=24000", "data": "sample-audio-b64"}}
                  ]
                },
                "outputTranscription": {"text": "Please leave it at the gate.", "finished": true}
              },
              "sessionResumptionUpdate": {"newHandle": "private-session-handle"}
            }
        """.trimIndent()

        val diagnostic = GeminiLiveProtocol.simulatorDiagnosticJson(raw)
        assertTrue(diagnostic.contains("\"thought\":true"))
        assertTrue(diagnostic.contains("**Categorizing Delivery Request**"))
        assertTrue(diagnostic.contains("Please leave it at the gate."))
        assertTrue(diagnostic.contains("[audio omitted]"))
        assertFalse(diagnostic.contains("sample-audio-b64"))
        assertFalse(diagnostic.contains("private-session-handle"))
    }

    @Test
    fun thoughtTextDoesNotReachTranscriptsUiScamGuardInputOrSavedSummary() {
        val thoughtHeading = "**Categorizing Delivery Requests**"
        val raw = """
            {
              "serverContent": {
                "modelTurn": {
                  "parts": [
                    {"text": "$thoughtHeading", "thought": true},
                    {"text": "I can help with that.", "thought": false}
                  ]
                },
                "inputTranscription": {"text": "Please leave the parcel at the gate.", "finished": true},
                "outputTranscription": {"text": "Sure, I will pass that along.", "finished": true}
              },
              "toolCall": {
                "functionCalls": [
                  {"id": "summary-1", "name": "save_summary", "args": {"text": "Delivery parcel left at gate."}}
                ]
              }
            }
        """.trimIndent()

        val events = GeminiLiveProtocol.parseServerMessage(raw)
        val transcriptEvents = events.filterIsInstance<EngineEvent.JarvisTranscript>()
        val uiTranscript = transcriptEvents.joinToString(" ") { it.text }
        val scamGuardInputs = events.filterIsInstance<EngineEvent.CallerTranscript>().map { it.text }
        val savedSummary = events.filterIsInstance<EngineEvent.ToolCall>()
            .single { it.name == "save_summary" }
            .args.getString("text")

        assertFalse(uiTranscript.contains(thoughtHeading))
        assertTrue(uiTranscript.contains("Sure, I will pass that along."))
        assertEquals(listOf("Please leave the parcel at the gate."), scamGuardInputs)
        assertFalse(scamGuardInputs.any { it.contains(thoughtHeading) })
        assertEquals("Delivery parcel left at gate.", savedSummary)
        assertFalse(savedSummary.contains(thoughtHeading))
    }

    @Test
    fun parseServerMessageResamples24kAudioTo16kAndEmitsTranscriptsAndTools() {
        // 480 samples at 24 kHz (20 ms) -> 320 samples at 16 kHz (640 bytes)
        val samples24k = ShortArray(480) { i -> ((i * 50) % 10000).toShort() }
        val bytes24k = ByteArray(samples24k.size * 2)
        ByteBuffer.wrap(bytes24k).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples24k)
        val b64 = Base64.getEncoder().encodeToString(bytes24k)

        val serverJson = """
            {
              "serverContent": {
                "modelTurn": {
                  "parts": [
                    { "inlineData": { "mimeType": "audio/pcm;rate=24000", "data": "$b64" } },
                    { "text": "Leave it at the gate." }
                  ]
                },
                "inputTranscription": { "text": "delivery parcel", "finished": true },
                "outputTranscription": { "text": "Leave it at the gate.", "finished": true },
                "turnComplete": true
              },
              "toolCall": {
                "functionCalls": [
                  { "id": "fc-1", "name": "set_category", "args": { "category": "delivery" } }
                ]
              },
              "sessionResumptionUpdate": { "newHandle": "handle-abc", "resumable": true }
            }
        """.trimIndent()

        val events = GeminiLiveProtocol.parseServerMessage(serverJson, Base64.getDecoder()::decode)

        val audio = events.filterIsInstance<EngineEvent.AudioOut>().single()
        assertEquals(16_000, audio.sampleRateHz)
        assertEquals(640, audio.pcm16k.size)

        val inputTx = events.filterIsInstance<EngineEvent.CallerTranscript>().single()
        assertEquals("delivery parcel", inputTx.text)
        assertTrue(inputTx.isFinal)

        val jarvisTx = events.filterIsInstance<EngineEvent.JarvisTranscript>()
        assertTrue(jarvisTx.any { it.text == "Leave it at the gate." && it.isFinal })
        assertTrue(jarvisTx.any { it.text == "Leave it at the gate." && !it.isFinal })

        assertTrue(events.any { it is EngineEvent.TurnComplete })

        val toolCall = events.filterIsInstance<EngineEvent.ToolCall>().single()
        assertEquals("fc-1", toolCall.callId)
        assertEquals("set_category", toolCall.name)
        assertEquals("delivery", toolCall.args.getString("category"))

        val resume = events.filterIsInstance<EngineEvent.SessionResumptionUpdate>().single()
        assertEquals("handle-abc", resume.handle)
        assertTrue(resume.resumable)
    }

    @Test
    fun parserUsesStatefulResamplingAcrossAudioMessages() {
        val samples = ShortArray(1441) { i -> ((i * 73) % 20_000 - 10_000).toShort() }
        val bytes = ByteArray(samples.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)
        val resampler = StreamingPcm16Resampler(24_000, 16_000)
        val output = ArrayList<Byte>()

        var offset = 0
        val chunkSizes = listOf(137, 333, 971)
        for ((index, chunkSize) in chunkSizes.withIndex()) {
            val count = minOf(chunkSize, samples.size - offset)
            val chunk = bytes.copyOfRange(offset * 2, (offset + count) * 2)
            val b64 = Base64.getEncoder().encodeToString(chunk)
            val message = JSONObject()
                .put(
                    "serverContent",
                    JSONObject()
                        .put(
                            "modelTurn",
                            JSONObject().put(
                                "parts",
                                org.json.JSONArray().put(
                                    JSONObject().put(
                                        "inlineData",
                                        JSONObject()
                                            .put("mimeType", "audio/pcm;rate=24000")
                                            .put("data", b64)
                                    )
                                )
                            )
                        )
                        .put("turnComplete", index == chunkSizes.lastIndex)
                )
                .toString()
            val events = GeminiLiveProtocol.parseServerMessage(
                message,
                base64Decoder = Base64.getDecoder()::decode,
                streamingResampler = resampler
            )
            events.filterIsInstance<EngineEvent.AudioOut>().forEach {
                output.addAll(it.pcm16k.toList())
            }
            offset += count
        }

        val expected = GeminiLiveProtocol.resampleBytesTo16kMono(bytes, 24_000)
        assertEquals(expected.size, output.size)
        for (i in expected.indices) {
            assertEquals("Resampled byte mismatch at $i", expected[i], output[i])
        }
    }

    @Test
    fun autoPromptStartsInEnglishAndEnglishCallerInputResolvesToEnglish() {
        val setup = JSONObject(
            GeminiLiveProtocol.buildSetupJson(
                SessionConfig(
                    apiKey = "test-key",
                    modelId = "gemini-2.0-flash-live-001",
                    ownerName = "Surya",
                    language = SpeechLanguage.AUTO,
                    greetingMode = GreetingMode.DEFAULT
                )
            )
        ).getJSONObject("setup")
        val prompt = setup.getJSONObject("systemInstruction")
            .getJSONArray("parts").getJSONObject(0).getString("text")

        assertTrue(prompt.contains("Until the first complete caller utterance, speak English."))
        assertEquals(
            SpeechLanguage.ENGLISH_IN,
            ScreeningPolicy.detectAutoLanguage("Hi, Swiggy delivery at the gate.")
        )
        assertTrue(prompt.contains("Never narrate your reasoning; speak only the reply to the caller."))
        assertFalse(prompt.contains("Mirror the caller's language"))
    }

    @Test
    fun parseServerMessageEmitsConnectedAndInterrupted() {
        val setupEvents = GeminiLiveProtocol.parseServerMessage(
            """{ "setupComplete": {} }""",
            Base64.getDecoder()::decode
        )
        assertTrue(setupEvents.any { it is EngineEvent.Connected })

        val bargeEvents = GeminiLiveProtocol.parseServerMessage(
            """{ "serverContent": { "interrupted": true } }""",
            Base64.getDecoder()::decode
        )
        assertTrue(bargeEvents.any { it is EngineEvent.Interrupted })
    }
}
