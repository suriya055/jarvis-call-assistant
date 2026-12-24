package com.surya.jarvis.shared.model

enum class CallCategory(val wireValue: String, val displayLabel: String) {
    UNKNOWN("unknown", "Screening"),
    DELIVERY("delivery", "Delivery"),
    PERSONAL("personal", "Personal"),
    BUSINESS("business", "Business"),
    SPAM("spam", "Spam / Sales"),
    SCAM("scam", "OTP / Scam Alert");

    companion object {
        fun fromWire(value: String?): CallCategory {
            val norm = value?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.wireValue == norm } ?: UNKNOWN
        }
    }
}

enum class GreetingMode(val label: String) {
    DEFAULT("Default Screener"),
    DELIVERY("Delivery / Courier"),
    IN_MEETING("In Meeting"),
    ANTI_SPAM("Anti-Spam"),
    CUSTOM("Custom Mission");

    companion object {
        fun fromName(name: String?): GreetingMode =
            entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

enum class SpeechLanguage(val label: String) {
    AUTO("Auto"),
    ENGLISH_IN("English-IN"),
    TAMIL("Tamil"),
    TANGLISH("Tanglish");

    companion object {
        fun fromCode(code: String?): SpeechLanguage =
            entries.firstOrNull { it.name == code } ?: AUTO
    }
}

enum class BrainTranscriptSpeaker {
    CALLER,
    JARVIS;

    companion object {
        fun fromName(name: String?): BrainTranscriptSpeaker =
            entries.firstOrNull { it.name == name } ?: JARVIS
    }
}

enum class RemoteCommandType {
    HANG_UP,
    FLAG_SCAM,
    SAY_TEXT,
    SWITCH_MODE,
    SILENCE_JARVIS;

    companion object {
        fun fromNameOrNull(name: String?): RemoteCommandType? =
            entries.firstOrNull { it.name == name }
    }
}
