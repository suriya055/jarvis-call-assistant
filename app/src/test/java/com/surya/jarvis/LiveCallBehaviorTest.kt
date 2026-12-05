package com.surya.jarvis

import com.surya.jarvis.call.BargeInAudioBuffer
import com.surya.jarvis.call.CallerAudioGate
import com.surya.jarvis.call.EndCallPlaybackPolicy
import com.surya.jarvis.call.EndCallSequence
import com.surya.jarvis.call.LiveCallCategoryClassifier
import com.surya.jarvis.call.LocalCallSummary
import com.surya.jarvis.call.PhoneNumberMask
import com.surya.jarvis.cloud.CallCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveCallBehaviorTest {

    @Test
    fun callerAudioIsFullDuplexByDefaultAndOptionalGateBlocksDuringPlayback() {
        assertTrue(
            CallerAudioGate.shouldForward(
                gateEnabled = false,
                jarvisSpeaking = true,
                playerWriting = true
            )
        )
        assertFalse(
            CallerAudioGate.shouldForward(
                gateEnabled = true,
                jarvisSpeaking = true,
                playerWriting = true
            )
        )
        assertTrue(
            CallerAudioGate.shouldForward(
                gateEnabled = true,
                jarvisSpeaking = false,
                playerWriting = false
            )
        )
    }

    @Test
    fun bargeInFlushIncludesBufferedOnsetAndConfirmingFrames() {
        val buffer = BargeInAudioBuffer(maxFrames = 20)
        val onset = byteArrayOf(1, 2)
        val confirming = byteArrayOf(3, 4)
        val fakeEngineFrames = mutableListOf<List<Byte>>()
        val sendToFakeEngine: (ByteArray) -> Boolean = {
            fakeEngineFrames += it.toList()
            true
        }

        CallerAudioGate.forwardFrame(
            onset, true, true, true, false, buffer, sendToFakeEngine
        )
        CallerAudioGate.forwardFrame(
            confirming, true, true, true, true, buffer, sendToFakeEngine
        )
        assertEquals(listOf(onset.toList(), confirming.toList()), fakeEngineFrames)
        assertTrue(buffer.drain().isEmpty())
    }

    @Test
    fun fakeEngineReceivesCallerAudioDuringPlaybackWhenGateIsOffOnly() {
        val fakeEngineFrames = mutableListOf<List<Byte>>()
        val buffer = BargeInAudioBuffer(maxFrames = 20)
        val frame = byteArrayOf(7, 8)
        val sendToFakeEngine: (ByteArray) -> Boolean = {
            fakeEngineFrames += it.toList()
            true
        }

        CallerAudioGate.forwardFrame(
            frame, false, true, true, false, buffer, sendToFakeEngine
        )
        assertEquals(listOf(frame.toList()), fakeEngineFrames)

        fakeEngineFrames.clear()
        CallerAudioGate.forwardFrame(
            frame, true, true, true, false, buffer, sendToFakeEngine
        )
        assertTrue(fakeEngineFrames.isEmpty())
    }

    @Test
    fun localCategoryClassifierCoversFifteenRepresentativeCallerLines() {
        val examples = listOf(
            "Swiggy delivery at the gate" to CallCategory.DELIVERY,
            "Amazon parcel for this address" to CallCategory.DELIVERY,
            "I am the courier with your order" to CallCategory.DELIVERY,
            "Zomato rider has arrived" to CallCategory.DELIVERY,
            "Flipkart package delivery" to CallCategory.DELIVERY,
            "Your OTP is needed for UPI approval" to CallCategory.SCAM,
            "Tell me your bank PIN" to CallCategory.SCAM,
            "Install AnyDesk for account verification" to CallCategory.SCAM,
            "Calling from HR about your interview" to CallCategory.BUSINESS,
            "The clinic is confirming your appointment" to CallCategory.BUSINESS,
            "This is your cousin calling about lunch" to CallCategory.PERSONAL,
            "Your college friend is calling" to CallCategory.PERSONAL,
            "Pre-approved personal loan offer" to CallCategory.SPAM,
            "Free credit card and insurance offer" to CallCategory.SPAM,
            "Calling from the bank about a loan" to CallCategory.BUSINESS
        )

        examples.forEach { (text, expected) ->
            assertEquals(text, expected, LiveCallCategoryClassifier.classify(text))
        }
    }

    @Test
    fun localSummaryIsOneLineAndUsesTheDetectedCategory() {
        val summary = LocalCallSummary.create(
            CallCategory.DELIVERY,
            listOf("Swiggy delivery at the gate", "Please call me back")
        )
        assertTrue(summary.startsWith("Delivery:"))
        assertFalse(summary.contains('\n'))
        assertTrue(summary.length <= 180)
    }

    @Test
    fun cachedGoodbyeWaitUsesClipDurationPlusFifteenHundredMilliseconds() {
        assertEquals(
            5_591L,
            EndCallPlaybackPolicy.cachedGoodbyeTimeoutMs(samples = 65_455, sampleRateHz = 16_000)
        )
    }

    @Test
    fun endCallWaitsForTurnCompleteAndFakePlayerDrainBeforeCachedGoodbye() {
        val sequence = EndCallSequence()
        val player = FakePlayer(sequence)
        sequence.onModelAudioQueued()
        sequence.onTurnComplete("Thank you, have a good day.", atMs = 1_000L)

        assertEquals(EndCallSequence.State.WAITING_FOR_MODEL_DRAIN, sequence.state)
        player.drain(atMs = 1_200L)
        assertEquals(EndCallSequence.State.WAITING_FOR_CALLER_SILENCE, sequence.state)
        assertFalse(sequence.startCachedGoodbye())
        assertFalse(sequence.shouldHangUp(nowMs = 4_199L))
        assertTrue(sequence.shouldHangUp(nowMs = 4_200L))
    }

    @Test
    fun endCallUsesCachedGoodbyeOnlyAfterModelTurnWhenModelDidNotSayGoodbye() {
        val sequence = EndCallSequence()
        val player = FakePlayer(sequence)
        sequence.onModelAudioQueued()
        sequence.onTurnComplete("Please leave the parcel at the gate.", atMs = 1_000L)
        assertEquals(EndCallSequence.State.WAITING_FOR_MODEL_DRAIN, sequence.state)
        player.drain(atMs = 1_200L)
        assertEquals(EndCallSequence.State.PLAY_CACHED_GOODBYE, sequence.state)
        assertTrue(sequence.startCachedGoodbye())
        assertFalse(sequence.startCachedGoodbye())
        assertEquals(EndCallSequence.State.WAITING_FOR_CACHED_DRAIN, sequence.state)
        sequence.onPlaybackDrained(atMs = 2_000L)
        assertEquals(EndCallSequence.State.WAITING_FOR_CALLER_SILENCE, sequence.state)

        sequence.onCallerSpeech()
        assertEquals(EndCallSequence.State.CANCELLED, sequence.state)
        assertFalse(sequence.shouldHangUp(nowMs = 10_000L))
    }

    @Test
    fun cachedGoodbyeDrainTimeoutUsesClipLengthAndStillWaitsForCallerSilence() {
        val sequence = EndCallSequence()
        sequence.onTurnComplete("Thank you.", atMs = 1_000L)
        assertTrue(sequence.startCachedGoodbye())

        val timeoutMs = EndCallPlaybackPolicy.cachedGoodbyeTimeoutMs(65_455)
        assertEquals(5_591L, timeoutMs)
        sequence.onPlaybackDrainTimeout(1_000L + timeoutMs)
        assertFalse(sequence.shouldHangUp(1_000L + timeoutMs + 2_999L))
        assertTrue(sequence.shouldHangUp(1_000L + timeoutMs + 3_000L))
    }

    @Test
    fun phoneNumberMaskKeepsOnlyTheLastTwoDigits() {
        val number = "+91 " + "98765" + " 43210"
        assertEquals("******10", PhoneNumberMask.maskNumber(number))
        assertEquals("call 2026-12-05", PhoneNumberMask.maskText("call 2026-12-05"))
    }

    private class FakePlayer(private val sequence: EndCallSequence) {
        fun drain(atMs: Long) = sequence.onPlaybackDrained(atMs)
    }
}
