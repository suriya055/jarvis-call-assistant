package com.surya.jarvis.shared.protocol

import com.surya.jarvis.shared.model.BrainTranscriptSpeaker
import com.surya.jarvis.shared.model.CallCategory
import com.surya.jarvis.shared.model.GreetingMode
import com.surya.jarvis.shared.model.RemoteCommandType
import com.surya.jarvis.shared.model.SpeechLanguage
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure JSON wire control messages shared between :app (Redmi bridge) and :remote (POCO brain).
 * Uses strictly classic AOSP org.json methods (put, getString, optString(k, ""), optInt, optLong,
 * optBoolean, optJSONArray) so JVM tests match Android runtime behavior.
 */
sealed class BridgeControlMessage(val wireType: String) {
    abstract val tsMs: Long

    data class PairRequest(
        val pin: String,
        val clientId: String,
        val clientName: String,
        override val tsMs: Long = System.currentTimeMillis()
    ) : BridgeControlMessage("PAIR_REQUEST")

    data class PairOk(
        val authToken: String,
        val serverId: String,
        val serverName: String,
        override val tsMs: Long = System.currentTimeMillis()
    ) : BridgeControlMessage("PAIR_OK")

    data class PairRejected(
        val reason: String,
        val retryAfterMs: Long = 0L,
        override val tsMs: Long = System.currentTimeMillis()
    ) : BridgeControlMessage("PAIR_REJECTED")

    data class AuthHello(
        val token: String,
        val clientId: String,
        val clientName: String = "",
        val protocolVersion: Int = ProtocolConstants.PROTOCOL_VERSION,
        override val tsMs: Long = System.currentTimeMillis()
    ) : BridgeControlMessage("AUTH_HELLO")

    data class AuthOk(
        val serverId: String,
        val serverName: String,
        val activeIpHint: String,
        val port: Int,
        val brainReady: Boolean,
        val greetingMode: GreetingMode,
        val language: SpeechLanguage,
        override val tsMs: Long = System.currentTimeMillis()
    ) : BridgeControlMessage("AUTH_OK")

    data class CallStart(
        val callId: String,
        val callerNumberMasked: String,
        val callerDisplay: String,
        val greetingMode: GreetingMode,
        val language: SpeechLanguage,
        val customMissionText: String = "",
        val preRenderedGreetingPlayed: Boolean = true,
        override val tsMs: Long = System.currentTimeMillis()
    ) : BridgeControlMessage("CALL_START")

    data class GreetingPlayed(
        val callId: String,
        val played: Boolean,
        val greetingText: String = "",
        override val tsMs: Long = System.currentTimeMillis()
    ) : BridgeControlMessage("GREETING_PLAYED")

    data class BrainReady(
        val callId: String,
        val engine: String,
        val scamKeywords: List<String> = emptyList(),
        override val tsMs: Long = System.currentTimeMillis()
    ) : BridgeControlMessage("BRAIN_READY")

    data class BrainFailed(
        val callId: String,
        val reason: String,
        val detail: String = "",
        override val tsMs: Long = System.currentTimeMillis()
    ) : BridgeControlMessage("BRAIN_FAILED")

    data class CallEnd(
        val callId: String,
        val reason: String,
        override val tsMs: Long = System.currentTimeMillis()
    ) : BridgeControlMessage("CALL_END")

    data class AudioStats(
        val callId: String,
        val uplinkDroppedFrames: Long,
        val downlinkUnderruns: Long,
        val rttMs: Long = -1L,
        override val tsMs: Long = System.currentTimeMillis()
    ) : BridgeControlMessage("AUDIO_STATS")

    data class BargeInInterrupt(
        val callId: String,
        override val tsMs: Long = System.currentTimeMillis()
    ) : BridgeControlMessage("BARGE_IN_INTERRUPT")

    data class TranscriptUpdate(
        val callId: String,
        val speaker: BrainTranscriptSpeaker,
        val text: String,
        val isFinal: Boolean,
        override val tsMs: Long = System.currentTimeMillis()
    ) : BridgeControlMessage("TRANSCRIPT_UPDATE")

    data class ScreeningStateUpdate(
        val callId: String,
        val category: CallCategory,
        val scamFlagged: Boolean,
        val scamReason: String = "",
        val summary: String = "",
        override val tsMs: Long = System.currentTimeMillis()
    ) : BridgeControlMessage("SCREENING_STATE")

    data class RemoteCommand(
        val callId: String,
        val command: RemoteCommandType,
        val argText: String = "",
        val greetingMode: GreetingMode? = null,
        override val tsMs: Long = System.currentTimeMillis()
    ) : BridgeControlMessage("REMOTE_COMMAND")

    fun toJson(): String {
        val obj = JSONObject()
            .put("type", wireType)
            .put("v", ProtocolConstants.PROTOCOL_VERSION)
            .put("tsMs", tsMs)

        when (this) {
            is PairRequest -> {
                obj.put("pin", pin)
                    .put("clientId", clientId)
                    .put("clientName", clientName)
            }
            is PairOk -> {
                obj.put("authToken", authToken)
                    .put("serverId", serverId)
                    .put("serverName", serverName)
            }
            is PairRejected -> {
                obj.put("reason", reason)
                    .put("retryAfterMs", retryAfterMs)
            }
            is AuthHello -> {
                obj.put("token", token)
                    .put("clientId", clientId)
                    .put("clientName", clientName)
                    .put("protocolVersion", protocolVersion)
            }
            is AuthOk -> {
                obj.put("serverId", serverId)
                    .put("serverName", serverName)
                    .put("activeIpHint", activeIpHint)
                    .put("port", port)
                    .put("brainReady", brainReady)
                    .put("greetingMode", greetingMode.name)
                    .put("language", language.name)
            }
            is CallStart -> {
                obj.put("callId", callId)
                    .put("callerNumberMasked", callerNumberMasked)
                    .put("callerDisplay", callerDisplay)
                    .put("greetingMode", greetingMode.name)
                    .put("language", language.name)
                    .put("customMissionText", customMissionText)
                    .put("preRenderedGreetingPlayed", preRenderedGreetingPlayed)
            }
            is GreetingPlayed -> {
                obj.put("callId", callId)
                    .put("played", played)
                    .put("greetingText", greetingText)
            }
            is BrainReady -> {
                val arr = JSONArray()
                scamKeywords.forEach { arr.put(it) }
                obj.put("callId", callId)
                    .put("engine", engine)
                    .put("scamKeywords", arr)
            }
            is BrainFailed -> {
                obj.put("callId", callId)
                    .put("reason", reason)
                    .put("detail", detail)
            }
            is CallEnd -> {
                obj.put("callId", callId)
                    .put("reason", reason)
            }
            is AudioStats -> {
                obj.put("callId", callId)
                    .put("uplinkDroppedFrames", uplinkDroppedFrames)
                    .put("downlinkUnderruns", downlinkUnderruns)
                    .put("rttMs", rttMs)
            }
            is BargeInInterrupt -> {
                obj.put("callId", callId)
            }
            is TranscriptUpdate -> {
                obj.put("callId", callId)
                    .put("speaker", speaker.name)
                    .put("text", text)
                    .put("isFinal", isFinal)
            }
            is ScreeningStateUpdate -> {
                obj.put("callId", callId)
                    .put("category", category.wireValue)
                    .put("scamFlagged", scamFlagged)
                    .put("scamReason", scamReason)
                    .put("summary", summary)
            }
            is RemoteCommand -> {
                obj.put("callId", callId)
                    .put("command", command.name)
                    .put("argText", argText)
                if (greetingMode != null) {
                    obj.put("greetingMode", greetingMode.name)
                }
            }
        }
        return obj.toString()
    }

    companion object {
        fun parseOrNull(raw: String): BridgeControlMessage? {
            if (raw.isBlank()) return null
            return try {
                val obj = JSONObject(raw)
                val type = obj.getString("type")
                val ts = obj.optLong("tsMs", 0L)
                when (type) {
                    "PAIR_REQUEST" -> PairRequest(
                        pin = obj.getString("pin"),
                        clientId = obj.getString("clientId"),
                        clientName = obj.optString("clientName", ""),
                        tsMs = ts
                    )
                    "PAIR_OK" -> PairOk(
                        authToken = obj.getString("authToken"),
                        serverId = obj.getString("serverId"),
                        serverName = obj.optString("serverName", ""),
                        tsMs = ts
                    )
                    "PAIR_REJECTED" -> PairRejected(
                        reason = obj.getString("reason"),
                        retryAfterMs = obj.optLong("retryAfterMs", 0L),
                        tsMs = ts
                    )
                    "AUTH_HELLO" -> AuthHello(
                        token = obj.getString("token"),
                        clientId = obj.getString("clientId"),
                        clientName = obj.optString("clientName", ""),
                        protocolVersion = obj.optInt("protocolVersion", ProtocolConstants.PROTOCOL_VERSION),
                        tsMs = ts
                    )
                    "AUTH_OK" -> AuthOk(
                        serverId = obj.getString("serverId"),
                        serverName = obj.optString("serverName", ""),
                        activeIpHint = obj.optString("activeIpHint", ""),
                        port = obj.optInt("port", ProtocolConstants.DEFAULT_BRIDGE_PORT),
                        brainReady = if (obj.has("brainReady")) obj.optBoolean("brainReady", true) else obj.optBoolean("geminiConfigured", true),
                        greetingMode = GreetingMode.fromName(obj.optString("greetingMode", GreetingMode.DEFAULT.name)),
                        language = SpeechLanguage.fromCode(obj.optString("language", SpeechLanguage.AUTO.name)),
                        tsMs = ts
                    )
                    "CALL_START" -> CallStart(
                        callId = obj.getString("callId"),
                        callerNumberMasked = obj.optString("callerNumberMasked", ""),
                        callerDisplay = obj.optString("callerDisplay", ""),
                        greetingMode = GreetingMode.fromName(obj.optString("greetingMode", GreetingMode.DEFAULT.name)),
                        language = SpeechLanguage.fromCode(obj.optString("language", SpeechLanguage.AUTO.name)),
                        customMissionText = obj.optString("customMissionText", ""),
                        preRenderedGreetingPlayed = obj.optBoolean("preRenderedGreetingPlayed", true),
                        tsMs = ts
                    )
                    "GREETING_PLAYED" -> GreetingPlayed(
                        callId = obj.getString("callId"),
                        played = obj.optBoolean("played", false),
                        greetingText = obj.optString("greetingText", ""),
                        tsMs = ts
                    )
                    "BRAIN_READY" -> {
                        val keywords = mutableListOf<String>()
                        val arr = obj.optJSONArray("scamKeywords")
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                val item = arr.optString(i, "").trim()
                                if (item.isNotEmpty()) keywords.add(item)
                            }
                        }
                        BrainReady(
                            callId = obj.getString("callId"),
                            engine = obj.optString("engine", "POCO_OFFLINE"),
                            scamKeywords = keywords,
                            tsMs = ts
                        )
                    }
                    "BRAIN_FAILED" -> BrainFailed(
                        callId = obj.getString("callId"),
                        reason = obj.getString("reason"),
                        detail = obj.optString("detail", ""),
                        tsMs = ts
                    )
                    "CALL_END" -> CallEnd(
                        callId = obj.getString("callId"),
                        reason = obj.optString("reason", ""),
                        tsMs = ts
                    )
                    "AUDIO_STATS" -> AudioStats(
                        callId = obj.getString("callId"),
                        uplinkDroppedFrames = obj.optLong("uplinkDroppedFrames", 0L),
                        downlinkUnderruns = obj.optLong("downlinkUnderruns", 0L),
                        rttMs = obj.optLong("rttMs", -1L),
                        tsMs = ts
                    )
                    "BARGE_IN_INTERRUPT" -> BargeInInterrupt(
                        callId = obj.getString("callId"),
                        tsMs = ts
                    )
                    "TRANSCRIPT_UPDATE" -> TranscriptUpdate(
                        callId = obj.getString("callId"),
                        speaker = BrainTranscriptSpeaker.fromName(obj.optString("speaker", "")),
                        text = obj.optString("text", ""),
                        isFinal = obj.optBoolean("isFinal", true),
                        tsMs = ts
                    )
                    "SCREENING_STATE" -> ScreeningStateUpdate(
                        callId = obj.getString("callId"),
                        category = CallCategory.fromWire(obj.optString("category", "unknown")),
                        scamFlagged = obj.optBoolean("scamFlagged", false),
                        scamReason = obj.optString("scamReason", ""),
                        summary = obj.optString("summary", ""),
                        tsMs = ts
                    )
                    "REMOTE_COMMAND" -> {
                        val cmd = RemoteCommandType.fromNameOrNull(obj.optString("command", ""))
                            ?: return null
                        val modeStr = obj.optString("greetingMode", "")
                        RemoteCommand(
                            callId = obj.getString("callId"),
                            command = cmd,
                            argText = obj.optString("argText", ""),
                            greetingMode = if (modeStr.isNotBlank()) GreetingMode.fromName(modeStr) else null,
                            tsMs = ts
                        )
                    }
                    else -> null
                }
            } catch (_: Throwable) {
                null
            }
        }
    }
}
