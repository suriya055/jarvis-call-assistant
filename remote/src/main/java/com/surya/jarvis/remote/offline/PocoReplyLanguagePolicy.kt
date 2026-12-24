package com.surya.jarvis.remote.offline

import com.surya.jarvis.shared.model.CallCategory
import com.surya.jarvis.shared.model.GreetingMode
import com.surya.jarvis.shared.model.SpeechLanguage

/**
 * Enforces strict script-to-voice alignment and scam safety across POCO's LLM, dialog manager,
 * suggested reply chips, and Android TTS:
 * - Never permits Romanized Tanglish ("ippo busy-a irukaru") to reach an English TTS voice.
 * - Pure Tamil Unicode script -> speaks with locked Tamil Male (`ta-in-x-tad-local`).
 * - Crisp English -> speaks with locked English Male (`en-gb-x-rjs-local` / `en-in-x-end-local`).
 * - Whenever `scam == true` or `reply` asks to share OTP/PIN/CVV/bank details, forces a safe refusal.
 */
object PocoReplyLanguagePolicy {

    private val BAD_PERSPECTIVE_TERMS = listOf(
        "sorry to bother",
        "bothering you",
        "sorry for bothering",
        "did i disturb"
    )

    private val ROMANIZED_TANGLISH_WORDS = Regex(
        """\b(?:sollunga|sollu|solren|solliduren|irukanga|irukaru|irukken|iruku|irukku|kitta|panren|pannunga|pannuvanga|panniten|vachidunga|vechitu|vechudunga|mudiyadhu|mudiyaadhu|vandhurukku|vanthuruku|vandhu|neenga|naan|unga|enna|vishayam|puriyala|ippo|seri|pesuren|kazhichu|thevai|ponga|kodunga|koduthudunga|kodu|vaanga|illa|aagidum|udane|mattum|illainga|illanga|peru|matrum|sollitu|summa|tha|panna|machi|da)\b""",
        RegexOption.IGNORE_CASE
    )

    private val ROMANIZED_TANGLISH_HYPHEN = Regex(
        """\b[a-z]{2,}-(?:aa?|la|oda|ukku|kku|ku)\b""",
        RegexOption.IGNORE_CASE
    )

    private val SENSITIVE_CREDENTIAL_TERMS = Regex(
        """\b(?:otp|one[\s-]+time[\s-]+password|pin|cvv|password|passcode|bank\s+(?:details|account|info)|card\s+(?:number|details)|account\s+number|upi\s+pin|atm)\b|ஓ\.டி\.பி|ஓடிபி|கடவுச்சொல்|வங்கி\s+விவர""",
        RegexOption.IGNORE_CASE
    )

    private val CREDENTIAL_NEGATED_REFUSAL = Regex(
        """\b(?:do\s+not|don'?t|cannot|can'?t|never|will\s+not|won'?t|unable\s+to|refuse\s+to|no)\s+(?:\w+\s+){0,2}(?:share|tell|give|send|provide|enter|disclose|reveal)\b|பகிர\s+முடியாது|பகிர\s+மாட்டோம்|கொடுக்க\s+முடியாது""",
        RegexOption.IGNORE_CASE
    )

    private val CREDENTIAL_REQUEST_VERB = Regex(
        """\b(?:share|tell|give|send|provide|enter|verify|confirm|forward|read|say|need|require|please|what\s+is)\b|பகிர|சொல்லு|கொடு|அனுப்பு""",
        RegexOption.IGNORE_CASE
    )

    fun isUnsafeSensitiveShareRequest(reply: String): Boolean {
        val clean = reply.trim()
        if (clean.isEmpty()) return false
        if (!SENSITIVE_CREDENTIAL_TERMS.containsMatchIn(clean)) return false
        if (CREDENTIAL_NEGATED_REFUSAL.containsMatchIn(clean)) return false
        return CREDENTIAL_REQUEST_VERB.containsMatchIn(clean)
    }

    fun isTamilUnicodeMode(language: SpeechLanguage): Boolean =
        language == SpeechLanguage.TAMIL

    fun resolveReplyLanguage(language: SpeechLanguage): SpeechLanguage = when (language) {
        SpeechLanguage.TAMIL -> SpeechLanguage.TAMIL
        SpeechLanguage.ENGLISH_IN -> SpeechLanguage.ENGLISH_IN
        SpeechLanguage.AUTO,
        SpeechLanguage.TANGLISH -> SpeechLanguage.AUTO
    }

    fun containsTamilUnicode(text: String): Boolean =
        text.any { Character.UnicodeBlock.of(it) == Character.UnicodeBlock.TAMIL }

    fun containsRomanizedTanglish(text: String): Boolean =
        ROMANIZED_TANGLISH_WORDS.containsMatchIn(text) || ROMANIZED_TANGLISH_HYPHEN.containsMatchIn(text)

    fun isTamilOrTanglishText(text: String): Boolean =
        containsTamilUnicode(text) || containsRomanizedTanglish(text)

    fun englishFallbackFor(
        category: CallCategory,
        ownerName: String,
        scam: Boolean,
        endCall: Boolean
    ): String {
        val owner = ownerName.trim().ifBlank { "Surya" }
        return when {
            scam -> if (endCall) {
                "We do not share OTPs or bank details over the phone. Goodbye."
            } else {
                "We do not share OTPs or bank details over the phone."
            }
            category == CallCategory.DELIVERY ->
                "Got it, please leave the parcel at the gate or with security. I will inform $owner right away. Thanks!"
            category == CallCategory.SPAM ->
                "Not interested right now, thank you for calling. Goodbye."
            else ->
                "$owner is busy right now. Could you please share your name and the reason for your call?"
        }
    }

    fun tamilUnicodeFallbackFor(
        category: CallCategory,
        ownerName: String,
        scam: Boolean,
        endCall: Boolean
    ): String {
        val owner = ownerName.trim().ifBlank { "சூர்யா" }
        return when {
            scam -> if (endCall) {
                "தொலைபேசியில் ஓ.டி.பி அல்லது வங்கி விவரங்களை நாங்கள் பகிர மாட்டோம். நன்றி."
            } else {
                "தொலைபேசியில் ஓ.டி.பி அல்லது வங்கி விவரங்களை நாங்கள் பகிர மாட்டோம்."
            }
            category == CallCategory.DELIVERY ->
                "பார்சலை கேட் அல்லது செக்யூரிட்டியிடம் கொடுத்துவிடுங்கள். நான் $owner-க்கு தெரிவிக்கிறேன். நன்றி."
            category == CallCategory.SPAM ->
                "இப்போது தேவையில்லை, அழைத்ததற்கு நன்றி."
            else ->
                "$owner இப்போது பிஸியாக இருக்கிறார்கள். உங்கள் பெயர் மற்றும் அழைத்த காரணத்தைத் தெளிவாகச் சொல்லுங்கள், நான் அவரிடம் தெரிவிக்கிறேன்."
        }
    }

    fun sanitizeReply(
        rawReply: String,
        targetLanguage: SpeechLanguage,
        ownerName: String = "Surya",
        category: CallCategory = CallCategory.UNKNOWN,
        scam: Boolean = false,
        endCall: Boolean = false,
        callerText: String = ""
    ): String {
        val trimmed = rawReply.trim()
        if (trimmed.isBlank()) return ""

        val lower = trimmed.lowercase()
        val badPerspective = BAD_PERSPECTIVE_TERMS.any { it in lower }
        val unsafeCredentialAsk = scam || isUnsafeSensitiveShareRequest(trimmed)
        val hasTamil = containsTamilUnicode(trimmed)
        val hasTanglish = containsRomanizedTanglish(trimmed)
        val callerIsTamil = callerText.isNotBlank() && isTamilOrTanglishText(callerText)

        val preferTamil = when (targetLanguage) {
            SpeechLanguage.TAMIL -> true
            SpeechLanguage.ENGLISH_IN -> false
            SpeechLanguage.AUTO,
            SpeechLanguage.TANGLISH -> hasTamil || callerIsTamil
        }

        if (unsafeCredentialAsk) {
            return if (preferTamil) {
                tamilUnicodeFallbackFor(CallCategory.SCAM, ownerName, scam = true, endCall = endCall || scam)
            } else {
                englishFallbackFor(CallCategory.SCAM, ownerName, scam = true, endCall = endCall || scam)
            }
        }

        if (targetLanguage == SpeechLanguage.TAMIL) {
            return if (badPerspective || !hasTamil || hasTanglish) {
                tamilUnicodeFallbackFor(category, ownerName, scam = false, endCall = endCall)
            } else {
                trimmed
            }
        }

        if (targetLanguage == SpeechLanguage.ENGLISH_IN) {
            return if (badPerspective || hasTamil || hasTanglish) {
                englishFallbackFor(category, ownerName, scam = false, endCall = endCall)
            } else {
                trimmed
            }
        }

        // AUTO / TANGLISH bilingual mode: accept pure Tamil Unicode OR fluent English,
        // never Romanized Tanglish or backward apologies.
        if (badPerspective || hasTanglish) {
            return if (preferTamil) {
                tamilUnicodeFallbackFor(category, ownerName, scam = false, endCall = endCall)
            } else {
                englishFallbackFor(category, ownerName, scam = false, endCall = endCall)
            }
        }
        return trimmed
    }

    fun defaultEnglishChipsFor(category: CallCategory, mode: GreetingMode): List<String> = when {
        category == CallCategory.DELIVERY || mode == GreetingMode.DELIVERY -> listOf(
            "Please leave it at the gate",
            "Please give it to security",
            "Which app is this delivery from?",
            "Wait two minutes, coming"
        )
        category == CallCategory.SCAM || category == CallCategory.SPAM || mode == GreetingMode.ANTI_SPAM -> listOf(
            "Not interested, please remove my number",
            "Sorry, I cannot share that. Goodbye",
            "Please state your exact purpose"
        )
        mode == GreetingMode.IN_MEETING -> listOf(
            "They are in a meeting, leave a message",
            "I will ask them to call you back",
            "Could you text the details instead?"
        )
        else -> listOf(
            "Who is calling and what is this regarding?",
            "They are busy now, I can pass a message",
            "Please call back in fifteen minutes",
            "Thank you, goodbye"
        )
    }

    fun defaultTamilUnicodeChipsFor(category: CallCategory, mode: GreetingMode): List<String> = when {
        category == CallCategory.DELIVERY || mode == GreetingMode.DELIVERY -> listOf(
            "கேட்டில் வைத்துவிடுங்கள்",
            "செக்யூரிட்டியிடம் கொடுத்துவிடுங்கள்",
            "எந்த ஆப் டெலிவரி?",
            "இரண்டு நிமிடம் காத்திருங்கள்"
        )
        category == CallCategory.SCAM || category == CallCategory.SPAM || mode == GreetingMode.ANTI_SPAM -> listOf(
            "இப்போது தேவையில்லை, நன்றி",
            "மன்னிக்கவும், இதை பகிர முடியாது",
            "தெளிவாக என்ன விஷயம் சொல்லுங்கள்"
        )
        mode == GreetingMode.IN_MEETING -> listOf(
            "மீட்டிங்கில் உள்ளனர், மெசேஜ் சொல்லுங்கள்",
            "பின்னர் திரும்ப அழைக்கச் சொல்கிறேன்",
            "நான் அவர்களிடம் தெரிவிக்கிறேன்"
        )
        else -> listOf(
            "உங்கள் பெயர் மற்றும் காரணம் சொல்லுங்கள்",
            "அவர்கள் பிஸியாக உள்ளனர், நான் சொல்கிறேன்",
            "சிறிது நேரம் கழித்து அழைக்கவும்"
        )
    }

    fun sanitizeSuggestions(
        rawSuggestions: List<String>,
        targetLanguage: SpeechLanguage,
        category: CallCategory,
        mode: GreetingMode,
        preferTamilOnFallback: Boolean = (targetLanguage == SpeechLanguage.TAMIL)
    ): List<String> {
        val strictTamil = targetLanguage == SpeechLanguage.TAMIL
        val strictEnglish = targetLanguage == SpeechLanguage.ENGLISH_IN
        val filtered = rawSuggestions.mapNotNull { s ->
            val clean = s.trim().take(64)
            if (clean.isBlank() || containsRomanizedTanglish(clean) || isUnsafeSensitiveShareRequest(clean)) {
                return@mapNotNull null
            }
            when {
                strictTamil -> if (containsTamilUnicode(clean)) clean else null
                strictEnglish -> if (!containsTamilUnicode(clean)) clean else null
                else -> clean // Bilingual AUTO: allow either crisp English or pure Tamil Unicode
            }
        }.take(4)

        if (filtered.size >= 2) return filtered
        return if (strictTamil || (!strictEnglish && preferTamilOnFallback)) {
            defaultTamilUnicodeChipsFor(category, mode)
        } else {
            defaultEnglishChipsFor(category, mode)
        }
    }
}
