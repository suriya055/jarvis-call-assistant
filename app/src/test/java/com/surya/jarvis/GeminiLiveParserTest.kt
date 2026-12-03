package com.surya.jarvis

import com.surya.jarvis.cloud.EngineEvent
import com.surya.jarvis.cloud.GeminiLiveProtocol
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.SessionConfig
import com.surya.jarvis.cloud.SpeechLanguage
import org.json.JSONObject
import org.junit.Assert.assertEquals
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
