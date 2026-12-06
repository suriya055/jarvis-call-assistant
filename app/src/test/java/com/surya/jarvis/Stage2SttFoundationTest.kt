package com.surya.jarvis

import com.surya.jarvis.offline.SttAccuracy
import com.surya.jarvis.offline.SttBenchmarkRunner
import com.surya.jarvis.offline.SttFixture
import com.surya.jarvis.offline.SttUpdate
import com.surya.jarvis.offline.StreamingSttEngine
import com.surya.jarvis.security.ModelIntegrityVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class Stage2SttFoundationTest {

    @Test
    fun modelIntegrityVerifierPassesValidFilesAndRejectsMissingOrTamperedFiles() {
        val dir = Files.createTempDirectory("jarvis-model-verify-test").toFile()
        try {
            val weights = File(dir, "am/final.mdl").apply {
                parentFile!!.mkdirs()
                writeBytes(byteArrayOf(1, 2, 3, 4, 5))
            }
            val conf = File(dir, "conf/mfcc.conf").apply {
                parentFile!!.mkdirs()
                writeText("--sample-frequency=16000\n")
            }

            val manifest = mapOf(
                "am/final.mdl" to ModelIntegrityVerifier.sha256Hex(weights),
                "conf/mfcc.conf" to ModelIntegrityVerifier.sha256Hex(conf)
            )
            val valid = ModelIntegrityVerifier.verify(dir, manifest)
            assertTrue(valid.ok)
            assertEquals(2, valid.verifiedFiles)

            // Tamper with one byte
            weights.writeBytes(byteArrayOf(1, 2, 3, 4, 9))
            val tampered = ModelIntegrityVerifier.verify(dir, manifest)
            assertFalse(tampered.ok)
            assertTrue(tampered.failureReason.orEmpty().contains("Checksum mismatch"))

            // Block path traversal
            val traversal = ModelIntegrityVerifier.verify(
                dir,
                mapOf("../outside.txt" to manifest.values.first())
            )
            assertFalse(traversal.ok)
            assertTrue(traversal.failureReason.orEmpty().contains("traversal", ignoreCase = true))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sttAccuracyComputesWordErrorRateDeterministically() {
        assertEquals(0.0, SttAccuracy.wordErrorRate("Hello, this is Jarvis!", "hello this is jarvis"), 0.0001)
        assertEquals(0.25, SttAccuracy.wordErrorRate("swiggy delivery at gate", "swiggy delivery in gate"), 0.0001)
    }

    @Test
    fun sttBenchmarkRunnerMeasuresRtfWerAndMemoryAcrossChunks() {
        val dir = Files.createTempDirectory("jarvis-bench-runner-test").toFile()
        try {
            var clock = 1_000L
            val fakeEngine = object : StreamingSttEngine {
                override val name = "FakeStt"
                private var frames = 0
                var released = false
                override fun init(modelDir: File) {
                    clock += 50L
                }
                override fun resetStream() {
                    frames = 0
                }
                override fun acceptPcm16k(pcm16Le: ByteArray, length: Int): SttUpdate? {
                    frames++
                    clock += 2L
                    return if (frames == 2) SttUpdate("swiggy", isEndpoint = false) else null
                }
                override fun finalizeUtterance(): String {
                    clock += 10L
                    return "swiggy delivery at gate"
                }
                override fun release() {
                    released = true
                }
            }

            // 16000 samples = 1000 ms (50 chunks of 320 samples)
            val samples = ShortArray(16_000) { 100 }
            val report = SttBenchmarkRunner.run(
                engine = fakeEngine,
                modelDir = dir,
                fixtures = listOf(SttFixture("sample1", samples, "swiggy delivery at gate")),
                memoryReaderKb = { 42_000 },
                nowMs = { clock }
            )

            assertTrue(fakeEngine.released)
            assertEquals(50L, report.initMs)
            assertEquals(42_000, report.pssPeakKb)
            assertEquals(1, report.samples.size)
            assertEquals(1_000L, report.samples[0].audioDurationMs)
            assertEquals(110L, report.samples[0].decodeMs)
            assertEquals(10L, report.samples[0].finalizeMs)
            assertEquals(40L, report.samples[0].firstPartialAudioMs)
            assertEquals(0.11, report.avgRtf, 0.001)
            assertEquals(0.0, report.avgWer, 0.001)
        } finally {
            dir.deleteRecursively()
        }
    }
}
