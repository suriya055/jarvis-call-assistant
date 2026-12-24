package com.surya.jarvis.remote

import android.content.SharedPreferences
import com.surya.jarvis.remote.audio.CharonSentenceBank
import com.surya.jarvis.remote.audio.PocoTtsSynthesizer
import com.surya.jarvis.remote.audio.RemoteWavReader
import com.surya.jarvis.remote.cloud.SuggestedReplyGenerator
import com.surya.jarvis.remote.offline.PocoTtsModelAvailability
import com.surya.jarvis.remote.security.RemoteKeystorePrefs
import com.surya.jarvis.shared.model.CallCategory
import com.surya.jarvis.shared.model.GreetingMode
import com.surya.jarvis.shared.model.SpeechLanguage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertNull

class SuggestedReplyAndWavTest {

    @Rule
    @JvmField
    val tmpDir = TemporaryFolder()

    private fun buildPcmWav(sampleRate: Int, channels: Int, durationMs: Int = 500): ByteArray {
        val frames = (sampleRate * durationMs) / 1_000
        val dataBytes = frames * channels * 2
        val wav = ByteArray(44 + dataBytes)
        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataBytes)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1)
        buf.putShort(channels.toShort())
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * channels * 2)
        buf.putShort((channels * 2).toShort())
        buf.putShort(16)
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataBytes)
        for (i in 0 until frames) {
            val s = (sin(2.0 * Math.PI * 440.0 * i / sampleRate) * 12000.0).toInt().toShort()
            for (ch in 0 until channels) {
                buf.putShort(s)
            }
        }
        return wav
    }

    @Test
    fun offlineSuggestedRepliesEnforceEnglishDefaultAndPureTamilUnicode() = runBlocking {
        // Default / Tanglish caller -> clean fluent English chips only (no Romanized Tanglish)
        val fromLlmEnglish = SuggestedReplyGenerator.suggestRepliesOffline(
            callerTranscript = "Swiggy parcel gate kitta irukku",
            mode = GreetingMode.DELIVERY,
            category = CallCategory.DELIVERY,
            language = SpeechLanguage.TANGLISH,
            localLlmSuggester = { listOf("Please leave it at the gate", "Hand it to security") }
        )
        assertEquals(listOf("Please leave it at the gate", "Hand it to security"), fromLlmEnglish)

        // Even if LLM slips Tanglish chips in English/Auto mode, they are sanitized cleanly
        val filteredTanglish = SuggestedReplyGenerator.suggestRepliesOffline(
            callerTranscript = "Swiggy parcel gate kitta irukku",
            mode = GreetingMode.DELIVERY,
            category = CallCategory.DELIVERY,
            language = SpeechLanguage.ENGLISH_IN,
            localLlmSuggester = { listOf("Gate kitta vai", "Watchman kitta kodu") }
        )
        assertTrue(filteredTanglish.any { it.contains("gate", ignoreCase = true) })
        assertTrue(filteredTanglish.none { it.contains("kitta", ignoreCase = true) })

        // Bilingual AUTO mode preserves pure Tamil Unicode suggestions for Tamil callers
        val bilingualTamil = SuggestedReplyGenerator.suggestRepliesOffline(
            callerTranscript = "சும்மா தான் கால் பண்ணேன்",
            mode = GreetingMode.DEFAULT,
            category = CallCategory.PERSONAL,
            language = SpeechLanguage.AUTO,
            localLlmSuggester = { listOf("பின்னர் அழைக்கிறேன்", "மெசேஜ் அனுப்புகிறேன்") }
        )
        assertEquals(listOf("பின்னர் அழைக்கிறேன்", "மெசேஜ் அனுப்புகிறேன்"), bilingualTamil)

        // Tamil mode -> pure Tamil Unicode chips only
        val tamilDelivery = SuggestedReplyGenerator.defaultChipsFor(
            CallCategory.DELIVERY,
            GreetingMode.DELIVERY,
            SpeechLanguage.TAMIL
        )
        assertTrue(tamilDelivery.isNotEmpty())
        assertTrue(tamilDelivery.all { it.any { ch -> Character.UnicodeBlock.of(ch) == Character.UnicodeBlock.TAMIL } })

        val antiSpamEnglish = SuggestedReplyGenerator.defaultChipsFor(
            CallCategory.SPAM,
            GreetingMode.ANTI_SPAM,
            SpeechLanguage.ENGLISH_IN
        )
        assertTrue(antiSpamEnglish.isNotEmpty())
    }

    @Test
    fun decodesAndResamples24kStereoWavTo16kMonoPcm16() {
        val wav = buildPcmWav(sampleRate = 24_000, channels = 2, durationMs = 10)
        val pcm16k = RemoteWavReader.decodeWavBytesTo16kPcmLe(wav)
        assertEquals(320, pcm16k.size)
    }

    @Test
    fun preservesExactDurationAcrossCommonTtsRatesMonoAndStereo() {
        val rates = listOf(22_050, 24_000, 44_100, 48_000)
        for (rate in rates) {
            for (ch in listOf(1, 2)) {
                val wav = buildPcmWav(sampleRate = rate, channels = ch, durationMs = 500)
                val decoded = RemoteWavReader.decodeWavBytesDetailed(wav)
                assertEquals("rate=$rate ch=$ch", rate, decoded.sampleRateHz)
                assertEquals("rate=$rate ch=$ch", ch, decoded.channels)
                assertEquals("rate=$rate ch=$ch", 16, decoded.bitsPerSample)
                assertTrue(
                    "Duration drift too high for rate=$rate ch=$ch: wav=${decoded.wavDurationMs}ms pcm=${decoded.pcmDurationMs}ms",
                    abs(decoded.wavDurationMs - decoded.pcmDurationMs) <= 20L
                )
            }
        }
    }

    @Test
    fun selectsMaleVoiceOnlyAndRejectsFemaleAndTanglishMismatches() {
        val mixedVoices = listOf(
            PocoTtsSynthesizer.VoiceCandidate("en-in-x-ena-local", "en", isNetworkRequired = false),
            PocoTtsSynthesizer.VoiceCandidate("en-in-x-enc-local", "en", isNetworkRequired = false),
            PocoTtsSynthesizer.VoiceCandidate("en-gb-x-gba-local", "en", isNetworkRequired = false),
            PocoTtsSynthesizer.VoiceCandidate("en-gb-x-gbg-local", "en", isNetworkRequired = false),
            PocoTtsSynthesizer.VoiceCandidate("en-IN-language", "en", isNetworkRequired = false),
            PocoTtsSynthesizer.VoiceCandidate("en-in-x-end-local", "en", isNetworkRequired = false),
            PocoTtsSynthesizer.VoiceCandidate("en-gb-x-rjs-network", "en", isNetworkRequired = true),
            PocoTtsSynthesizer.VoiceCandidate("en-gb-x-rjs-local", "en", isNetworkRequired = false)
        )
        assertEquals("en-gb-x-rjs-local", PocoTtsSynthesizer.selectBestMaleVoiceName(mixedVoices, "en"))

        // Rejects notInstalled voices and female/legacy aliases even when isNetworkRequired=false
        val femaleAndUninstalled = listOf(
            PocoTtsSynthesizer.VoiceCandidate("en-in-x-ena-local", "en", isNetworkRequired = false),
            PocoTtsSynthesizer.VoiceCandidate("en-in-x-enc-local", "en", isNetworkRequired = false),
            PocoTtsSynthesizer.VoiceCandidate("en-us-x-sfg-local", "en", isNetworkRequired = false),
            PocoTtsSynthesizer.VoiceCandidate("en-IN-language", "en", isNetworkRequired = false),
            PocoTtsSynthesizer.VoiceCandidate(
                name = "en-gb-x-rjs-local",
                language = "en",
                isNetworkRequired = false,
                features = setOf("notInstalled")
            )
        )
        assertEquals(null, PocoTtsSynthesizer.selectBestMaleVoiceName(femaleAndUninstalled, "en"))

        // Tamil mode requires verified ta-IN male (ta-in-x-tad-local) and rejects female ta-in-x-tac-local
        val tamilVoices = listOf(
            PocoTtsSynthesizer.VoiceCandidate("ta-in-x-tac-local", "ta", isNetworkRequired = false),
            PocoTtsSynthesizer.VoiceCandidate("ta-in-x-tad-local", "ta", isNetworkRequired = false)
        )
        assertEquals("ta-in-x-tad-local", PocoTtsSynthesizer.selectBestMaleVoiceName(tamilVoices, "ta"))
        assertEquals(
            null,
            PocoTtsSynthesizer.selectBestMaleVoiceName(
                listOf(PocoTtsSynthesizer.VoiceCandidate("ta-in-x-tac-local", "ta", isNetworkRequired = false)),
                "ta"
            )
        )

        // Language-to-voice guard: never feed Romanized Tanglish to English TTS; allow bilingual Tamil Unicode & English in AUTO
        val guardedEn = PocoTtsSynthesizer.sanitizeTtsInput("Surya ippo busy-a irukaru", SpeechLanguage.ENGLISH_IN)
        assertTrue(!guardedEn.contains("irukaru", ignoreCase = true))
        assertTrue(!guardedEn.contains("ippo", ignoreCase = true))

        val guardedTa = PocoTtsSynthesizer.sanitizeTtsInput("Surya ippo busy-a irukaru", SpeechLanguage.TAMIL)
        assertTrue(guardedTa.any { Character.UnicodeBlock.of(it) == Character.UnicodeBlock.TAMIL })

        val autoTamilUnicode = PocoTtsSynthesizer.sanitizeTtsInput("சூர்யா இப்போது பிஸியாக இருக்கிறார்கள்.", SpeechLanguage.AUTO)
        assertEquals("சூர்யா இப்போது பிஸியாக இருக்கிறார்கள்.", autoTamilUnicode)

        // Explicit verified male voice selection & female override rejection
        assertEquals(
            "en-in-x-end-local",
            PocoTtsSynthesizer.selectBestMaleVoiceName(mixedVoices, "en", preferredVoiceId = "en-in-x-end-local")
        )
        assertEquals(
            "en-gb-x-rjs-local",
            PocoTtsSynthesizer.selectBestMaleVoiceName(mixedVoices, "en", preferredVoiceId = "en-in-x-enc-local")
        )

        assertEquals(0.94f, PocoTtsSynthesizer.DEFAULT_SPEECH_RATE, 0.001f)
        assertEquals(0.90f, PocoTtsSynthesizer.DEFAULT_PITCH, 0.001f)
        assertEquals(1.00f, PocoTtsSynthesizer.DEFAULT_OUTPUT_GAIN, 0.001f)
    }

    @Test
    fun appliesPcm16GainWithSafeSoftLimitingAndClamping() {
        val raw = ByteArray(8)
        val inBuf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        inBuf.put(0, 10_000.toShort())
        inBuf.put(1, (-10_000).toShort())
        inBuf.put(2, 31_000.toShort())
        inBuf.put(3, (-31_000).toShort())

        val boosted = PocoTtsSynthesizer.applyPcm16Gain(raw, 1.50f)
        val outBuf = ByteBuffer.wrap(boosted).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        assertEquals(15_000, outBuf.get(0).toInt())
        assertEquals(-15_000, outBuf.get(1).toInt())
        assertTrue(outBuf.get(2).toInt() in 27_852..32_767)
        assertTrue(outBuf.get(3).toInt() in -32_768..-27_852)

        val attenuated = PocoTtsSynthesizer.applyPcm16Gain(raw, 0.70f)
        val attBuf = ByteBuffer.wrap(attenuated).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        assertEquals(7_000, attBuf.get(0).toInt())
    }

    @Test
    fun persistsClampsAndResetsVoiceTuningPrefsCleanly() {
        val mem = InMemorySharedPrefs()
        val prefs = RemoteKeystorePrefs(mem)

        assertEquals(0.94f, prefs.ttsSpeechRate, 0.001f)
        assertEquals(0.90f, prefs.ttsPitch, 0.001f)
        assertEquals(1.00f, prefs.callOutputGain, 0.001f)
        assertEquals("", prefs.preferredEnglishMaleVoiceId)

        prefs.ttsSpeechRate = 2.5f
        prefs.ttsPitch = 0.2f
        prefs.callOutputGain = 3.0f
        prefs.preferredEnglishMaleVoiceId = "en-in-x-end-local"
        prefs.preferredTamilMaleVoiceId = "ta-in-x-tac-local" // female -> rejected!

        assertEquals(1.20f, prefs.ttsSpeechRate, 0.001f)
        assertEquals(0.70f, prefs.ttsPitch, 0.001f)
        assertEquals(1.50f, prefs.callOutputGain, 0.001f)
        assertEquals("en-in-x-end-local", prefs.preferredEnglishMaleVoiceId)
        assertEquals("", prefs.preferredTamilMaleVoiceId)

        val reset = prefs.resetVoiceTuningDefaults()
        assertEquals(0.94f, reset.speechRate, 0.001f)
        assertEquals(0.90f, reset.pitch, 0.001f)
        assertEquals(1.00f, reset.outputGain, 0.001f)
        assertEquals("", reset.preferredEnglishVoiceId)
        assertEquals("", reset.preferredTamilVoiceId)
    }

    @Test
    fun resolvesPiperRyanModelsAcrossRoots() {
        val extRoot = tmpDir.newFolder("ext_files")
        val ryanDir = File(extRoot, PocoTtsModelAvailability.PIPER_RYAN_SUBDIR)
        File(ryanDir, "espeak-ng-data").mkdirs()
        File(ryanDir, "en_US-ryan-medium.onnx").writeBytes(ByteArray(256))
        File(ryanDir, "tokens.txt").writeText("a 1\n")

        val status = PocoTtsModelAvailability.resolveAcrossRoots(
            roots = listOf(extRoot),
            minModelBytes = 100L
        )
        assertTrue(status.ready)
        assertEquals("vits-piper-en_US-ryan-medium", status.modelName)
        assertEquals("en_US-ryan-medium.onnx", status.modelFile?.name)

        val emptyRoot = tmpDir.newFolder("empty_files")
        assertFalse(PocoTtsModelAvailability.resolveAcrossRoots(listOf(emptyRoot), minModelBytes = 100L).ready)
    }

    @Test
    fun downsamplesPiper22kFloatTo16kPcm16Cleanly() {
        val inRate = 22_050
        val durationMs = 500
        val sampleCount = (inRate * durationMs) / 1_000
        val input = FloatArray(sampleCount) { i ->
            (0.6 * sin(2.0 * Math.PI * 440.0 * i / inRate)).toFloat()
        }
        val pcm = PocoTtsSynthesizer.downsampleFloatTo16kPcm16Le(input, inRate)
        val expectedSamples = (16_000 * durationMs) / 1_000
        assertEquals(expectedSamples * 2, pcm.size)

        val shorts = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        var peak = 0
        for (i in 0 until expectedSamples) {
            val s = abs(shorts.get(i).toInt())
            if (s > peak) peak = s
        }
        assertTrue("Expected audible 16k peak near 19k, got $peak", peak in 16_000..21_000)
    }

    @Test
    fun charonSentenceBankChainsClipsWith150msPauseAndPassesThroughCustomSay() {
        val extRoot = tmpDir.newFolder("charon_ext")
        val bankDir = File(extRoot, CharonSentenceBank.CHARON_BANK_SUBDIR)
        bankDir.mkdirs()

        val clip100ms = buildPcmWav(16_000, 1, durationMs = 100)
        val clip150ms = buildPcmWav(16_000, 1, durationMs = 150)
        File(bankDir, "s01_intro_ta.wav").writeBytes(clip100ms)
        File(bankDir, "s02_who_why_ta.wav").writeBytes(clip150ms)
        File(bankDir, "s16_intro_en.wav").writeBytes(clip100ms)
        File(bankDir, "s17_who_why_en.wav").writeBytes(clip150ms)
        File(bankDir, "s22_delivery_gate_en.wav").writeBytes(clip100ms)

        val manifestJson = """
            {
              "voice": "Charon",
              "sentences": [
                {"id": "s01_intro_ta", "lang": "ta", "text": "ஹலோ, நான் ஜார்விஸ் பேசுறேன், ஏஐ அசிஸ்டன்ட்.", "wavFile": "s01_intro_ta.wav"},
                {"id": "s02_who_why_ta", "lang": "ta", "text": "நீங்க யாரு, எதுக்கு கால் பண்றீங்க?", "wavFile": "s02_who_why_ta.wav"},
                {"id": "s16_intro_en", "lang": "en", "text": "Hello, I am Jarvis, Surya's AI assistant.", "wavFile": "s16_intro_en.wav"},
                {"id": "s17_who_why_en", "lang": "en", "text": "May I ask who is calling and what this is regarding?", "wavFile": "s17_who_why_en.wav"},
                {"id": "s22_delivery_gate_en", "lang": "en", "text": "Please leave the parcel with security at the main gate.", "aliases": ["Please leave it at the gate"], "wavFile": "s22_delivery_gate_en.wav"}
              ]
            }
        """.trimIndent()
        File(bankDir, "manifest.json").writeText(manifestJson)

        val bank = CharonSentenceBank { listOf(extRoot) }
        assertTrue(bank.status().ready)
        assertEquals(5, bank.status().count)

        val taMatched = bank.matchChainForText("ஹலோ, நான் ஜார்விஸ் பேசுறேன், ஏஐ அசிஸ்டன்ட். நீங்க யாரு, எதுக்கு கால் பண்றீங்க?")
        assertEquals(listOf("s01_intro_ta", "s02_who_why_ta"), taMatched)

        val enMatched = bank.matchChainForText("Hello, I am Jarvis, Surya's AI assistant. May I ask who is calling and what this is regarding?")
        assertEquals(listOf("s16_intro_en", "s17_who_why_en"), enMatched)

        assertEquals(listOf("s22_delivery_gate_en"), bank.matchChainForText("Please leave it at the gate"))
        assertNull(bank.matchChainForText("Tell the courier to call Ravi on extension 42."))

        val chained = bank.synthesizeIds(listOf("s01_intro_ta", "s02_who_why_ta"), silenceGapMs = 150)!!
        // 100 ms (3200 B) + 150 ms gap (4800 B) + 150 ms (4800 B) = 12800 B = 400 ms
        assertEquals(12_800, chained.pcm16kLe.size)
        assertEquals(400L, chained.durationMs)
        // Verify silence gap frames are zeros
        val gapSlice = chained.pcm16kLe.copyOfRange(3_200, 3_200 + 4_800)
        assertTrue(gapSlice.all { it == 0.toByte() })
    }

    private class InMemorySharedPrefs : SharedPreferences {
        private val map = HashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            map[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = HashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clear = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals += key }
            override fun clear() = apply { clear = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clear) map.clear()
                removals.forEach { map.remove(it) }
                pending.forEach { (k, v) -> map[k] = v }
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
