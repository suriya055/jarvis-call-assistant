package com.surya.jarvis.cloud

import android.util.Base64
import com.surya.jarvis.audio.AudioResampler
import com.surya.jarvis.audio.StreamingPcm16Resampler
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure JSON wire builder and parser for Gemini Live BidiGenerateContent WebSocket messages.
 * Resamples all incoming model PCM audio (default 24 kHz) down to 16 kHz mono before emitting.
 */
object GeminiLiveProtocol {

    const val WS_BASE_URL =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    fun buildUrl(apiKey: String): String = "$WS_BASE_URL?key=${apiKey.trim()}"

    fun buildSetupJson(config: SessionConfig): String {
        val modelName = if (config.modelId.startsWith("models/")) config.modelId else "models/${config.modelId}"
        val isNativeAudioModel = config.modelId.contains("native-audio", ignoreCase = true)
        val useAudioModality = !config.textOnlyMode || isNativeAudioModel
        val modalities = if (useAudioModality) listOf("AUDIO") else listOf("TEXT")

        val systemText = PromptBuilder.buildSystemPrompt(
            ownerName = config.ownerName,
            mode = config.greetingMode,
            language = config.language,
            customMissionText = config.customMissionText
        )

        val generationConfig = JSONObject().put("responseModalities", JSONArray(modalities))
        if (GeminiThinkingPolicy.shouldAddConfig(config)) {
            generationConfig.put(
                "thinkingConfig",
                JSONObject()
                    .put("thinkingBudget", 0)
                    .put("includeThoughts", false)
            )
        }
        if (useAudioModality) {
            generationConfig.put(
                "speechConfig",
                JSONObject().put(
                    "voiceConfig",
                    JSONObject().put(
                        "prebuiltVoiceConfig",
                        JSONObject().put("voiceName", config.voiceName)
                    )
                )
            )
        }

        val setupObj = JSONObject().apply {
            put("model", modelName)
            put("generationConfig", generationConfig)
            put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemText))
                )
            )
            put(
                "tools",
                JSONArray().put(
                    JSONObject().put("functionDeclarations", PromptBuilder.buildFunctionDeclarationsJson())
                )
            )
            put("inputAudioTranscription", JSONObject())
            if (useAudioModality) {
                put("outputAudioTranscription", JSONObject())
            }
            put(
                "realtimeInputConfig",
                JSONObject().put(
                    "automaticActivityDetection",
                    JSONObject()
                        .put("disabled", false)
                        .put(
                            "startOfSpeechSensitivity",
                            "START_SENSITIVITY_${config.startOfSpeechSensitivity.uppercase()}"
                        )
                        .put("prefixPaddingMs", config.prefixPaddingMs)
                        .put("silenceDurationMs", config.endSilenceMs)
                        .apply {
                            config.endOfSpeechSensitivity?.let {
                                put("endOfSpeechSensitivity", "END_SENSITIVITY_${it.uppercase()}")
                            }
                        }
                )
            )
            val resumption = JSONObject()
            if (!config.resumptionHandle.isNullOrBlank()) {
                resumption.put("handle", config.resumptionHandle)
            }
            put("sessionResumption", resumption)
        }

        return JSONObject().put("setup", setupObj).toString()
    }

    fun buildAudioChunkJson(pcm16k: ByteArray, length: Int = pcm16k.size): String {
        val b64 = Base64.encodeToString(pcm16k, 0, length, Base64.NO_WRAP)
        val audioObj = JSONObject()
            .put("mimeType", "audio/pcm;rate=16000")
            .put("data", b64)
        return JSONObject()
            .put("realtimeInput", JSONObject().put("audio", audioObj))
            .toString()
    }

    fun buildTextTurnJson(text: String): String {
        val turn = JSONObject()
            .put("role", "user")
            .put("parts", JSONArray().put(JSONObject().put("text", text)))
        return JSONObject()
            .put(
                "clientContent",
                JSONObject()
                    .put("turns", JSONArray().put(turn))
                    .put("turnComplete", true)
            )
            .toString()
    }

    fun buildModelTurnJson(text: String): String {
        val turn = JSONObject()
            .put("role", "model")
            .put("parts", JSONArray().put(JSONObject().put("text", text)))
        return JSONObject()
            .put(
                "clientContent",
                JSONObject()
                    .put("turns", JSONArray().put(turn))
                    .put("turnComplete", false)
            )
            .toString()
    }

    fun buildToolResponseJson(callId: String, name: String, resultJson: JSONObject): String {
        val resp = JSONObject()
            .put("id", callId)
            .put("name", name)
            .put("response", resultJson)
        return JSONObject()
            .put("toolResponse", JSONObject().put("functionResponses", JSONArray().put(resp)))
            .toString()
    }

    fun parseServerMessage(
        rawJson: String,
        base64Decoder: (String) -> ByteArray = { Base64.decode(it, Base64.DEFAULT) },
        streamingResampler: StreamingPcm16Resampler? = null
    ): List<EngineEvent> {
        val root = JSONObject(rawJson)
        val out = ArrayList<EngineEvent>()

        root.optJSONObject("error")?.let { err ->
            val code = err.optInt("code", -1)
            val msg = err.optString("message", err.toString())
            out += EngineEvent.Error("Gemini server error ($code): $msg")
        }

        if (root.has("setupComplete")) {
            out += EngineEvent.Connected
        }

        root.optJSONObject("sessionResumptionUpdate")?.let { sru ->
            val handle = sru.optString("newHandle", "")
            val resumable = sru.optBoolean("resumable", false)
            if (handle.isNotEmpty()) {
                out += EngineEvent.SessionResumptionUpdate(handle, resumable)
            }
        }

        root.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            for (i in 0 until calls.length()) {
                val fc = calls.getJSONObject(i)
                val id = fc.optString("id", "call_$i")
                val name = fc.optString("name", "")
                val args = fc.optJSONObject("args") ?: JSONObject()
                if (name.isNotEmpty()) {
                    out += EngineEvent.ToolCall(id, name, args)
                }
            }
        }

        root.optJSONObject("serverContent")?.let { sc ->
            if (sc.optBoolean("interrupted", false)) {
                out += EngineEvent.Interrupted
            }

            sc.optJSONObject("inputTranscription")?.let { itx ->
                val txt = itx.optString("text", "")
                if (txt.isNotEmpty()) {
                    out += EngineEvent.CallerTranscript(txt, isFinal = itx.optBoolean("finished", false))
                }
            }

            sc.optJSONObject("outputTranscription")?.let { otx ->
                val txt = otx.optString("text", "")
                if (txt.isNotEmpty()) {
                    out += EngineEvent.JarvisTranscript(txt, isFinal = otx.optBoolean("finished", false))
                }
            }

            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                for (i in 0 until parts.length()) {
                    val part = parts.getJSONObject(i)
                    if (part.optBoolean("thought", false)) continue
                    val text = part.optString("text", "")
                    if (text.isNotEmpty()) {
                        out += EngineEvent.JarvisTranscript(text, isFinal = false)
                    }
                    part.optJSONObject("inlineData")?.let { inline ->
                        val mime = inline.optString("mimeType", "")
                        val data = inline.optString("data", "")
                        if (mime.startsWith("audio/pcm") && data.isNotEmpty()) {
                            val inRate = parseSampleRate(mime, defaultRate = 24_000)
                            val rawPcm = base64Decoder(data)
                            val pcm16k = if (
                                streamingResampler != null &&
                                inRate == streamingResampler.inputSampleRateHz
                            ) {
                                val samples = bytesToShorts(rawPcm)
                                shortsToBytes(streamingResampler.process(samples))
                            } else {
                                resampleBytesTo16kMono(rawPcm, inRate)
                            }
                            if (pcm16k.isNotEmpty()) {
                                out += EngineEvent.AudioOut(pcm16k, 16_000)
                            }
                        }
                    }
                }
            }

            if (sc.optBoolean("turnComplete", false)) {
                streamingResampler?.finish()?.takeIf { it.isNotEmpty() }?.let {
                    out += EngineEvent.AudioOut(shortsToBytes(it), 16_000)
                }
                out += EngineEvent.TurnComplete
            }
        }

        return out
    }

    fun serverMessageTypes(rawJson: String): List<String> {
        val root = JSONObject(rawJson)
        val types = mutableListOf<String>()
        if (root.has("setupComplete")) types += "SETUP_COMPLETE"
        if (root.has("error")) types += "ERROR"
        root.optJSONObject("sessionResumptionUpdate")?.let { types += "SESSION_RESUMPTION" }
        root.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            for (index in 0 until calls.length()) {
                val name = calls.optJSONObject(index)?.optString("name").orEmpty()
                types += if (name.isBlank()) "TOOL_CALL" else "TOOL_CALL:$name"
            }
        }
        root.optJSONObject("serverContent")?.let { content ->
            if (content.optBoolean("interrupted", false)) types += "INTERRUPTED"
            if (content.has("inputTranscription")) types += "TRANSCRIPTION_INPUT"
            if (content.has("outputTranscription")) types += "TRANSCRIPTION_OUTPUT"
            content.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                for (index in 0 until parts.length()) {
                    val part = parts.optJSONObject(index) ?: continue
                    if (part.optBoolean("thought", false)) {
                        types += "THOUGHT"
                    } else if (part.optString("text").isNotEmpty()) {
                        types += "TEXT_PART"
                    }
                    val mime = part.optJSONObject("inlineData")?.optString("mimeType").orEmpty()
                    if (mime.startsWith("audio/")) types += "AUDIO_CHUNK"
                }
            }
            if (content.optBoolean("turnComplete", false)) types += "TURN_COMPLETE"
        }
        if (types.isEmpty()) {
            val keys = root.keys().asSequence().toList()
            if (keys.isEmpty()) types += "EMPTY_MESSAGE" else types += keys.map { "MESSAGE:$it" }
        }
        return types
    }

    fun simulatorDiagnosticJson(rawJson: String): String {
        val serverContent = JSONObject(rawJson).optJSONObject("serverContent") ?: return ""
        val diagnostic = JSONObject()
        for (key in listOf(
                "inputTranscription",
                "outputTranscription",
                "turnComplete",
                "interrupted",
                "generationComplete"
            )
        ) {
            if (serverContent.has(key)) {
                diagnostic.put(key, serverContent.get(key))
            }
        }

        serverContent.optJSONObject("modelTurn")?.let { modelTurn ->
            val diagnosticParts = JSONArray()
            val parts = modelTurn.optJSONArray("parts") ?: JSONArray()
            for (index in 0 until parts.length()) {
                val part = parts.optJSONObject(index) ?: continue
                val safePart = JSONObject()
                if (part.has("text")) safePart.put("text", part.get("text"))
                if (part.has("thought")) safePart.put("thought", part.get("thought"))
                part.optJSONObject("inlineData")?.let { inlineData ->
                    val safeInlineData = JSONObject()
                    if (inlineData.has("mimeType")) {
                        safeInlineData.put("mimeType", inlineData.get("mimeType"))
                    }
                    safeInlineData.put("data", "[audio omitted]")
                    safePart.put("inlineData", safeInlineData)
                }
                diagnosticParts.put(safePart)
            }
            diagnostic.put("modelTurn", JSONObject().put("parts", diagnosticParts))
        }
        return JSONObject().put("serverContent", diagnostic).toString()
    }

    fun parseSampleRate(mimeType: String, defaultRate: Int = 24_000): Int {
        val m = Regex("""rate=(\d+)""").find(mimeType) ?: return defaultRate
        return m.groupValues[1].toIntOrNull() ?: defaultRate
    }

    /**
     * Converts little-endian PCM16 bytes at [inRateHz] to 16 kHz mono little-endian PCM16 bytes.
     */
    fun resampleBytesTo16kMono(rawBytes: ByteArray, inRateHz: Int): ByteArray {
        if (rawBytes.size < 2) return ByteArray(0)
        if (inRateHz == 16_000) return rawBytes

        val inShortsCount = rawBytes.size / 2
        val inShorts = ShortArray(inShortsCount)
        ByteBuffer.wrap(rawBytes, 0, inShortsCount * 2)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()
            .get(inShorts)

        val outMax = ((inShortsCount.toLong() * 16_000) / inRateHz).toInt() + 8
        val outShorts = ShortArray(outMax)
        val written = AudioResampler.resampleMono16Bit(inShorts, inShortsCount, inRateHz, 16_000, outShorts)
        val outBytes = ByteArray(written * 2)
        ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(outShorts, 0, written)
        return outBytes
    }

    private fun bytesToShorts(bytes: ByteArray): ShortArray {
        val count = bytes.size / 2
        val samples = ShortArray(count)
        ByteBuffer.wrap(bytes, 0, count * 2)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()
            .get(samples)
        return samples
    }

    private fun shortsToBytes(samples: ShortArray): ByteArray {
        val bytes = ByteArray(samples.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)
        return bytes
    }
}
