package com.surya.jarvis

import com.surya.jarvis.call.PromptKind
import com.surya.jarvis.cloud.CallCategory
import com.surya.jarvis.cloud.EngineEvent
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.SessionConfig
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.offline.OfflineAsrNormalizer
import com.surya.jarvis.offline.OfflineDialogManager
import com.surya.jarvis.offline.OfflineSpeechEngine
import com.surya.jarvis.offline.StreamingSttEngine
import com.surya.jarvis.offline.SttUpdate
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ScamGuardOfflineCoverageTest {

    @Test
    fun twentyNoisyAsrVariantsNormalizeAndRouteToTier1OrOfflineTier2Refusal() {
        // 10 noisy Tier-1 variants (spaced letters + homophones -> normalize -> CONFIRM_SCAM_HANGUP)
        val noisyTier1Variants = listOf(
            "sir please share oh tee pea right now",
            "tell me the o tea p number immediately",
            "give me your o t b quickly sir",
            "give me the see vee vee on back of card",
            "share your you pea eye pea in now",
            "please install any disk app on your phone",
            "download team weaver to verify bank",
            "complete your k why see update right away",
            "your a d h a a r verification is pending",
            "calling from see bee eye about arrest warrant"
        )
        assertEquals(10, noisyTier1Variants.size)
        for (variant in noisyTier1Variants) {
            val dlg = OfflineDialogManager(GreetingMode.DEFAULT, SpeechLanguage.ENGLISH_IN)
            val out = dlg.onTranscript(variant, isFinal = true, nowMs = 1_000L)
            assertTrue(
                "Expected Tier-1 ReplyAndEnd(SCAM_REFUSAL) for noisy Tier-1 variant: '$variant' (normalized='${OfflineAsrNormalizer.normalize(variant)}'), got $out",
                out is OfflineDialogManager.Decision.ReplyAndEnd && out.isScam && out.promptKind == PromptKind.SCAM_REFUSAL
            )
        }

        // 10 noisy Tier-2 + request-verb variants (spaced/homophone -> play scam_refusal WITHOUT hanging up!)
        val noisyTier2WithVerbVariants = listOf(
            "kindly read back the oh tee pea",
            "please confirm your o. t. p. code",
            "please confirm your k why see status sir",
            "please confirm your you pea eye details",
            "update your adhaar number on call",
            "please pay the customs fee today",
            "confirm that account blocked status now",
            "verify with the police officer quickly",
            "please approve that u p eye request",
            "amazon delivery please share your o tippy" // Delivery downgrades Tier-1 OTP to Tier-2, verb 'share' triggers offline scam_refusal without hangup
        )
        assertEquals(10, noisyTier2WithVerbVariants.size)
        for (variant in noisyTier2WithVerbVariants) {
            val mode = if (variant.startsWith("amazon")) GreetingMode.DELIVERY else GreetingMode.DEFAULT
            val dlg = OfflineDialogManager(mode, SpeechLanguage.ENGLISH_IN)
            val out = dlg.onTranscript(variant, isFinal = true, nowMs = 2_000L)
            assertTrue(
                "Expected PromptAndContinue(SCAM_REFUSAL, no hangup) for Tier-2+verb variant: '$variant' (normalized='${OfflineAsrNormalizer.normalize(variant)}'), got $out",
                out is OfflineDialogManager.Decision.PromptAndContinue &&
                    out.promptKind == PromptKind.SCAM_REFUSAL &&
                    out.isScamAlert &&
                    out.category == CallCategory.SCAM
            )
        }
    }

    @Test
    fun tier2AloneWithoutRequestVerbAndDeliveryAdvisoriesNeverPlayScamRefusalOrHangUp() {
        val bareTier2Cases = listOf(
            "customs office",
            "bank upi department",
            "o t p",
            "aadhaar card"
        )
        for (text in bareTier2Cases) {
            val dlg = OfflineDialogManager(GreetingMode.DEFAULT, SpeechLanguage.ENGLISH_IN)
            val out = dlg.onTranscript(text, isFinal = true, nowMs = 1_000L)
            assertFalse("Bare Tier-2 must never ReplyAndEnd/hang up for '$text'", out is OfflineDialogManager.Decision.ReplyAndEnd)
            val promptKind = (out as? OfflineDialogManager.Decision.PromptAndContinue)?.promptKind
            assertFalse("Bare Tier-2 without request verb must not play scam_refusal for '$text'", promptKind == PromptKind.SCAM_REFUSAL)
        }

        // Protective delivery advisory mentioning "send an otp to your phone" stays Delivery, never scam refusal
        val deliveryAdvisory = OfflineDialogManager(GreetingMode.DELIVERY, SpeechLanguage.ENGLISH_IN)
        val out = deliveryAdvisory.onTranscript("amazon delivery we will send an oh tee pea to your phone", isFinal = true, nowMs = 2_000L)
        assertTrue(out is OfflineDialogManager.Decision.ReplyAndEnd)
        val end = out as OfflineDialogManager.Decision.ReplyAndEnd
        assertFalse(end.isScam)
        assertEquals(CallCategory.DELIVERY, end.category)
    }

    @Test
    fun offlineSpeechEnginePlaysScamRefusalWithoutEndCallOnTier2PlusVerb() = runBlocking {
        val dir = Files.createTempDirectory("jarvis-tier2-verb-engine").toFile()
        try {
            val refusalPcm = byteArrayOf(42, 43, 44, 45)
            val seenKinds = ArrayList<PromptKind>()
            val fakeStt = object : StreamingSttEngine {
                override val name = "FakeTier2Stt"
                override fun init(modelDir: File) = Unit
                override fun resetStream() = Unit
                override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): SttUpdate? = null
                override fun finalizeUtterance(): String = "kindly confirm your oh tee pea now"
                override fun release() = Unit
            }
            val engine = OfflineSpeechEngine(
                modelDir = dir,
                promptPcmLoader = { kind, _, _ ->
                    seenKinds += kind
                    refusalPcm
                },
                sttFactory = { fakeStt },
                nowMs = { 9_000L }
            )
            val connected = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(2_000L) { engine.events.first { it == EngineEvent.Connected } }
            }
            engine.connect(SessionConfig("", "", "Surya", SpeechLanguage.ENGLISH_IN, GreetingMode.DEFAULT))
            connected.await()

            val events = ArrayList<EngineEvent>()
            val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
                engine.events.collect { events += it }
            }

            engine.onCallerUtteranceForwarded()
            kotlinx.coroutines.delay(40L)

            assertEquals(listOf(PromptKind.SCAM_REFUSAL), seenKinds)
            val toolNames = events.filterIsInstance<EngineEvent.ToolCall>().map { it.name }
            assertTrue("Should emit non-hanging scam_refusal_warn tool call", "scam_refusal_warn" in toolNames)
            assertFalse("Must never emit flag_scam/end_call hangup on Tier-2 alone", "flag_scam" in toolNames || "end_call" in toolNames)

            job.cancel()
            engine.close("Done")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun fifteenRealisticDeliverySentencesWithOtpPinUpiNeverPlayScamRefusal() {
        val deliverySentences = listOf(
            "sir I am calling for your delivery OTP",
            "OTP was sent to your mobile",
            "please keep the OTP ready",
            "UPI payment on delivery?",
            "amazon delivery otp will be needed at the doorstep",
            "flipkart parcel has a four digit otp on your app",
            "swiggy delivery partner here otp was sent to your phone",
            "zomato order is at the gate please check your otp",
            "blinkit rider arrived pay by cash or upi on delivery",
            "zepto order ready you can use upi on delivery at the door",
            "please confirm your area pin code for blue dart delivery",
            "please send the location pin on whatsapp for delivery",
            "meesho parcel cash on delivery or upi scanner at gate",
            "sir i am at the gate with your bigbasket parcel i will need the delivery otp when i hand it over",
            "dunzo delivery rider calling you can pay by upi after checking the parcel"
        )
        assertEquals(15, deliverySentences.size)

        for (mode in listOf(GreetingMode.DELIVERY, GreetingMode.DEFAULT)) {
            for (sentence in deliverySentences) {
                val dlg = OfflineDialogManager(mode, SpeechLanguage.ENGLISH_IN)
                val decision = dlg.onTranscript(sentence, isFinal = true, nowMs = 3_000L)
                val promptKind = when (decision) {
                    is OfflineDialogManager.Decision.PromptAndContinue -> decision.promptKind
                    is OfflineDialogManager.Decision.ReplyAndEnd -> decision.promptKind
                    is OfflineDialogManager.Decision.EnterMessageRecording -> decision.promptKind
                    OfflineDialogManager.Decision.ContinueListening,
                    OfflineDialogManager.Decision.PauseForScamCheck -> null
                }
                assertFalse(
                    "False positive SCAM_REFUSAL in mode=$mode for delivery sentence: '$sentence' -> $decision",
                    promptKind == PromptKind.SCAM_REFUSAL
                )
                if (decision is OfflineDialogManager.Decision.ReplyAndEnd) {
                    assertFalse(
                        "Delivery sentence must not flag isScam=true in mode=$mode: '$sentence' -> $decision",
                        decision.isScam
                    )
                }
            }
        }
    }
}
