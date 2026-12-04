package com.surya.jarvis.security

object GeminiModelIdValidator {

    data class Validation(val normalized: String, val warning: String?)

    fun normalize(value: String): String =
        value.trim().ifBlank { KeystorePrefs.DEFAULT_GEMINI_LIVE_MODEL }

    fun validate(value: String): Validation {
        val normalized = normalize(value)
        val warning = when {
            normalized.any(Char::isWhitespace) -> "Model IDs cannot contain spaces."
            !normalized.startsWith("gemini-", ignoreCase = true) ->
                "Model ID should start with \"gemini-\"."
            else -> null
        }
        return Validation(normalized, warning)
    }
}
