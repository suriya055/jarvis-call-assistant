package com.surya.jarvis.call

import com.surya.jarvis.cloud.CallCategory

/**
 * Call screening state machine with an explicit transition table.
 * RINGING -> ANSWERING -> GREETING -> LISTENING <-> THINKING <-> SPEAKING -> ENDING -> SAVED
 * Side states: TAKEOVER and SCAM_BLOCKED.
 */
sealed class CallScreeningState(val label: String) {
    data object Ringing : CallScreeningState("RINGING")
    data object Answering : CallScreeningState("ANSWERING")
    data object Greeting : CallScreeningState("GREETING")
    data object Listening : CallScreeningState("LISTENING")
    data object Thinking : CallScreeningState("THINKING")
    data object Speaking : CallScreeningState("SPEAKING")
    data object Ending : CallScreeningState("ENDING")
    data object Saved : CallScreeningState("SAVED")
    data object Takeover : CallScreeningState("TAKEOVER")
    data object ScamBlocked : CallScreeningState("SCAM_BLOCKED")
}

sealed class ScreeningEvent(val name: String) {
    data object AnswerForScreening : ScreeningEvent("AnswerForScreening")
    data object CallActive : ScreeningEvent("CallActive")
    data object GreetingFinished : ScreeningEvent("GreetingFinished")
    data object UtteranceCaptured : ScreeningEvent("UtteranceCaptured")
    data object ResponseStarted : ScreeningEvent("ResponseStarted")
    data object ResponseFinished : ScreeningEvent("ResponseFinished")
    data object BargeIn : ScreeningEvent("BargeIn")
    data object EndCall : ScreeningEvent("EndCall")
    data object SaveCompleted : ScreeningEvent("SaveCompleted")
    data object TakeOver : ScreeningEvent("TakeOver")
    data object ScamDetected : ScreeningEvent("ScamDetected")
}

data class TransitionResult(
    val accepted: Boolean,
    val previous: CallScreeningState,
    val next: CallScreeningState,
    val event: ScreeningEvent,
    val reason: String
)

object CallScreeningTransitionTable {

    fun transition(current: CallScreeningState, event: ScreeningEvent): CallScreeningState? {
        return when (current) {
            CallScreeningState.Ringing -> when (event) {
                ScreeningEvent.AnswerForScreening -> CallScreeningState.Answering
                ScreeningEvent.TakeOver -> CallScreeningState.Takeover
                ScreeningEvent.EndCall -> CallScreeningState.Ending
                else -> null
            }

            CallScreeningState.Answering -> when (event) {
                ScreeningEvent.CallActive -> CallScreeningState.Greeting
                ScreeningEvent.TakeOver -> CallScreeningState.Takeover
                ScreeningEvent.EndCall -> CallScreeningState.Ending
                else -> null
            }

            CallScreeningState.Greeting -> when (event) {
                ScreeningEvent.GreetingFinished -> CallScreeningState.Listening
                ScreeningEvent.BargeIn -> CallScreeningState.Listening
                ScreeningEvent.ScamDetected -> CallScreeningState.ScamBlocked
                ScreeningEvent.TakeOver -> CallScreeningState.Takeover
                ScreeningEvent.EndCall -> CallScreeningState.Ending
                else -> null
            }

            CallScreeningState.Listening -> when (event) {
                ScreeningEvent.UtteranceCaptured -> CallScreeningState.Thinking
                ScreeningEvent.ResponseStarted -> CallScreeningState.Speaking
                ScreeningEvent.ScamDetected -> CallScreeningState.ScamBlocked
                ScreeningEvent.TakeOver -> CallScreeningState.Takeover
                ScreeningEvent.EndCall -> CallScreeningState.Ending
                else -> null
            }

            CallScreeningState.Thinking -> when (event) {
                ScreeningEvent.ResponseStarted -> CallScreeningState.Speaking
                ScreeningEvent.ResponseFinished -> CallScreeningState.Listening
                ScreeningEvent.ScamDetected -> CallScreeningState.ScamBlocked
                ScreeningEvent.TakeOver -> CallScreeningState.Takeover
                ScreeningEvent.EndCall -> CallScreeningState.Ending
                else -> null
            }

            CallScreeningState.Speaking -> when (event) {
                ScreeningEvent.ResponseFinished -> CallScreeningState.Listening
                ScreeningEvent.BargeIn -> CallScreeningState.Listening
                ScreeningEvent.ScamDetected -> CallScreeningState.ScamBlocked
                ScreeningEvent.TakeOver -> CallScreeningState.Takeover
                ScreeningEvent.EndCall -> CallScreeningState.Ending
                else -> null
            }

            CallScreeningState.ScamBlocked -> when (event) {
                ScreeningEvent.EndCall -> CallScreeningState.Ending
                ScreeningEvent.TakeOver -> CallScreeningState.Takeover
                else -> null
            }

            CallScreeningState.Ending -> when (event) {
                ScreeningEvent.SaveCompleted -> CallScreeningState.Saved
                else -> null
            }

            CallScreeningState.Takeover -> when (event) {
                ScreeningEvent.EndCall -> CallScreeningState.Ending
                else -> null
            }

            CallScreeningState.Saved -> null
        }
    }

    fun apply(current: CallScreeningState, event: ScreeningEvent): TransitionResult {
        val next = transition(current, event)
        return if (next != null) {
            TransitionResult(
                accepted = true,
                previous = current,
                next = next,
                event = event,
                reason = "${current.label} + ${event.name} -> ${next.label}"
            )
        } else {
            TransitionResult(
                accepted = false,
                previous = current,
                next = current,
                event = event,
                reason = "Rejected invalid transition: ${current.label} + ${event.name}"
            )
        }
    }

}

data class ScamBlockState(
    val state: CallScreeningState,
    val category: CallCategory,
    val accepted: Boolean
)

object ScamBlockStateReducer {
    fun apply(current: CallScreeningState): ScamBlockState {
        val transition = CallScreeningTransitionTable.apply(current, ScreeningEvent.ScamDetected)
        return ScamBlockState(
            state = transition.next,
            category = CallCategory.SCAM,
            accepted = transition.accepted
        )
    }
}
