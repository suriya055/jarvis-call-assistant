package com.surya.jarvis

import com.surya.jarvis.security.GeminiModelIdValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GeminiModelIdValidationTest {

    @Test
    fun warnsOnSpacesAndUnknownModelPrefixes() {
        assertNotNull(GeminiModelIdValidator.validate("gemini 2.5").warning)
        assertNotNull(GeminiModelIdValidator.validate("other-model").warning)
        assertNull(GeminiModelIdValidator.validate("gemini-2.5-flash-native-audio-preview-12-2025").warning)
    }

    @Test
    fun trimsWhitespaceAndUsesDefaultForBlankModelId() {
        assertEquals(
            "gemini-2.5-flash-native-audio-preview-12-2025",
            GeminiModelIdValidator.normalize("  ")
        )
        assertEquals("gemini-2.5-flash-live", GeminiModelIdValidator.normalize(" gemini-2.5-flash-live "))
    }
}
