package com.surya.jarvis.remote.security

object CredentialRedactor {

    private val aiZaPattern = Regex("""AIza[0-9A-Za-z_-]{20,}""")
    private val queryKeyPattern = Regex("""(?i)([?&]key=|key=|x-goog-api-key[=:]\s*)[^&\s]+""")

    fun redact(value: String, maxLength: Int = 300): String =
        value.replace(aiZaPattern, "[redacted-key]")
            .replace(queryKeyPattern, "$1[redacted]")
            .take(maxLength)
}
