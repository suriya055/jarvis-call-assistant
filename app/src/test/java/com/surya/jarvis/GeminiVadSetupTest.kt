package com.surya.jarvis

import com.surya.jarvis.cloud.GeminiLiveProtocol
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.SessionConfig
import com.surya.jarvis.cloud.SpeechLanguage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class GeminiVadSetupTest {

    @Test
    fun setupUsesLowStartSensitivityAnd120MsPaddingWithDefaultEndSensitivity() {
        val config = SessionConfig(
            apiKey = "test-key",
            modelId = "gemini-2.5-flash-native-audio-preview-12-2025",
            ownerName = "Test",
            language = SpeechLanguage.AUTO,
            greetingMode = GreetingMode.DEFAULT
        )
        val detection = JSONObject(GeminiLiveProtocol.buildSetupJson(config))
            .getJSONObject("setup")
            .getJSONObject("realtimeInputConfig")
            .getJSONObject("automaticActivityDetection")

        assertFalse(detection.getBoolean("disabled"))
        assertEquals("START_SENSITIVITY_LOW", detection.getString("startOfSpeechSensitivity"))
        assertEquals(120, detection.getInt("prefixPaddingMs"))
        assertEquals(600, detection.getInt("silenceDurationMs"))
        assertFalse(detection.has("endOfSpeechSensitivity"))
    }

    @Test
    fun setupSendsConfiguredLowEndOfSpeechSensitivity() {
        val config = SessionConfig(
            apiKey = "test-key",
            modelId = "gemini-2.5-flash-native-audio-preview-12-2025",
            ownerName = "Test",
            language = SpeechLanguage.AUTO,
            greetingMode = GreetingMode.DEFAULT,
            endOfSpeechSensitivity = "LOW"
        )
        val detection = JSONObject(GeminiLiveProtocol.buildSetupJson(config))
            .getJSONObject("setup")
            .getJSONObject("realtimeInputConfig")
            .getJSONObject("automaticActivityDetection")

        assertEquals("END_SENSITIVITY_LOW", detection.getString("endOfSpeechSensitivity"))
    }
}
