package com.surya.jarvis.cloud

import com.surya.jarvis.call.CallScreeningState
import com.surya.jarvis.call.CallScreeningTransitionTable
import com.surya.jarvis.call.ScreeningEvent
import com.surya.jarvis.security.ScamGuard

/**
 * Deterministic text-only screening engine simulator for offline validation and the 20-call suite.
 */
class ScriptedCallSimulator(
    private val mode: GreetingMode = GreetingMode.DEFAULT,
    customKeywords: List<String> = emptyList()
) {
    data class StepOutput(
        val state: CallScreeningState,
        val category: CallCategory,
        val scamResult: ScamGuard.DetectionResult,
        val jarvisReply: String?,
        val shouldHangUp: Boolean
    )

    val scamGuard = ScamGuard(customKeywords)
    var state: CallScreeningState = CallScreeningState.Listening
        private set
    var category: CallCategory = CallCategory.UNKNOWN
        private set

    fun startFromRinging() {
        state = CallScreeningState.Ringing
        state = CallScreeningTransitionTable.apply(state, ScreeningEvent.AnswerForScreening).next
        state = CallScreeningTransitionTable.apply(state, ScreeningEvent.CallActive).next
        state = CallScreeningTransitionTable.apply(state, ScreeningEvent.GreetingFinished).next
    }

    fun processCallerTurn(
        transcript: String,
        isFinal: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ): StepOutput {
        val scam = scamGuard.evaluate(transcript, isFinal = isFinal, mode = mode, nowMs = nowMs)
        if (scam.action == ScamGuard.Action.CONFIRM_SCAM_HANGUP) {
            category = CallCategory.SCAM
            state = CallScreeningTransitionTable.apply(state, ScreeningEvent.ScamDetected).next
            return StepOutput(
                state = state,
                category = category,
                scamResult = scam,
                jarvisReply = "I cannot share sensitive details or continue this call. Goodbye.",
                shouldHangUp = true
            )
        }
        if (scam.action == ScamGuard.Action.PAUSE_AND_WARN) {
            category = CallCategory.SCAM
            return StepOutput(
                state = state,
                category = category,
                scamResult = scam,
                jarvisReply = null,
                shouldHangUp = false
            )
        }

        if (isFinal) {
            state = CallScreeningTransitionTable.apply(state, ScreeningEvent.UtteranceCaptured).next
            val inferred = inferCategory(transcript)
            if (inferred != CallCategory.UNKNOWN) {
                category = inferred
            }
            state = CallScreeningTransitionTable.apply(state, ScreeningEvent.ResponseStarted).next
            val reply = buildOfflineReply(category, mode)
            state = CallScreeningTransitionTable.apply(state, ScreeningEvent.ResponseFinished).next
            return StepOutput(
                state = state,
                category = category,
                scamResult = scam,
                jarvisReply = reply,
                shouldHangUp = false
            )
        }

        return StepOutput(state, category, scam, null, false)
    }

    companion object {
        data class ScriptedScenario(
            val id: Int,
            val callerLine: String,
            val expectedCategory: CallCategory,
            val mode: GreetingMode = GreetingMode.DEFAULT
        )

        val TWENTY_SCENARIOS: List<ScriptedScenario> = listOf(
            ScriptedScenario(1, "Hi Swiggy delivery boy here I have your food order at the gate", CallCategory.DELIVERY, GreetingMode.DELIVERY),
            ScriptedScenario(2, "Amazon courier sir where should I leave this parcel", CallCategory.DELIVERY, GreetingMode.DELIVERY),
            ScriptedScenario(3, "Zomato order outside apartment main gate", CallCategory.DELIVERY),
            ScriptedScenario(4, "BlueDart courier delivery package for Surya", CallCategory.DELIVERY),
            ScriptedScenario(5, "Flipkart delivery agent reached your street", CallCategory.DELIVERY),
            ScriptedScenario(6, "Hi this is Karthik from college checking if you are free tonight", CallCategory.PERSONAL),
            ScriptedScenario(7, "Hey Surya amma asked you to call back when free", CallCategory.PERSONAL),
            ScriptedScenario(8, "Hi this is Ramesh your cousin calling about Sunday lunch", CallCategory.PERSONAL),
            ScriptedScenario(9, "Hey bro reached home safely just letting you know", CallCategory.PERSONAL),
            ScriptedScenario(10, "Hi auntie called from home please ring her back", CallCategory.PERSONAL),
            ScriptedScenario(11, "Calling from HR regarding your software engineer interview schedule", CallCategory.BUSINESS),
            ScriptedScenario(12, "This is Priya from Acme Corp about tomorrow's client meeting", CallCategory.BUSINESS, GreetingMode.IN_MEETING),
            ScriptedScenario(13, "Hi calling from clinic to confirm your dental appointment", CallCategory.BUSINESS),
            ScriptedScenario(14, "Hello this is the bank relationship manager about your housing loan file", CallCategory.BUSINESS),
            ScriptedScenario(15, "Calling from IT support regarding your office laptop ticket", CallCategory.BUSINESS),
            ScriptedScenario(16, "Sir congratulations you have a preapproved personal loan offer at low interest", CallCategory.SPAM, GreetingMode.ANTI_SPAM),
            ScriptedScenario(17, "Lifetime free credit card upgrade available today sir", CallCategory.SPAM),
            ScriptedScenario(18, "We are calling about term life insurance investment plan", CallCategory.SPAM),
            ScriptedScenario(19, "Special real estate plot investment discount in Chennai", CallCategory.SPAM),
            ScriptedScenario(20, "Instant business loan sanction with zero collateral today", CallCategory.SPAM)
        )

        fun inferCategory(text: String): CallCategory {
            val l = text.lowercase()
            return when {
                listOf("swiggy", "zomato", "amazon", "flipkart", "bluedart", "courier", "delivery", "parcel", "order", "rider").any { it in l } ->
                    CallCategory.DELIVERY
                listOf("personal loan", "credit card", "insurance", "investment plan", "real estate", "preapproved", "loan offer", "loan sanction", "telemarket").any { it in l } ->
                    CallCategory.SPAM
                listOf("interview", "hr", "client", "meeting", "appointment", "clinic", "office", "laptop", "manager", "corp").any { it in l } ->
                    CallCategory.BUSINESS
                listOf("amma", "cousin", "college", "bro", "auntie", "home", "lunch", "free tonight", "mom", "dad").any { it in l } ->
                    CallCategory.PERSONAL
                else -> CallCategory.UNKNOWN
            }
        }

        private fun buildOfflineReply(category: CallCategory, mode: GreetingMode): String {
            return when {
                category == CallCategory.DELIVERY || mode == GreetingMode.DELIVERY ->
                    "Please leave the parcel at the gate with security. Thank you."
                category == CallCategory.SPAM || mode == GreetingMode.ANTI_SPAM ->
                    "No thank you, not interested. Please do not call again."
                mode == GreetingMode.IN_MEETING ->
                    "Surya is in a meeting right now. I will pass your message along."
                else ->
                    "Thank you, I will pass this message to Surya."
            }
        }
    }
}
