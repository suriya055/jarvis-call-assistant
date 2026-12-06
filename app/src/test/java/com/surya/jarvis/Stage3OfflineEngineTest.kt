package com.surya.jarvis

import com.surya.jarvis.audio.AudioConfig
import com.surya.jarvis.audio.EnergyVad
import com.surya.jarvis.call.EndCallSequence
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
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.sin

class Stage3OfflineEngineTest {

    @Test
    fun asrNormalizerFixesSpacedAcronymsAndBrandArtifacts() {
        assertEquals(
            "please share your otp for upi pin verification",
            OfflineAsrNormalizer.normalize("please share your o t p for u p i p i n verification")
        )
        assertEquals(
            "install anydesk for kyc aadhaar update",
            OfflineAsrNormalizer.normalize("install any desk for k y c adhaar update")
        )
        assertEquals(
            "swiggy delivery at the gate",
            OfflineAsrNormalizer.normalize("swigy delivery at the gate")
        )
    }

    @Test
    fun dialogManagerExtractsSlotsHandlesAsrNoiseAndDetectsScamsWithoutFalsePositives() {
        val delivery = OfflineDialogManager(GreetingMode.DELIVERY, SpeechLanguage.AUTO)
        val delivOut = delivery.onTranscript("hi this is Ramesh calling from swigy delivery at gate", isFinal = true, nowMs = 1_000L)
        assertTrue(delivOut is OfflineDialogManager.Decision.ReplyAndEnd)
        val end = delivOut as OfflineDialogManager.Decision.ReplyAndEnd
        assertEquals(CallCategory.DELIVERY, end.category)
        assertEquals(PromptKind.GOODBYE, end.promptKind)
        assertFalse(end.isScam)
        assertTrue(end.summary.contains("Ramesh"))
        assertTrue(end.summary.contains("Swiggy"))

        // ASR-spaced scam attempt -> pause on partial, block on final
        val scam = OfflineDialogManager(GreetingMode.DEFAULT, SpeechLanguage.ENGLISH_IN)
        val partial = scam.onTranscript("sir share your o t p right now", isFinal = false, nowMs = 1_000L)
        assertEquals(OfflineDialogManager.Decision.PauseForScamCheck, partial)
        val finalScam = scam.onTranscript("sir share your o t p right now", isFinal = true, nowMs = 1_200L)
        assertTrue(finalScam is OfflineDialogManager.Decision.ReplyAndEnd)
        val scamEnd = finalScam as OfflineDialogManager.Decision.ReplyAndEnd
        assertTrue(scamEnd.isScam)
        assertEquals(PromptKind.SCAM_REFUSAL, scamEnd.promptKind)
        assertEquals(CallCategory.SCAM, scamEnd.category)

        // Delivery advisory mention ("we will send an otp to your phone") must NOT trigger scam block
        val safeDelivery = OfflineDialogManager(GreetingMode.DELIVERY, SpeechLanguage.ENGLISH_IN)
        val safeOut = safeDelivery.onTranscript("amazon delivery we will send an o t p to your phone", isFinal = true, nowMs = 2_000L)
        assertTrue(safeOut is OfflineDialogManager.Decision.ReplyAndEnd)
        assertFalse((safeOut as OfflineDialogManager.Decision.ReplyAndEnd).isScam)
        assertEquals(CallCategory.DELIVERY, safeOut.category)
    }

    @Test
    fun dialogManagerPromptsOnceOnUnclearFillerThenClosesCleanly() {
        val dlg = OfflineDialogManager(GreetingMode.DEFAULT, SpeechLanguage.ENGLISH_IN)
        val turn1 = dlg.onTranscript("hello?", isFinal = true, nowMs = 1_000L)
        assertTrue(turn1 is OfflineDialogManager.Decision.PromptAndContinue)
        assertEquals(PromptKind.STILL_THERE, (turn1 as OfflineDialogManager.Decision.PromptAndContinue).promptKind)

        val turn2 = dlg.onTranscript("", isFinal = true, nowMs = 4_000L)
        assertTrue(turn2 is OfflineDialogManager.Decision.ReplyAndEnd)
        assertEquals(PromptKind.GOODBYE_PLAIN, (turn2 as OfflineDialogManager.Decision.ReplyAndEnd).promptKind)
    }

    @Test
    fun audioPipelineDrivesEnergyVadIntoOfflineEngineAndCompletesEndCallSequence() = runBlocking {
        val dir = Files.createTempDirectory("jarvis-stage3-audio-test").toFile()
        try {
            val expectedReplyBytes = byteArrayOf(10, 20, 30, 40)
            var currentTranscript = ""
            var streamResets = 0
            val fakeStt = object : StreamingSttEngine {
                override val name = "FakeStreamingStt"
                override fun init(modelDir: File) = Unit
                override fun resetStream() {
                    streamResets++
                }
                override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): SttUpdate? {
                    currentTranscript = "this is priya calling from acme about tomorrow meeting"
                    return SttUpdate("this is priya", isEndpoint = false)
                }
                override fun finalizeUtterance(): String = currentTranscript
                override fun release() = Unit
            }

            val engine = OfflineSpeechEngine(
                modelDir = dir,
                promptPcmLoader = { kind, _, _ ->
                    assertEquals(PromptKind.GOODBYE, kind)
                    expectedReplyBytes
                },
                sttFactory = { fakeStt },
                nowMs = { 5_000L }
            )
            assertFalse(engine.isCloudEngine)

            val config = SessionConfig(
                apiKey = "", // Offline engine must work with empty API key
                modelId = "",
                ownerName = "Surya",
                language = SpeechLanguage.AUTO,
                greetingMode = GreetingMode.IN_MEETING
            )

            val connectedDeferred = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(2_000L) { engine.events.first { it == EngineEvent.Connected } }
            }
            engine.connect(config)
            assertEquals(EngineEvent.Connected, connectedDeferred.await())

            val turnEventsDeferred = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(2_000L) { engine.events.take(6).toList() }
            }

            // Synthesize real 16 kHz PCM16 speech (600 ms tone) + trailing silence (700 ms) through EnergyVad
            val vad = EnergyVad()
            val speechPcm = generatePcm16kFrames(amplitude = 3_000, durationMs = 600)
            val silencePcm = generatePcm16kFrames(amplitude = 0, durationMs = 700)
            var utteranceCompleted = false
            for (frame in speechPcm + silencePcm) {
                val decision = vad.processFrame(frame, frame.size)
                if (decision.isSpeechActive || decision.state == EnergyVad.State.MAYBE_SPEECH) {
                    assertTrue(engine.sendAudioAndReport(frame, frame.size))
                }
                if (decision.event == EnergyVad.Event.UTTERANCE_COMPLETE) {
                    utteranceCompleted = true
                    engine.onCallerUtteranceForwarded()
                }
            }
            assertTrue("EnergyVad should complete utterance from PCM audio", utteranceCompleted)
            assertEquals(1, streamResets)

            val events = turnEventsDeferred.await()
            val finalCaller = events.filterIsInstance<EngineEvent.CallerTranscript>().last()
            assertTrue(finalCaller.isFinal)
            assertTrue(finalCaller.text.contains("priya"))

            // Verify ToolCall("end_call") precedes AudioOut + TurnComplete so EndCallSequence works without timeout
            val toolIdx = events.indexOfFirst { it is EngineEvent.ToolCall && it.name == "end_call" }
            val audioIdx = events.indexOfFirst { it is EngineEvent.AudioOut }
            val completeIdx = events.indexOfFirst { it == EngineEvent.TurnComplete }
            assertTrue(toolIdx in 0 until audioIdx)
            assertTrue(audioIdx in (toolIdx + 1) until completeIdx)
            assertEquals(expectedReplyBytes.toList(), (events[audioIdx] as EngineEvent.AudioOut).pcm16k.toList())
            assertTrue(engine.latestSummaryText.contains("Business"))
            assertTrue(engine.latestSummaryText.contains("Priya"))

            val endSeq = EndCallSequence(callerSilenceDurationMs = 3_000L)
            endSeq.onModelAudioQueued()
            val jarvisText = events.filterIsInstance<EngineEvent.JarvisTranscript>().single().text
            endSeq.onTurnComplete(jarvisText, atMs = 1_000L)
            assertEquals(EndCallSequence.State.WAITING_FOR_MODEL_DRAIN, endSeq.state)
            endSeq.onPlaybackDrained(atMs = 1_500L)
            assertEquals(EndCallSequence.State.WAITING_FOR_CALLER_SILENCE, endSeq.state)
            assertTrue(endSeq.shouldHangUp(nowMs = 4_500L))

            engine.close("Test finished")
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun generatePcm16kFrames(amplitude: Int, durationMs: Int): List<ByteArray> {
        val frameCount = durationMs / AudioConfig.FRAME_DURATION_MS
        val out = ArrayList<ByteArray>(frameCount)
        var sampleIdx = 0
        repeat(frameCount) {
            val bytes = ByteArray(AudioConfig.FRAME_BYTES_16K_MONO)
            val sb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            for (i in 0 until AudioConfig.FRAME_SAMPLES_16K) {
                val sample = if (amplitude == 0) 0 else {
                    (sin(2.0 * Math.PI * 440.0 * sampleIdx / AudioConfig.SAMPLE_RATE_HZ) * amplitude).toInt()
                }
                sb.put(i, sample.toShort())
                sampleIdx++
            }
            out += bytes
        }
        return out
    }
}
