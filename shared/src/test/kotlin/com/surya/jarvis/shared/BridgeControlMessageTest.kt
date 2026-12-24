package com.surya.jarvis.shared.protocol

import com.surya.jarvis.shared.model.BrainTranscriptSpeaker
import com.surya.jarvis.shared.model.CallCategory
import com.surya.jarvis.shared.model.GreetingMode
import com.surya.jarvis.shared.model.RemoteCommandType
import com.surya.jarvis.shared.model.SpeechLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BridgeControlMessageTest {

    @Test
    fun roundTripsAllControlMessages() {
        val messages: List<BridgeControlMessage> = listOf(
            BridgeControlMessage.PairRequest("482910", "redmi-1", "Redmi 7A", 101L),
            BridgeControlMessage.PairOk("tok-32b", "srv-1", "POCO M8 5G", 102L),
            BridgeControlMessage.PairRejected("INVALID_PIN", 30_000L, 103L),
            BridgeControlMessage.AuthHello("tok-32b", "redmi-1", "Redmi 7A", 1, 104L),
            BridgeControlMessage.AuthOk("srv-1", "POCO M8 5G", "10.135.133.204", 18473, true, GreetingMode.DELIVERY, SpeechLanguage.TANGLISH, 105L),
            BridgeControlMessage.CallStart("call-9", "+91xxxxxx1234", "Unknown", GreetingMode.IN_MEETING, SpeechLanguage.AUTO, "Tell them later", true, 106L),
            BridgeControlMessage.GreetingPlayed("call-9", true, "Hello from Jarvis", 1065L),
            BridgeControlMessage.BrainReady("call-9", "POCO_OFFLINE", listOf("otp", "kyc"), 107L),
            BridgeControlMessage.BrainFailed("call-9", "NO_NETWORK", "offline", 108L),
            BridgeControlMessage.CallEnd("call-9", "REMOTE_HANGUP", 109L),
            BridgeControlMessage.AudioStats("call-9", 2L, 1L, 38L, 110L),
            BridgeControlMessage.BargeInInterrupt("call-9", 111L),
            BridgeControlMessage.TranscriptUpdate("call-9", BrainTranscriptSpeaker.CALLER, "Swiggy delivery", true, 112L),
            BridgeControlMessage.ScreeningStateUpdate("call-9", CallCategory.DELIVERY, false, "", "Courier at gate", 113L),
            BridgeControlMessage.RemoteCommand("call-9", RemoteCommandType.SAY_TEXT, "Leave at gate please", GreetingMode.DELIVERY, 114L),
            BridgeControlMessage.RemoteCommand("call-9", RemoteCommandType.HANG_UP, tsMs = 115L)
        )

        for (msg in messages) {
            val encoded = msg.toJson()
            val decoded = BridgeControlMessage.parseOrNull(encoded)
            assertEquals("Failed round-trip for ${msg.wireType}", msg, decoded)
        }
    }

    @Test
    fun returnsNullOnInvalidOrUnknownMessages() {
        assertNull(BridgeControlMessage.parseOrNull(""))
        assertNull(BridgeControlMessage.parseOrNull("{not json"))
        assertNull(BridgeControlMessage.parseOrNull("""{"type":"UNKNOWN_FUTURE_MSG"}"""))
        assertNull(BridgeControlMessage.parseOrNull("""{"type":"REMOTE_COMMAND","callId":"c1","command":"BOGUS"}"""))
    }
}
