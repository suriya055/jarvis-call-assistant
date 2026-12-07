package com.surya.jarvis

import com.surya.jarvis.call.CallController
import com.surya.jarvis.call.GeminiSetupPreflight
import com.surya.jarvis.call.OfflineEngineFallbackPolicy
import com.surya.jarvis.cloud.EngineEvent
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.SessionConfig
import com.surya.jarvis.cloud.SpeechLanguage
import com.surya.jarvis.data.ScreeningEngineMode
import com.surya.jarvis.offline.OfflineModelAvailability
import com.surya.jarvis.offline.OfflineModelLifecyclePolicy
import com.surya.jarvis.offline.OfflineSpeechEngine
import com.surya.jarvis.offline.PcmUtteranceBuffer
import com.surya.jarvis.offline.SttModelManifests
import com.surya.jarvis.offline.SttUpdate
import com.surya.jarvis.offline.StreamingSttEngine
import com.surya.jarvis.security.ModelIntegrityVerifier
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class WhisperSttSwitchTest {

    @Test
    fun whisperManifestPinsExpectedThreeSherpaFiles() {
        val manifest = SttModelManifests.JARVIS_WHISPER_TINY_INT8
        assertEquals(
            setOf(
                "jarvis-whisper-tiny-encoder.int8.onnx",
                "jarvis-whisper-tiny-decoder.int8.onnx",
                "jarvis-whisper-tiny-tokens.txt"
            ),
            manifest.keys
        )
        manifest.values.forEach { sha ->
            assertTrue("Expected 64-char lowercase hex sha256, got $sha", Regex("^[0-9a-f]{64}$").matches(sha))
        }
    }

    @Test
    fun pcmUtteranceBufferConvertsLittleEndianSamplesAndCapsWindow() {
        val buf = PcmUtteranceBuffer(maxSamples = 6)
        val chunk1 = shortsToLeBytes(shortArrayOf(0, 16_384, -16_384, 32_767))
        val chunk2 = shortsToLeBytes(shortArrayOf(8_192, -8_192, 4_096, -4_096))

        buf.appendPcm16Le(chunk1, chunk1.size)
        buf.appendPcm16Le(chunk2, chunk2.size)

        val drained = buf.drainAndClear()
        assertEquals(6, drained.size)
        // Rolling window keeps the newest 6 samples from [0, 16384, -16384, 32767, 8192, -8192, 4096, -4096]
        assertEquals(-16_384f / 32_768f, drained[0], 0.0001f)
        assertEquals(32_767f / 32_768f, drained[1], 0.0001f)
        assertEquals(8_192f / 32_768f, drained[2], 0.0001f)
        assertEquals(-4_096f / 32_768f, drained[5], 0.0001f)
        assertEquals(0, buf.sampleCount())
    }

    @Test
    fun offlineModelAvailabilityPrefersWhisperAndFallsBackToZipformer() {
        val root = Files.createTempDirectory("jarvis-avail-test").toFile()
        try {
            val whisperDir = File(root, OfflineModelAvailability.WHISPER_MODEL_SUBDIR).apply { mkdirs() }
            val zipDir = File(root, OfflineModelAvailability.ZIPFORMER_MODEL_SUBDIR).apply { mkdirs() }

            // Create valid Zipformer files matching test manifest override
            val zipEnc = File(zipDir, "encoder-epoch-99-avg-1.int8.onnx").apply { writeText("zip-enc") }
            val zipManifest = mapOf("encoder-epoch-99-avg-1.int8.onnx" to ModelIntegrityVerifier.sha256Hex(zipEnc))

            val whEnc = File(whisperDir, "jarvis-whisper-tiny-encoder.int8.onnx").apply { writeText("wh-enc") }
            val whManifest = mapOf("jarvis-whisper-tiny-encoder.int8.onnx" to ModelIntegrityVerifier.sha256Hex(whEnc))

            // Both present -> prefers Whisper
            val both = OfflineModelAvailability.resolve(root, whManifest, zipManifest)
            assertTrue(both.ready)
            assertEquals(OfflineModelAvailability.EngineKind.WHISPER_TINY, both.engineKind)
            assertEquals(whisperDir, both.modelDir)

            // Corrupt Whisper -> cleanly falls back to Zipformer
            whEnc.writeText("corrupted")
            val fallback = OfflineModelAvailability.resolve(root, whManifest, zipManifest)
            assertTrue(fallback.ready)
            assertEquals(OfflineModelAvailability.EngineKind.ZIPFORMER_EN_20M, fallback.engineKind)
            assertEquals(zipDir, fallback.modelDir)

            // Corrupt Zipformer too -> unavailable
            zipEnc.writeText("corrupted")
            val none = OfflineModelAvailability.resolve(root, whManifest, zipManifest)
            assertFalse(none.ready)
            assertNull(none.engineKind)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun offlineSpeechEngineHandlesEndOfUtteranceWhisperStyleEngineCleanly() = runBlocking {
        val dir = Files.createTempDirectory("jarvis-whisper-dialog-test").toFile()
        try {
            val whisperLikeStt = object : StreamingSttEngine {
                override val name = "FakeWhisperStt"
                private var chunks = 0
                override fun init(modelDir: File) = Unit
                override fun resetStream() {
                    chunks = 0
                }
                override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): SttUpdate? {
                    chunks++
                    return null // Whisper emits no partial text until utterance end
                }
                override fun finalizeUtterance(): String = if (chunks > 0) "swiggy delivery at gate" else ""
                override fun release() = Unit
            }

            val engine = OfflineSpeechEngine(
                modelDir = dir,
                promptPcmLoader = { _, _, _ -> byteArrayOf(1, 2, 3, 4) },
                sttFactory = { whisperLikeStt },
                nowMs = { 10_000L }
            )
            val connected = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(2_000L) { engine.events.first { it == EngineEvent.Connected } }
            }
            engine.connect(SessionConfig("", "", "Surya", SpeechLanguage.ENGLISH_IN, GreetingMode.DELIVERY))
            connected.await()

            val collected = ArrayList<EngineEvent>()
            val collector = launch(kotlinx.coroutines.Dispatchers.Unconfined) {
                engine.events.collect { collected += it }
            }

            val audioFrame = shortsToLeBytes(ShortArray(320) { 1200 })
            assertTrue(engine.sendAudioAndReport(audioFrame, audioFrame.size))
            engine.onCallerUtteranceForwarded()
            delay(50L)

            val callerFinals = collected.filterIsInstance<EngineEvent.CallerTranscript>().filter { it.isFinal }
            assertEquals(listOf("swiggy delivery at gate"), callerFinals.map { it.text })
            val toolNames = collected.filterIsInstance<EngineEvent.ToolCall>().map { it.name }
            assertTrue("Expected end_call for delivery turn, got $toolNames", "end_call" in toolNames)

            collector.cancel()
            engine.close("Done")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun offlineModelLifecyclePolicyLoadsOnlyWhenOfflineModeActiveAndUnloadsWhenIdleOrCritical() {
        assertFalse(OfflineModelLifecyclePolicy.shouldLoadModel(ScreeningEngineMode.OFFLINE_AI, hasActiveOrRingingCall = false))
        assertFalse(OfflineModelLifecyclePolicy.shouldLoadModel(ScreeningEngineMode.CLOUD_GEMINI, hasActiveOrRingingCall = true))
        assertFalse(OfflineModelLifecyclePolicy.shouldLoadModel(ScreeningEngineMode.OFFLINE_MESSAGE_ONLY, hasActiveOrRingingCall = true))
        assertFalse(
            OfflineModelLifecyclePolicy.shouldLoadModel(
                ScreeningEngineMode.AUTO_HYBRID,
                hasActiveOrRingingCall = true,
                networkAvailable = true,
                hasApiKey = true
            )
        )
        assertTrue(
            OfflineModelLifecyclePolicy.shouldLoadModel(
                ScreeningEngineMode.AUTO_HYBRID,
                hasActiveOrRingingCall = true,
                networkAvailable = false,
                hasApiKey = true
            )
        )
        assertTrue(OfflineModelLifecyclePolicy.shouldLoadModel(ScreeningEngineMode.OFFLINE_AI, hasActiveOrRingingCall = true))

        assertEquals(
            OfflineModelLifecyclePolicy.TrimAction.KEEP,
            OfflineModelLifecyclePolicy.onMemoryTrim(
                trimLevel = 20, // TRIM_MEMORY_UI_HIDDEN must not unload an active call model
                isScreeningActive = true,
                hasLoadedModel = true
            )
        )
        assertEquals(
            OfflineModelLifecyclePolicy.TrimAction.UNLOAD_AND_FALLBACK,
            OfflineModelLifecyclePolicy.onMemoryTrim(
                trimLevel = 15, // TRIM_MEMORY_RUNNING_CRITICAL
                isScreeningActive = true,
                hasLoadedModel = true
            )
        )
        assertEquals(
            OfflineModelLifecyclePolicy.TrimAction.UNLOAD_AND_FALLBACK,
            OfflineModelLifecyclePolicy.onMemoryTrim(
                trimLevel = 80, // TRIM_MEMORY_COMPLETE
                isScreeningActive = true,
                hasLoadedModel = true
            )
        )
        assertEquals(
            OfflineModelLifecyclePolicy.TrimAction.UNLOAD_IDLE,
            OfflineModelLifecyclePolicy.onMemoryTrim(
                trimLevel = 5,
                isScreeningActive = false,
                hasLoadedModel = true
            )
        )
    }

    @Test
    fun offlineInitTimeoutRemainsTwelveSeconds() {
        assertEquals(12_000L, CallController.OFFLINE_INIT_TIMEOUT_MS)
    }

    @Test
    fun modelMissingLoadExceptionAndPreflightOomAllFallBackToMessageTaker() = runBlocking {
        val missingRoot = Files.createTempDirectory("jarvis-missing-model").toFile()
        try {
            val missing = OfflineModelAvailability.resolve(missingRoot)
            assertFalse(missing.ready)
            assertEquals(
                OfflineEngineFallbackPolicy.Action.FALLBACK_TO_MESSAGE_TAKER,
                OfflineEngineFallbackPolicy.decideStart(missing.ready)
            )

            // 1. Model init throws exception
            val exEngine = OfflineSpeechEngine(
                modelDir = missingRoot,
                promptPcmLoader = { _, _, _ -> ByteArray(0) },
                sttFactory = {
                    object : StreamingSttEngine {
                        override val name = "ThrowsOnInit"
                        override fun init(modelDir: File) {
                            throw IllegalStateException("Corrupt ONNX graph")
                        }
                        override fun resetStream() = Unit
                        override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): SttUpdate? = null
                        override fun finalizeUtterance(): String = ""
                        override fun release() = Unit
                    }
                },
                nowMs = { 10_000L }
            )
            val exResult = GeminiSetupPreflight().await(
                exEngine,
                SessionConfig("", "", "Surya", SpeechLanguage.ENGLISH_IN, GreetingMode.DEFAULT),
                timeoutMs = 2_000L
            )
            assertFalse(exResult.isConnected)
            assertFalse("Expected immediate init failure, not timeout", exResult.outcome == GeminiSetupPreflight.Outcome.TIMEOUT)
            assertFalse(exEngine.isModelLoaded)
            assertEquals(
                OfflineEngineFallbackPolicy.Action.FALLBACK_TO_MESSAGE_TAKER,
                OfflineEngineFallbackPolicy.decideAfterPreflight(exResult.isConnected)
            )
            exEngine.close("Test complete")

            // 2. Model init throws OutOfMemoryError
            val oomEngine = OfflineSpeechEngine(
                modelDir = missingRoot,
                promptPcmLoader = { _, _, _ -> ByteArray(0) },
                sttFactory = {
                    object : StreamingSttEngine {
                        override val name = "OomOnInit"
                        override fun init(modelDir: File) {
                            throw OutOfMemoryError("Simulated Whisper ORT mmap OOM")
                        }
                        override fun resetStream() = Unit
                        override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): SttUpdate? = null
                        override fun finalizeUtterance(): String = ""
                        override fun release() = Unit
                    }
                },
                nowMs = { 10_000L }
            )
            val oomResult = GeminiSetupPreflight().await(
                oomEngine,
                SessionConfig("", "", "Surya", SpeechLanguage.ENGLISH_IN, GreetingMode.DEFAULT),
                timeoutMs = 2_000L
            )
            assertFalse(oomResult.isConnected)
            assertFalse("Expected immediate OOM failure, not timeout", oomResult.outcome == GeminiSetupPreflight.Outcome.TIMEOUT)
            assertFalse(oomEngine.isModelLoaded)
            assertEquals(
                OfflineEngineFallbackPolicy.Action.FALLBACK_TO_MESSAGE_TAKER,
                OfflineEngineFallbackPolicy.decideAfterPreflight(oomResult.isConnected)
            )
            oomEngine.close("Test complete")
        } finally {
            missingRoot.deleteRecursively()
        }
    }

    @Test
    fun midCallOomDuringDecodeAndLowMemoryPressureUnloadModelAndEmitErrorForHandoff() = runBlocking {
        val dir = Files.createTempDirectory("jarvis-midcall-oom").toFile()
        try {
            var releasedOom = false
            val oomDecodeStt = object : StreamingSttEngine {
                override val name = "OomDecodeStt"
                override fun init(modelDir: File) = Unit
                override fun resetStream() = Unit
                override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): SttUpdate? = null
                override fun finalizeUtterance(): String {
                    throw OutOfMemoryError("Simulated mid-call decoder OOM")
                }
                override fun release() {
                    releasedOom = true
                }
            }
            val engine = OfflineSpeechEngine(
                modelDir = dir,
                promptPcmLoader = { _, _, _ -> ByteArray(0) },
                sttFactory = { oomDecodeStt },
                nowMs = { 10_000L }
            )
            val connected = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(2_000L) { engine.events.first { it == EngineEvent.Connected } }
            }
            engine.connect(SessionConfig("", "", "Surya", SpeechLanguage.ENGLISH_IN, GreetingMode.DEFAULT))
            connected.await()
            assertTrue(engine.isModelLoaded)

            val errors = ArrayList<EngineEvent.Error>()
            val collector = launch(kotlinx.coroutines.Dispatchers.Unconfined) {
                engine.events.collect { ev ->
                    if (ev is EngineEvent.Error) errors += ev
                }
            }
            val frame = shortsToLeBytes(ShortArray(320) { 1000 })
            assertTrue(engine.sendAudioAndReport(frame, frame.size))
            engine.onCallerUtteranceForwarded()
            delay(50L)

            assertTrue("Model must unload immediately after mid-call OOM", releasedOom)
            assertFalse(engine.isModelLoaded)
            assertTrue("Mid-call OOM must emit EngineEvent.Error for LiveCallScreener fallback", errors.isNotEmpty())
            collector.cancel()
            engine.close("Done")

            // Low-memory pressure trim while loaded -> unloads and emits error
            var releasedTrim = false
            val trimStt = object : StreamingSttEngine {
                override val name = "TrimStt"
                override fun init(modelDir: File) = Unit
                override fun resetStream() = Unit
                override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): SttUpdate? = null
                override fun finalizeUtterance(): String = ""
                override fun release() {
                    releasedTrim = true
                }
            }
            val trimEngine = OfflineSpeechEngine(
                modelDir = dir,
                promptPcmLoader = { _, _, _ -> ByteArray(0) },
                sttFactory = { trimStt },
                nowMs = { 10_000L }
            )
            val trimConnected = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(2_000L) { trimEngine.events.first { it == EngineEvent.Connected } }
            }
            trimEngine.connect(SessionConfig("", "", "Surya", SpeechLanguage.ENGLISH_IN, GreetingMode.DEFAULT))
            trimConnected.await()
            assertTrue(trimEngine.isModelLoaded)

            val trimErrors = ArrayList<EngineEvent.Error>()
            val trimCollector = launch(kotlinx.coroutines.Dispatchers.Unconfined) {
                trimEngine.events.collect { ev ->
                    if (ev is EngineEvent.Error) trimErrors += ev
                }
            }
            trimEngine.onLowMemoryPressure("TRIM_MEMORY_RUNNING_CRITICAL")
            delay(50L)

            assertTrue(releasedTrim)
            assertFalse(trimEngine.isModelLoaded)
            assertTrue(trimErrors.isNotEmpty())
            trimCollector.cancel()
            trimEngine.close("Done")
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun shortsToLeBytes(samples: ShortArray): ByteArray {
        val bytes = ByteArray(samples.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)
        return bytes
    }
}
