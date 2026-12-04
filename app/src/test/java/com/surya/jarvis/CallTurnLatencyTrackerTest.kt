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
        tracker.markVadEnd(140L)
        tracker.markToolCall("set_category", 160L)
        tracker.markToolCall("save_summary", 170L)
        tracker.markAudio(155L)

        assertEquals(
            CallTurnLatencyTracker.Snapshot(
                turn = 1,
                vadEndMs = 140L,
                lastForwardedFrameMs = 120L,
                firstServerMessageType = "TRANSCRIPTION_INPUT",
                firstServerMessageMs = 130L,
                firstToolCallName = "set_category",
                firstToolCallMs = 160L,
                firstAudioMs = 155L
            ),
            tracker.snapshot()
        )
    }
}
