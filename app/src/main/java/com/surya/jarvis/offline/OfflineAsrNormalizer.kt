package com.surya.jarvis.offline

/**
 * Normalizes common streaming STT spacing/phonetic artifacts (e.g., spaced-out acronyms and
 * Indian-English/Tanglish brand/scam terms) before ScamGuard and intent/slot classification.
 */
object OfflineAsrNormalizer {

    private val replacements: List<Pair<Regex, String>> = listOf(
        Regex("""\bo[\s.\-]+t[\s.\-]+[pb]\b""", RegexOption.IGNORE_CASE) to "otp",
        Regex("""\b(?:oh?\s+t(?:ea|ee)\s+p(?:ea|ee)|o\s+tea\s+p|o\s+tippy|auto\s+p|all\s+t\s+p)\b""", RegexOption.IGNORE_CASE) to "otp",
        Regex("""\bu[\s.\-]+p[\s.\-]+i\b""", RegexOption.IGNORE_CASE) to "upi",
        Regex("""\b(?:you\s+pea\s+eye|you\s+p\s+i|u\s+p\s+eye|u\s+pea\s+eye)\b""", RegexOption.IGNORE_CASE) to "upi",
        Regex("""\bk[\s.\-]+y[\s.\-]+[cs]\b""", RegexOption.IGNORE_CASE) to "kyc",
        Regex("""\b(?:k\s+why\s+see|kay\s+why\s+sea|k\s+y\s+sea|kay\s+y\s+see|gay\s+why\s+see)\b""", RegexOption.IGNORE_CASE) to "kyc",
        Regex("""\bc[\s.\-]+v[\s.\-]+[vb]\b""", RegexOption.IGNORE_CASE) to "cvv",
        Regex("""\b(?:see\s+vee\s+vee|sea\s+vee\s+vee)\b""", RegexOption.IGNORE_CASE) to "cvv",
        Regex("""\bp[\s.\-]+i[\s.\-]+n\b""", RegexOption.IGNORE_CASE) to "pin",
        Regex("""\b(?:pea\s+in|pee\s+in)\b""", RegexOption.IGNORE_CASE) to "pin",
        Regex("""\ba[\s.\-]+t[\s.\-]+m\b""", RegexOption.IGNORE_CASE) to "atm",
        Regex("""\bc[\s.\-]+b[\s.\-]+i\b""", RegexOption.IGNORE_CASE) to "cbi",
        Regex("""\b(?:see\s+bee\s+eye|c\s+b\s+eye)\b""", RegexOption.IGNORE_CASE) to "cbi",
        Regex("""\bh[\s.\-]+r\b""", RegexOption.IGNORE_CASE) to "hr",
        Regex("""\bany\s+(?:desk|disk)\b""", RegexOption.IGNORE_CASE) to "anydesk",
        Regex("""\b(?:ani|annie)\s+desk\b""", RegexOption.IGNORE_CASE) to "anydesk",
        Regex("""\bteam\s+(?:viewer|weaver|fever)\b""", RegexOption.IGNORE_CASE) to "teamviewer",
        Regex("""\b(?:adhaar|aadhar|adhar|a\s*d\s*h\s*a(?:\s*a)?\s*r)\b""", RegexOption.IGNORE_CASE) to "aadhaar",
        Regex("""\b(?:swigy|swiggi|swigi|sweetie\s+delivery)\b""", RegexOption.IGNORE_CASE) to "swiggy",
        Regex("""\b(?:zomatto|somato)\b""", RegexOption.IGNORE_CASE) to "zomato",
        Regex("""\b(?:blue\s+dart|bluedart)\b""", RegexOption.IGNORE_CASE) to "bluedart",
        Regex("""\b(?:flip\s+kart|flipcard)\b""", RegexOption.IGNORE_CASE) to "flipkart",
        Regex("""\b(?:jervis|jarves|job\s+as)\b""", RegexOption.IGNORE_CASE) to "jarvis",
        Regex("""\bpre[\s-]+approved\b""", RegexOption.IGNORE_CASE) to "pre-approved"
    )

    fun normalize(rawTranscript: String): String {
        var text = rawTranscript.trim()
        if (text.isEmpty()) return ""
        for ((pattern, replacement) in replacements) {
            text = pattern.replace(text, replacement)
        }
        return text.replace(Regex("""\s+"""), " ").trim()
    }
}
