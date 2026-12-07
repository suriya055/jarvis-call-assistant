package com.surya.jarvis

import com.surya.jarvis.audio.AudioConfig
import com.surya.jarvis.audio.EnergyVad
import com.surya.jarvis.call.EndCallSequence
import com.surya.jarvis.call.GeminiSetupPreflight
import com.surya.jarvis.call.OfflineEngineFallbackPolicy
import com.surya.jarvis.call.OfflineIdleSilencePolicy
import com.surya.jarvis.call.OfflineMessageSessionPolicy
import com.surya.jarvis.call.PromptKind
import com.surya.jarvis.cloud.CallCategory
import com.surya.jarvis.cloud.EngineEvent
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.SessionConfig
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.data.M1PrefsMigration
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
import kotlinx.coroutines.launch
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
        assertEquals(PromptKind.PLEASE_REPEAT, (turn1 as OfflineDialogManager.Decision.PromptAndContinue).promptKind)

        val turn2 = dlg.onTranscript("um ok sir", isFinal = true, nowMs = 3_000L)
        assertTrue(turn2 is OfflineDialogManager.Decision.PromptAndContinue)
        assertEquals(PromptKind.DID_NOT_UNDERSTAND, (turn2 as OfflineDialogManager.Decision.PromptAndContinue).promptKind)

        val turn3 = dlg.onTranscript("hmm yeah", isFinal = true, nowMs = 5_000L)
        assertTrue(turn3 is OfflineDialogManager.Decision.EnterMessageRecording)
        assertEquals(
            PromptKind.LEAVE_MESSAGE_AFTER_BEEP,
            (turn3 as OfflineDialogManager.Decision.EnterMessageRecording).promptKind
        )
    }

    @Test
    fun dialogManagerNeverAutoHangsUpOnBlankGarbledOrPureTamilLikeGarbage() {
        // 1. Blank twice (then 3rd -> message recording)
        val blankDlg = OfflineDialogManager(GreetingMode.DEFAULT, SpeechLanguage.ENGLISH_IN)
        val b1 = blankDlg.onTranscript("", isFinal = true, nowMs = 1_000L) as OfflineDialogManager.Decision.PromptAndContinue
        assertEquals(PromptKind.PLEASE_REPEAT, b1.promptKind)
        val b2 = blankDlg.onTranscript("   ", isFinal = true, nowMs = 3_000L) as OfflineDialogManager.Decision.PromptAndContinue
        assertEquals(PromptKind.DID_NOT_UNDERSTAND, b2.promptKind)
        val b3 = blankDlg.onTranscript("", isFinal = true, nowMs = 5_000L)
        assertTrue(b3 is OfflineDialogManager.Decision.EnterMessageRecording)
        assertEquals(PromptKind.LEAVE_MESSAGE_AFTER_BEEP, (b3 as OfflineDialogManager.Decision.EnterMessageRecording).promptKind)

        // 2. Garbled ASR words
        val garbledDlg = OfflineDialogManager(GreetingMode.DEFAULT, SpeechLanguage.ENGLISH_IN)
        val g1 = garbledDlg.onTranscript("zqx vplm krrt", isFinal = true, nowMs = 1_000L) as OfflineDialogManager.Decision.PromptAndContinue
        assertEquals(PromptKind.PLEASE_REPEAT, g1.promptKind)
        val g2 = garbledDlg.onTranscript("blorf grumble mpx", isFinal = true, nowMs = 3_000L) as OfflineDialogManager.Decision.PromptAndContinue
        assertEquals(PromptKind.DID_NOT_UNDERSTAND, g2.promptKind)
        val g3 = garbledDlg.onTranscript("xyzzy qwert", isFinal = true, nowMs = 5_000L)
        assertTrue(g3 is OfflineDialogManager.Decision.EnterMessageRecording)

        // 3. Pure-Tamil-like phoneme garbage (from English STT failing on pure Tamil)
        val tamilGarbageDlg = OfflineDialogManager(GreetingMode.DEFAULT, SpeechLanguage.TANGLISH)
        val t1 = tamilGarbageDlg.onTranscript("one a come non ram mesh pace aren", isFinal = true, nowMs = 1_000L) as OfflineDialogManager.Decision.PromptAndContinue
        assertEquals(PromptKind.PLEASE_REPEAT, t1.promptKind)
        val t2 = tamilGarbageDlg.onTranscript("in the far sell van the rich ah", isFinal = true, nowMs = 3_000L) as OfflineDialogManager.Decision.PromptAndContinue
        assertEquals(PromptKind.DID_NOT_UNDERSTAND, t2.promptKind)
        val t3 = tamilGarbageDlg.onTranscript("naan apram pesuren pa", isFinal = true, nowMs = 5_000L)
        assertTrue(t3 is OfflineDialogManager.Decision.EnterMessageRecording)
    }

    @Test
    fun twelveSecondMaxDurationCapWithUnknownIntentNeverAutoHangsUpAndTransitionsToMessageRecording() = runBlocking {
        val dir = Files.createTempDirectory("jarvis-stage3-maxcap-unknown").toFile()
        try {
            val promptTone = byteArrayOf(1, 2, 3, 4)
            var turnIndex = 0
            val transcripts = listOf("mumbled unknown words", "still garbled noise", "unrecognized speech")
            val fakeStt = object : StreamingSttEngine {
                override val name = "FakeUnknownStt"
                override fun init(modelDir: File) = Unit
                override fun resetStream() = Unit
                override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): SttUpdate? = null
                override fun finalizeUtterance(): String = transcripts.getOrElse(turnIndex++) { "garbled" }
                override fun release() = Unit
            }

            val engine = OfflineSpeechEngine(
                modelDir = dir,
                promptPcmLoader = { _, _, _ -> promptTone },
                sttFactory = { fakeStt },
                nowMs = { 7_000L }
            )
            val connectedDeferred = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(2_000L) { engine.events.first { it == EngineEvent.Connected } }
            }
            engine.connect(SessionConfig("", "", "Surya", SpeechLanguage.ENGLISH_IN, GreetingMode.DEFAULT))
            connectedDeferred.await()

            val collected = ArrayList<EngineEvent>()
            val collectorJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
                engine.events.collect { collected += it }
            }

            // Turn 1: Feed full 12,000 ms PCM16 speech hitting EnergyVad MAX_DURATION_CAP with UNKNOWN intent
            val vad = EnergyVad()
            val twelveSecFrames = generatePcm16kFrames(amplitude = 3_000, durationMs = 12_000)
            var hitMaxCap = false
            for (frame in twelveSecFrames) {
                val decision = vad.processFrame(frame, frame.size)
                if (decision.isSpeechActive || decision.state == EnergyVad.State.MAYBE_SPEECH) {
                    engine.sendAudioAndReport(frame, frame.size)
                }
                if (decision.event == EnergyVad.Event.UTTERANCE_COMPLETE) {
                    hitMaxCap = decision.endReason == EnergyVad.EndReason.MAX_DURATION_CAP
                    engine.onCallerUtteranceForwarded()
                }
            }
            assertTrue("12 s audio should trigger EnergyVad MAX_DURATION_CAP", hitMaxCap)

            // Turn 2 & Turn 3: Two more unknown utterances escalate to record_message (never end_call)
            engine.onCallerUtteranceForwarded()
            engine.onCallerUtteranceForwarded()
            kotlinx.coroutines.delay(50L)

            val toolNames = collected.filterIsInstance<EngineEvent.ToolCall>().map { it.name }
            assertFalse("Unknown intent must never emit end_call", "end_call" in toolNames)
            assertTrue("Turn 3 unknown must trigger record_message handoff", "record_message" in toolNames)

            val lastAudio = collected.filterIsInstance<EngineEvent.AudioOut>().last().pcm16k
            assertTrue(
                "Final message-record prompt must append beep tone PCM after prompt bytes",
                lastAudio.size > promptTone.size
            )

            collectorJob.cancel()
            engine.close("Test finished")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun missingPromptAssetEmitsHonestFallbackCaptionMatchingSpokenAudio() = runBlocking {
        val dir = Files.createTempDirectory("jarvis-fallback-caption").toFile()
        try {
            val fakeStt = object : StreamingSttEngine {
                override val name = "FakeBlankStt"
                override fun init(modelDir: File) = Unit
                override fun resetStream() = Unit
                override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): SttUpdate? = null
                override fun finalizeUtterance(): String = ""
                override fun release() = Unit
            }
            val engine = OfflineSpeechEngine(
                modelDir = dir,
                promptPcmLoader = { _, _, _ -> byteArrayOf(1, 2, 3, 4) },
                sttFactory = { fakeStt },
                nowMs = { 5_000L },
                hasPromptAsset = { _, _, _ -> false }
            )
            val connected = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(2_000L) { engine.events.first { it == EngineEvent.Connected } }
            }
            engine.connect(SessionConfig("", "", "Surya", SpeechLanguage.ENGLISH_IN, GreetingMode.DEFAULT))
            connected.await()

            val captions = ArrayList<String>()
            val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
                engine.events.collect { ev ->
                    if (ev is EngineEvent.JarvisTranscript) captions += ev.text
                }
            }
            engine.onCallerUtteranceForwarded()
            kotlinx.coroutines.delay(40L)

            assertEquals(listOf("Are you still there? Please go ahead when you are ready."), captions)
            job.cancel()
            engine.close("Done")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun fakeClockProvesMaxCallCapClampsToOneToFiveMinutesAndSilentCallerCannotHoldLineForever() {
        assertEquals(3, M1PrefsMigration.DEFAULT_MAX_CALL_MINUTES)
        assertEquals(1, M1PrefsMigration.clampMaxCallMinutes(0))
        assertEquals(5, M1PrefsMigration.clampMaxCallMinutes(5))
        assertEquals(5, M1PrefsMigration.clampMaxCallMinutes(10))

        var fakeNowMs = 10_000L
        val maxCapMs = M1PrefsMigration.clampMaxCallMinutes(3) * 60_000L
        val idlePolicy = OfflineIdleSilencePolicy(idleTurnTimeoutMs = 8_000L, maxCallDurationMs = maxCapMs)
        idlePolicy.onSessionStarted(fakeNowMs)
        idlePolicy.onPlaybackStarted()
        fakeNowMs += 5_000L
        assertEquals(OfflineIdleSilencePolicy.Action.NONE, idlePolicy.tick(fakeNowMs)) // paused during greeting

        idlePolicy.onPlaybackDrained(fakeNowMs) // t=15_000L
        fakeNowMs += 7_999L
        assertEquals(OfflineIdleSilencePolicy.Action.NONE, idlePolicy.tick(fakeNowMs))

        // 8s silence Turn 1 -> PLEASE_REPEAT
        fakeNowMs += 1L // t=23_000L
        assertEquals(OfflineIdleSilencePolicy.Action.ADVANCE_SILENCE_TURN, idlePolicy.tick(fakeNowMs))
        // Still silent across Turn 2 (+8s) & Turn 3 (+8s)
        idlePolicy.onPlaybackDrained(fakeNowMs)
        fakeNowMs += 8_000L
        assertEquals(OfflineIdleSilencePolicy.Action.ADVANCE_SILENCE_TURN, idlePolicy.tick(fakeNowMs))
        idlePolicy.onPlaybackDrained(fakeNowMs)
        fakeNowMs += 8_000L
        assertEquals(OfflineIdleSilencePolicy.Action.ADVANCE_SILENCE_TURN, idlePolicy.tick(fakeNowMs))

        // After OfflineMessageTaker handoff, silent caller still cannot hold the line
        val msgPolicy = OfflineMessageSessionPolicy(initialSilenceTimeoutMs = 8_000L, postPromptSilenceTimeoutMs = 6_000L)
        msgPolicy.onGreetingDrained(fakeNowMs)
        fakeNowMs += 8_000L
        assertEquals(OfflineMessageSessionPolicy.Action.PLAY_STILL_THERE, msgPolicy.tick(fakeNowMs, hasCapturedSpeech = false))
        msgPolicy.onStillThereDrained(fakeNowMs)
        fakeNowMs += 6_000L
        assertEquals(OfflineMessageSessionPolicy.Action.FINISH_NO_MESSAGE, msgPolicy.tick(fakeNowMs, hasCapturedSpeech = false))

        // Fake-clock max call cap (3 min = 180,000 ms from start 10,000L -> triggers at 190,000L)
        val capPolicy = OfflineIdleSilencePolicy(idleTurnTimeoutMs = 8_000L, maxCallDurationMs = 180_000L)
        capPolicy.onSessionStarted(10_000L)
        assertEquals(OfflineIdleSilencePolicy.Action.HANGUP_MAX_CALL_LENGTH, capPolicy.tick(190_000L))
    }

    @Test
    fun missingOrFailedSttModelFallsBackCleanlyToOfflineMessageTaker() = runBlocking {
        // 1. Model missing or checksum failure
        val missingDecision = OfflineEngineFallbackPolicy.decideStart(modelReady = false)
        assertEquals(OfflineEngineFallbackPolicy.Action.FALLBACK_TO_MESSAGE_TAKER, missingDecision)

        // 2. Model present but native Sherpa init throws -> preflight fails safely -> fallback to Message Taker
        val dir = Files.createTempDirectory("jarvis-stt-fail-fallback").toFile()
        try {
            val failingEngine = OfflineSpeechEngine(
                modelDir = dir,
                promptPcmLoader = { _, _, _ -> ByteArray(0) },
                sttFactory = {
                    object : StreamingSttEngine {
                        override val name = "BrokenNativeStt"
                        override fun init(modelDir: File) {
                            throw IllegalStateException("Simulated native ORT / model load failure")
                        }
                        override fun resetStream() = Unit
                        override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): SttUpdate? = null
                        override fun finalizeUtterance(): String = ""
                        override fun release() = Unit
                    }
                }
            )
            val preflight = GeminiSetupPreflight().await(
                engine = failingEngine,
                config = SessionConfig("", "", "Surya", SpeechLanguage.ENGLISH_IN, GreetingMode.DEFAULT),
                timeoutMs = 2_000L
            )
            assertFalse("Failed STT init must not claim connected", preflight.isConnected)
            assertEquals(
                OfflineEngineFallbackPolicy.Action.FALLBACK_TO_MESSAGE_TAKER,
                OfflineEngineFallbackPolicy.decideAfterPreflight(preflight.isConnected)
            )
            failingEngine.close("Fallback complete")
        } finally {
            dir.deleteRecursively()
        }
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
