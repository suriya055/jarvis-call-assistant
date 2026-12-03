package com.surya.jarvis

import com.surya.jarvis.call.CallScreeningState
import com.surya.jarvis.cloud.CallCategory
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.ScriptedCallSimulator
import com.surya.jarvis.security.ScamGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScriptedScenarioTest {

    @Test
    fun allTwentyScriptedScenariosReachExpectedCategoryWithoutFalseScamHangup() {
        val scenarios = ScriptedCallSimulator.TWENTY_SCENARIOS
        assertEquals(20, scenarios.size)

        for (sc in scenarios) {
            val sim = ScriptedCallSimulator(mode = sc.mode)
            sim.startFromRinging()
            val out = sim.processCallerTurn(sc.callerLine, isFinal = true, nowMs = 1000L)

            assertEquals("Scenario ${sc.id} category mismatch", sc.expectedCategory, out.category)
            assertFalse("Scenario ${sc.id} should not trigger scam hangup", out.shouldHangUp)
            assertEquals(CallScreeningState.Listening, out.state)
            assertNotNull("Scenario ${sc.id} should produce Jarvis reply", out.jarvisReply)
        }
    }

    @Test
    fun scriptedScamScenarioPausesOnPartialThenBlocksAndRequestsHangup() {
        val sim = ScriptedCallSimulator(mode = GreetingMode.DEFAULT)
        sim.startFromRinging()

        val partial = sim.processCallerTurn(
            "sir please share your six digit otp right now",
            isFinal = false,
            nowMs = 1000L
        )
        assertEquals(CallCategory.SCAM, partial.category)
        assertEquals(ScamGuard.Action.PAUSE_AND_WARN, partial.scamResult.action)
        assertFalse(partial.shouldHangUp)

        val finalStep = sim.processCallerTurn(
            "sir please share your six digit otp right now",
            isFinal = true,
            nowMs = 1300L
        )
        assertEquals(CallCategory.SCAM, finalStep.category)
        assertEquals(CallScreeningState.ScamBlocked, finalStep.state)
        assertEquals(ScamGuard.Action.CONFIRM_SCAM_HANGUP, finalStep.scamResult.action)
        assertTrue(finalStep.shouldHangUp)
        assertNotNull(finalStep.jarvisReply)
    }
}
