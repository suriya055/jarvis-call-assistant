package com.surya.jarvis

import com.surya.jarvis.call.CallScreeningState
import com.surya.jarvis.call.CallScreeningTransitionTable
import com.surya.jarvis.call.ScamBlockStateReducer
import com.surya.jarvis.call.ScreeningEvent
import com.surya.jarvis.cloud.CallCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallScreeningStateTest {

    @Test
    fun happyPathTransitionsThroughAllPrimaryStates() {
        var state: CallScreeningState = CallScreeningState.Ringing

        val events = listOf(
            ScreeningEvent.AnswerForScreening to CallScreeningState.Answering,
            ScreeningEvent.CallActive to CallScreeningState.Greeting,
            ScreeningEvent.GreetingFinished to CallScreeningState.Listening,
            ScreeningEvent.UtteranceCaptured to CallScreeningState.Thinking,
            ScreeningEvent.ResponseStarted to CallScreeningState.Speaking,
            ScreeningEvent.ResponseFinished to CallScreeningState.Listening,
            ScreeningEvent.EndCall to CallScreeningState.Ending,
            ScreeningEvent.SaveCompleted to CallScreeningState.Saved
        )

        for ((event, expected) in events) {
            val result = CallScreeningTransitionTable.apply(state, event)
            assertTrue("Expected $state + $event to succeed: ${result.reason}", result.accepted)
            assertEquals(expected, result.next)
            state = result.next
        }
    }

    @Test
    fun bargeInTransitionsFromSpeakingToListening() {
        val result = CallScreeningTransitionTable.apply(
            CallScreeningState.Speaking,
            ScreeningEvent.BargeIn
        )
        assertTrue(result.accepted)
        assertEquals(CallScreeningState.Listening, result.next)
    }

    @Test
    fun takeOverAllowedDuringActiveScreeningStates() {
        val activeStates = listOf(
            CallScreeningState.Answering,
            CallScreeningState.Greeting,
            CallScreeningState.Listening,
            CallScreeningState.Thinking,
            CallScreeningState.Speaking
        )
        for (state in activeStates) {
            val result = CallScreeningTransitionTable.apply(state, ScreeningEvent.TakeOver)
            assertTrue("TakeOver should be accepted from $state", result.accepted)
            assertEquals(CallScreeningState.Takeover, result.next)
        }
    }

    @Test
    fun scamDetectedTransitionsToScamBlockedDuringScreening() {
        val screenable = listOf(
            CallScreeningState.Greeting,
            CallScreeningState.Listening,
            CallScreeningState.Thinking,
            CallScreeningState.Speaking
        )
        for (state in screenable) {
            val result = CallScreeningTransitionTable.apply(state, ScreeningEvent.ScamDetected)
            assertTrue("ScamDetected should be accepted from $state", result.accepted)
            assertEquals(CallScreeningState.ScamBlocked, result.next)
        }
    }

    @Test
    fun scamBlockReducerSetsScamCategoryAndBlockedStateForSimulatorPaths() {
        val result = ScamBlockStateReducer.apply(CallScreeningState.Listening)

        assertEquals(CallScreeningState.ScamBlocked, result.state)
        assertEquals(CallCategory.SCAM, result.category)
    }

    @Test
    fun terminalStatesRejectFurtherScreeningEventsExceptSaveOrEndWhereDefined() {
        val savedAttempt = CallScreeningTransitionTable.apply(
            CallScreeningState.Saved,
            ScreeningEvent.UtteranceCaptured
        )
        assertFalse(savedAttempt.accepted)
        assertEquals(CallScreeningState.Saved, savedAttempt.next)

        val blockedAttempt = CallScreeningTransitionTable.apply(
            CallScreeningState.ScamBlocked,
            ScreeningEvent.ResponseStarted
        )
        assertFalse(blockedAttempt.accepted)
        assertEquals(CallScreeningState.ScamBlocked, blockedAttempt.next)
    }

    @Test
    fun invalidTransitionsAreRejectedAndPreserveCurrentState() {
        val result = CallScreeningTransitionTable.apply(
            CallScreeningState.Ringing,
            ScreeningEvent.GreetingFinished
        )
        assertFalse(result.accepted)
        assertEquals(CallScreeningState.Ringing, result.next)
    }
}
