package com.surya.jarvis.security

/**
 * Validates and sanitizes external `tel:` intents before pre-filling the dialer UI.
 * Rejects control characters and potentially dangerous MMI/USSD/service codes from untrusted callers.
 */
object TelIntentSanitizer {

    private const val MAX_LENGTH = 32
    private val allowedChars = Regex("""[^0-9+*#,;]""")

    data class Result(
        val number: String,
        val rejectedReason: String? = null
    )

    fun sanitize(scheme: String?, rawSchemeSpecificPart: String?): Result {
        if (!scheme.equals("tel", ignoreCase = true)) {
            return Result("")
        }
        val raw = rawSchemeSpecificPart
            ?.substringBefore('?')
            ?.substringBefore(';')
            ?.trim()
            .orEmpty()
        if (raw.isEmpty()) return Result("")

        if (raw.any { it.isISOControl() }) {
            return Result("", "Rejected tel URI with control characters")
        }

        val cleaned = raw.replace(allowedChars, "").take(MAX_LENGTH)
        if (cleaned.isEmpty()) {
            return Result("", "Rejected empty or invalid tel URI")
        }

        // Block external USSD/MMI codes (*#..., #..., *21*..., *43#, etc.)
        if (cleaned.startsWith("*") || cleaned.startsWith("#") || cleaned.endsWith("#")) {
            return Result("", "Blocked MMI/USSD code from external tel intent")
        }

        return Result(cleaned)
    }
}
