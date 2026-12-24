package com.surya.jarvis.remote.call

object PhoneNumberMask {
    private val phonePattern = Regex("""(?<!\d)\+?\d(?:[\s().-]*\d){9,14}(?!\d)""")

    fun maskText(value: String): String = phonePattern.replace(value) { match ->
        val digits = match.value.filter(Char::isDigit)
        if (digits.length < 10) match.value else "******${digits.takeLast(2)}"
    }

    fun maskNumber(value: String): String = maskText(value)
}
