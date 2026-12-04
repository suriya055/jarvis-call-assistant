package com.surya.jarvis

import com.surya.jarvis.cloud.GeminiLiveProtocol
import org.junit.Assert.assertEquals
import org.junit.Test

class GeminiServerMessageTypesTest {

    @Test
    fun classifiesRedactedServerEventsWithoutReturningTranscriptContent() {
        val raw = """
            {
              "serverContent": {
                "modelTurn": {
                  "parts": [
                    {"text":"redacted heading","thought":true},
                    {"text":"redacted reply"},
                    {"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AA=="}}
                  ]
                },
                "inputTranscription":{"text":"redacted caller text"},
                "outputTranscription":{"text":"redacted spoken text"},
                "interrupted":true,
                "turnComplete":true
              },
              "toolCall":{"functionCalls":[{"name":"set_category","args":{}}]}
            }
        """.trimIndent()

        assertEquals(
            listOf(
                "TOOL_CALL:set_category",
                "INTERRUPTED",
                "TRANSCRIPTION_INPUT",
                "TRANSCRIPTION_OUTPUT",
                "THOUGHT",
                "TEXT_PART",
                "AUDIO_CHUNK",
                "TURN_COMPLETE"
            ),
            GeminiLiveProtocol.serverMessageTypes(raw)
        )
    }
}
