package com.surya.jarvis

import com.surya.jarvis.call.CallTurnLatencyTracker
import org.junit.Assert.assertEquals
import org.junit.Test

class CallTurnLatencyTrackerTest {

    @Test
    fun recordsFirstServerToolAndAudioEventsAlongsideVADAndForwardingTimes() {
        val tracker = CallTurnLatencyTracker()
        tracker.beginTurn()
        tracker.markForwardedFrame(120L)
        tracker.markServerMessage("TRANSCRIPTION_INPUT", 130L)
        tracker.markServerMessage("AUDIO_CHUNK", 150L)
        tracker.markServerMessage("TRANSCRIPTION_INPUT", 151L)
        tracker.markInputTranscriptionEnd(152L)
        tracker.markAudioSendStats(queueSizeBytes = 512L, lastFrameSentMs = 120L)
        tracker.markVadEnd(140L)
        tracker.markToolCall("flag_scam", 160L)
        tracker.markToolCall("end_call", 170L)
        tracker.markAudio(155L)

        assertEquals(
            CallTurnLatencyTracker.Snapshot(
                turn = 1,
                vadEndMs = 140L,
                lastForwardedFrameMs = 120L,
                firstServerMessageType = "TRANSCRIPTION_INPUT",
                firstServerMessageMs = 130L,
                firstToolCallName = "flag_scam",
                firstToolCallMs = 160L,
                firstAudioMs = 155L,
                firstServerMessageByType = linkedMapOf(
                    "TRANSCRIPTION_INPUT" to 130L,
                    "AUDIO_CHUNK" to 150L
                ),
                inputTranscriptionEndMs = 152L,
                audioQueueSizeBytes = 512L,
                lastAudioFrameSentMs = 120L
            ),
            tracker.snapshot()
        )
    }
}
