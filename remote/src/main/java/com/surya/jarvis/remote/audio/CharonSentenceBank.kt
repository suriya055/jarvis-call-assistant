package com.surya.jarvis.remote.audio

import android.content.Context
import com.surya.jarvis.remote.offline.PocoTtsModelAvailability
import com.surya.jarvis.shared.model.CallCategory
import com.surya.jarvis.shared.model.SpeechLanguage
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Tier-1 (0 ms synthesis) composable Charon sentence bank.
 *
 * Reads pre-rendered 16 kHz mono PCM16 LE WAV clips + manifest.json from `tts_models/charon_bank/`
 * (internal or external files) and either plays a single sentence ID (`s02_who_why_ta`) or chains
 * multiple sentence IDs (`["s01_intro_ta", "s02_who_why_ta"]`) cleanly with a 150 ms silence gap.
 */
class CharonSentenceBank(
    private val rootsProvider: () -> List<File>
) {

    constructor(context: Context) : this({
        PocoTtsModelAvailability.candidateRoots(context)
    })

    data class SentenceEntry(
        val id: String,
        val lang: String,
        val text: String,
        val aliases: List<String>,
        val wavFile: File
    )

    data class BankStatus(
        val ready: Boolean,
        val count: Int,
        val bankDir: File?,
        val detail: String
    )

    data class ChainResult(
        val ids: List<String>,
        val pcm16kLe: ByteArray
    ) {
        val durationMs: Long get() = (pcm16kLe.size.toLong() * 1_000L) / 32_000L
    }

    @Volatile
    private var cachedKey: String = ""

    @Volatile
    private var cachedEntries: Map<String, SentenceEntry> = emptyMap()

    @Volatile
    private var cachedDir: File? = null

    fun status(): BankStatus {
        val entries = loadEntriesLocked()
        val dir = cachedDir
        return if (entries.isEmpty() || dir == null) {
            BankStatus(
                ready = false,
                count = 0,
                bankDir = dir,
                detail = "Charon bank not pushed — awaiting tts_models/charon_bank/"
            )
        } else {
            BankStatus(
                ready = true,
                count = entries.size,
                bankDir = dir,
                detail = "Charon READY (${entries.size}/$CORE_SENTENCE_COUNT clips, 0 ms)"
            )
        }
    }

    fun hasId(id: String): Boolean = loadEntriesLocked().containsKey(id.trim().removeSuffix(".wav"))

    fun availableIds(): Set<String> = loadEntriesLocked().keys

    fun synthesizeIds(ids: List<String>, silenceGapMs: Int = DEFAULT_SILENCE_GAP_MS): ChainResult? {
        if (ids.isEmpty()) return null
        val entries = loadEntriesLocked()
        if (entries.isEmpty()) return null
        val resolvedIds = ids.map { it.trim().removeSuffix(".wav") }.filter { it.isNotBlank() }
        if (resolvedIds.isEmpty()) return null

        val gapBytes = (silenceGapMs.coerceIn(0, 1_000) * 32)
        val out = ByteArrayOutputStream()
        for ((idx, id) in resolvedIds.withIndex()) {
            val entry = entries[id] ?: return null
            if (!entry.wavFile.isFile || entry.wavFile.length() <= 44L) return null
            val pcm: ByteArray = runCatching { RemoteWavReader.decodeWavBytesTo16kPcmLe(entry.wavFile.readBytes()) }
                .getOrNull() ?: return null
            if (pcm.isEmpty()) return null
            if (idx > 0 && gapBytes > 0) {
                out.write(ByteArray(gapBytes))
            }
            out.write(pcm)
        }
        val merged = out.toByteArray()
        if (merged.isEmpty()) return null
        return ChainResult(ids = resolvedIds, pcm16kLe = merged)
    }

    fun matchAndSynthesize(
        text: String,
        category: CallCategory? = null,
        language: SpeechLanguage = SpeechLanguage.AUTO,
        silenceGapMs: Int = DEFAULT_SILENCE_GAP_MS
    ): ChainResult? {
        val chain = matchChainForText(text, category = category, language = language) ?: return null
        return synthesizeIds(chain, silenceGapMs = silenceGapMs)
    }

    fun matchChainForText(
        text: String,
        category: CallCategory? = null,
        language: SpeechLanguage = SpeechLanguage.AUTO
    ): List<String>? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val entries = loadEntriesLocked()
        if (entries.isEmpty()) return null

        // 1. Explicit ID or chain notation: e.g. "s01_intro_ta+s02_who_why_ta" or "charon:s01_intro_ta,s02_who_why_ta"
        val explicitCandidate = trimmed.removePrefix("charon:").trim()
        if (explicitCandidate.matches(EXPLICIT_CHAIN_REGEX)) {
            val ids = explicitCandidate.split('+', ',').map { it.trim().removeSuffix(".wav") }.filter { it.isNotBlank() }
            if (ids.isNotEmpty() && ids.all { entries.containsKey(it) }) {
                return ids
            }
        }

        val normMap = buildNormalizedLookup(entries)
        val normFull = normalizeForMatch(trimmed)
        if (normFull.isEmpty()) return null

        // 2. Exact / alias full match
        normMap[normFull]?.let { return listOf(it) }

        // 3. Multi-sentence split where every sentence maps to a bank entry or safe semantic intent
        val clauses = trimmed.split(SENTENCE_SPLIT_REGEX).map { it.trim() }.filter { it.isNotEmpty() }
        if (clauses.size > 1) {
            val chained = mutableListOf<String>()
            var allMatched = true
            for (clause in clauses) {
                val subNorm = normalizeForMatch(clause)
                val exactId = normMap[subNorm]
                val semIds = if (exactId != null) listOf(exactId) else matchSemanticIntent(subNorm, category, language, entries)
                if (semIds.isNullOrEmpty()) {
                    allMatched = false
                    break
                }
                semIds.forEach { id ->
                    if (chained.lastOrNull() != id) chained += id
                }
            }
            if (allMatched && chained.isNotEmpty()) {
                return chained
            }
        }

        // 4. Single-utterance semantic matching for standard screening replies / chips / fallback prompts
        return matchSemanticIntent(normFull, category, language, entries)
    }

    private fun matchSemanticIntent(
        norm: String,
        category: CallCategory?,
        language: SpeechLanguage,
        entries: Map<String, SentenceEntry>
    ): List<String>? {
        fun available(vararg ids: String): List<String>? {
            val list = ids.toList()
            return list.takeIf { it.isNotEmpty() && it.all(entries::containsKey) }
        }

        val hasTamil = norm.any { Character.UnicodeBlock.of(it) == Character.UnicodeBlock.TAMIL } ||
            language == SpeechLanguage.TAMIL

        if (hasTamil && norm.any { Character.UnicodeBlock.of(it) == Character.UnicodeBlock.TAMIL }) {
            val isIntro = ("ஜார்விஸ்" in norm || "jarvis" in norm)
            val isWhoWhy = ("யாரு" in norm || "யார்" in norm) && ("எதுக்கு" in norm || "விஷயம்" in norm || "காரணம்" in norm)
            if (isIntro && isWhoWhy) return available("s01_intro_ta", "s02_who_why_ta")
            if (isIntro && ("அசிஸ்டன்ட்" in norm || "பேசுறேன்" in norm || "பேசுகிறேன்" in norm)) return available("s01_intro_ta")
            if (isWhoWhy || ("உங்கள் பெயர்" in norm && "காரணம்" in norm)) return available("s02_who_why_ta")
            if ("அம்மா" in norm) return available("s04_amma_ta")
            if ("பார்சல்" in norm || "கேட்" in norm || "செக்யூரிட்டி" in norm) return available("s08_delivery_gate_ta")
            if ("வெயிட்" in norm || "காத்திருங்கள்" in norm || "நிமிட" in norm || "நிமிஷ" in norm) return available("s09_delivery_coming_ta")
            if ("ஓடிபி" in norm || "பகிர முடியாது" in norm || "பேங்க்" in norm) return available("s10_scam_otp_ta")
            if ("ஆஃபர்" in norm || "தேவையில்லை" in norm || "வேண்டாம்" in norm) return available("s11_spam_decline_ta")
            if ("கேட்கல" in norm || "கேட்கவில்லை" in norm || "மறுபடியும்" in norm || "தெளிவா" in norm) return available("s12_repeat_ta")
            if ("லைன்ல" in norm || "செக் பண்றேன்" in norm) return available("s14_wait_ta")
            if ("டவுட்" in norm) return available("s07_junior_ta")
            if ("வாட்ஸ்அப்" in norm) return available("s05_friend_ta")
            if ("மெசேஜ்" in norm || "செய்தி" in norm || "நோட்" in norm || "தெரிவிக்கிறேன்" in norm) {
                return if ("நன்றி" in norm || "பை" in norm) {
                    available("s13_message_noted_ta", "s15_goodbye_ta") ?: available("s13_message_noted_ta")
                } else {
                    available("s13_message_noted_ta")
                }
            }
            if ("பிஸி" in norm && ("கூப்பிடு" in norm || "அழைக்க" in norm || "பண்ணுவாரு" in norm)) return available("s03_busy_callback_ta")
            if ("பிஸி" in norm && "சொல்லிடுறேன்" in norm) return available("s06_relative_ta")
            if ("நன்றி" in norm || "கட் பண்றேன்" in norm || "பை" in norm) return available("s15_goodbye_ta")
            return null
        }

        // Standard English templates / chips / LLM categories (strict enough not to hijack custom Say messages)
        val startsWithIntro = ("jarvis" in norm && ("assistant" in norm || "speaking" in norm || "answering this call" in norm))
        val asksWhoWhy = ("who is calling" in norm && ("regarding" in norm || "why" in norm || "help" in norm || "purpose" in norm)) ||
            "state your name and" in norm

        if (startsWithIntro && asksWhoWhy) return available("s16_intro_en", "s17_who_why_en")
        if (startsWithIntro && norm.length <= 64) return available("s16_intro_en")
        if (asksWhoWhy) return available("s17_who_why_en")
        if ("never share otp" in norm || "bank details" in norm || "cannot share that" in norm || "cannot help with this request" in norm) {
            return available("s24_scam_otp_en")
        }
        if ("not interested" in norm && ("offer" in norm || "promotional" in norm || "remove my number" in norm || "thank you" in norm)) {
            return available("s25_spam_decline_en")
        }
        if (("leave" in norm && ("gate" in norm || "security" in norm || "parcel" in norm)) || "give it to security" in norm) {
            return available("s22_delivery_gate_en")
        }
        if (("coming down" in norm || "wait" in norm) && ("two minutes" in norm || "at the gate" in norm || category == CallCategory.DELIVERY && "coming" in norm)) {
            return available("s23_delivery_coming_en")
        }
        if ("in a meeting" in norm) return available("s19_client_en")
        if ("whatsapp" in norm || "text the details" in norm) return available("s21_whatsapp_en")
        if ("didn't catch" in norm || "didnt catch" in norm || "say it again" in norm || "please state your exact purpose" in norm) {
            return available("s27_repeat_en")
        }
        if ("hold on" in norm && "check with" in norm) return available("s28_wait_en")
        if ("noted your message" in norm || "pass that along" in norm || "pass a message" in norm || "let him know you called" in norm) {
            return if ("goodbye" in norm) {
                available("s26_message_noted_en", "s29_goodbye_en") ?: available("s26_message_noted_en")
            } else {
                available("s26_message_noted_en")
            }
        }
        if (("busy right now" in norm || "ask them to call" in norm || "call back in fifteen" in norm) &&
            ("call you back" in norm || "call back" in norm)
        ) {
            return available("s18_busy_callback_en")
        }
        if ("unavailable right now" in norm && "let him know" in norm) return available("s20_senior_en")
        if (norm == "thank you goodbye" || norm == "thank you for calling goodbye" || norm == "goodbye") {
            return available("s29_goodbye_en")
        }

        return null
    }

    private fun buildNormalizedLookup(entries: Map<String, SentenceEntry>): Map<String, String> {
        val map = HashMap<String, String>(entries.size * 2)
        for ((id, entry) in entries) {
            val nText = normalizeForMatch(entry.text)
            if (nText.isNotEmpty() && !map.containsKey(nText)) {
                map[nText] = id
            }
            for (alias in entry.aliases) {
                val nAlias = normalizeForMatch(alias)
                if (nAlias.isNotEmpty() && !map.containsKey(nAlias)) {
                    map[nAlias] = id
                }
            }
        }
        return map
    }

    private fun loadEntriesLocked(): Map<String, SentenceEntry> {
        val dirs = rootsProvider().map { File(it, CHARON_BANK_SUBDIR) }
        val sig = dirs.joinToString("|") { d ->
            if (!d.isDirectory) "${d.absolutePath}:missing"
            else {
                val mf = File(d, "manifest.json")
                val wavCount = d.listFiles()?.count { it.extension.equals("wav", ignoreCase = true) } ?: 0
                "${d.absolutePath}:$wavCount:${mf.lastModified()}:${mf.length()}"
            }
        }
        if (sig == cachedKey) return cachedEntries

        for (dir in dirs) {
            if (!dir.isDirectory) continue
            val map = LinkedHashMap<String, SentenceEntry>()
            val manifestFile = File(dir, "manifest.json")
            if (manifestFile.isFile && manifestFile.length() > 2L) {
                runCatching {
                    val root = JSONObject(manifestFile.readText(Charsets.UTF_8))
                    val arr = root.optJSONArray("sentences")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            val id = obj.optString("id").trim().removeSuffix(".wav")
                            if (id.isEmpty()) continue
                            val wavName = obj.optString("wavFile", "$id.wav").ifBlank { "$id.wav" }
                            val wavFile = File(dir, wavName)
                            if (!wavFile.isFile || wavFile.length() <= 44L) continue
                            val aliases = mutableListOf<String>()
                            val aliasArr = obj.optJSONArray("aliases")
                            if (aliasArr != null) {
                                for (j in 0 until aliasArr.length()) {
                                    aliasArr.optString(j).takeIf { it.isNotBlank() }?.let { aliases += it }
                                }
                            }
                            map[id] = SentenceEntry(
                                id = id,
                                lang = obj.optString("lang", if (id.endsWith("_ta")) "ta" else "en"),
                                text = obj.optString("text"),
                                aliases = aliases,
                                wavFile = wavFile
                            )
                        }
                    }
                }
            }
            // Also include any canonical sXX_*.wav present directly on disk
            for (core in CORE_DEFAULTS) {
                if (map.containsKey(core.id)) continue
                val wav = File(dir, "${core.id}.wav")
                if (wav.isFile && wav.length() > 44L) {
                    map[core.id] = SentenceEntry(
                        id = core.id,
                        lang = core.lang,
                        text = core.text,
                        aliases = core.aliases,
                        wavFile = wav
                    )
                }
            }
            if (map.isNotEmpty()) {
                cachedDir = dir
                cachedEntries = map
                cachedKey = sig
                return map
            }
        }

        cachedDir = dirs.firstOrNull { it.isDirectory }
        cachedEntries = emptyMap()
        cachedKey = sig
        return emptyMap()
    }

    private data class CoreSentence(
        val id: String,
        val lang: String,
        val text: String,
        val aliases: List<String> = emptyList()
    )

    companion object {
        const val CHARON_BANK_SUBDIR = "tts_models/charon_bank"
        const val DEFAULT_SILENCE_GAP_MS = 150
        const val CORE_SENTENCE_COUNT = 29

        private val EXPLICIT_CHAIN_REGEX = Regex("""^[a-zA-Z0-9_]+(?:[+,][a-zA-Z0-9_]+)*$""")
        private val SENTENCE_SPLIT_REGEX = Regex("""(?<=[.!?।])\s+|\r?\n+""")
        private val NON_WORD_REGEX = Regex("""[^\p{L}\p{Nd}\p{Mn}]+""")
        private val SPACE_REGEX = Regex("""\s+""")

        internal fun normalizeForMatch(raw: String): String =
            NON_WORD_REGEX.replace(raw.lowercase().replace('\'', ' ').replace('’', ' '), " ")
                .replace(SPACE_REGEX, " ")
                .trim()

        private val CORE_DEFAULTS = listOf(
            CoreSentence("s01_intro_ta", "ta", "ஹலோ, நான் ஜார்விஸ் பேசுறேன், ஏஐ அசிஸ்டன்ட்."),
            CoreSentence("s02_who_why_ta", "ta", "நீங்க யாரு, எதுக்கு கால் பண்றீங்க?"),
            CoreSentence("s03_busy_callback_ta", "ta", "சூர்யா இப்போ பிஸியா இருக்காரு, கொஞ்ச நேரத்துல கால் பண்ணுவாரு."),
            CoreSentence("s04_amma_ta", "ta", "வணக்கம் அம்மா, சூர்யா இப்போ வேலைல இருக்காரு, ஃப்ரீ ஆனதும் உடனே கூப்பிடுவாரு."),
            CoreSentence("s05_friend_ta", "ta", "சூர்யா இப்போ பிஸியா இருக்காரு, வாட்ஸ்அப்ல மெசேஜ் போடுங்க."),
            CoreSentence("s06_relative_ta", "ta", "வணக்கம், சூர்யா இப்போ பிஸியா இருக்காரு, நீங்க கூப்பிட்டதா சொல்லிடுறேன்."),
            CoreSentence("s07_junior_ta", "ta", "சூர்யா இப்போ பிஸியா இருக்காரு, உங்க டவுட் வாட்ஸ்அப்ல அனுப்புங்க."),
            CoreSentence("s08_delivery_gate_ta", "ta", "பார்சலை செக்யூரிட்டி கிட்ட கேட்ல வச்சிடுங்க."),
            CoreSentence("s09_delivery_coming_ta", "ta", "ரெண்டு நிமிஷத்துல சூர்யா கீழ வர்றாரு, கொஞ்சம் வெயிட் பண்ணுங்க."),
            CoreSentence("s10_scam_otp_ta", "ta", "போன்ல ஓடிபி அல்லது பேங்க் விவரம் எதுவும் ஷேர் பண்ண மாட்டோம்."),
            CoreSentence("s11_spam_decline_ta", "ta", "நன்றி, எங்களுக்கு இந்த ஆஃபர் எதுவும் வேண்டாம்."),
            CoreSentence("s12_repeat_ta", "ta", "சரியா கேட்கல, மறுபடியும் கொஞ்சம் தெளிவா சொல்லுங்க."),
            CoreSentence("s13_message_noted_ta", "ta", "சரி, உங்க மெசேஜ் நோட் பண்ணிட்டேன், சூர்யா கிட்ட சொல்லிடுறேன்."),
            CoreSentence("s14_wait_ta", "ta", "ஒரு நிமிஷம் லைன்ல இருங்க, சூர்யா கிட்ட செக் பண்றேன்."),
            CoreSentence("s15_goodbye_ta", "ta", "நன்றி, கால் கட் பண்றேன். பை."),
            CoreSentence("s16_intro_en", "en", "Hello, I am Jarvis, Surya's AI assistant."),
            CoreSentence("s17_who_why_en", "en", "May I ask who is calling and what this is regarding?"),
            CoreSentence("s18_busy_callback_en", "en", "Surya is busy right now. He will call you back shortly."),
            CoreSentence("s19_client_en", "en", "Surya is currently in a meeting. Please share your project details and he will get back to you."),
            CoreSentence("s20_senior_en", "en", "Surya is unavailable right now. I will let him know you called right away."),
            CoreSentence("s21_whatsapp_en", "en", "Please send the details on WhatsApp and Surya will respond soon."),
            CoreSentence("s22_delivery_gate_en", "en", "Please leave the parcel with security at the main gate."),
            CoreSentence("s23_delivery_coming_en", "en", "Surya is coming down in two minutes. Please wait at the gate."),
            CoreSentence("s24_scam_otp_en", "en", "We never share OTPs or bank details over the phone. Goodbye."),
            CoreSentence("s25_spam_decline_en", "en", "Thank you, Surya is not interested in promotional offers. Goodbye."),
            CoreSentence("s26_message_noted_en", "en", "Got it, I have noted your message and will inform Surya."),
            CoreSentence("s27_repeat_en", "en", "I didn't catch that clearly. Could you please say it again?"),
            CoreSentence("s28_wait_en", "en", "Please hold on for a moment while I check with Surya."),
            CoreSentence("s29_goodbye_en", "en", "Thank you for calling. Goodbye.")
        )
    }
}
