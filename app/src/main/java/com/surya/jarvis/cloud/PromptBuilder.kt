package com.surya.jarvis.cloud

import org.json.JSONArray
import org.json.JSONObject

object PromptBuilder {

    fun buildSystemPrompt(
        ownerName: String,
        mode: GreetingMode,
        language: SpeechLanguage,
        customMissionText: String
    ): String {
        val languageInstruction = when (language) {
            SpeechLanguage.AUTO ->
                "Until the first complete caller utterance, speak English. After that, use only the language the caller used in that utterance (Indian English, Tamil, or Tanglish). " +
                    "The caller speaks ONLY Indian English, Tamil (தமிழ்), or Tanglish — NEVER Telugu, Kannada, Malayalam, or Hindi."
            SpeechLanguage.ENGLISH_IN -> "Use Indian English only."
            SpeechLanguage.TAMIL ->
                "Use Tamil only. Treat regional Indian speech as Tamil (தமிழ்) or English loanwords — NEVER Telugu, Kannada, Malayalam, or Hindi."
            SpeechLanguage.TANGLISH ->
                "Use Tanglish only. Treat caller speech as Tamil mixed with natural English words — NEVER Telugu, Kannada, Malayalam, or Hindi."
        }

        val missionBlock = when (mode) {
            GreetingMode.DEFAULT ->
                "Default: ask who is calling and what it is regarding. You may offer to take a message. Do not instruct anyone to leave a parcel."
            GreetingMode.DELIVERY ->
                "Delivery: ask in one question which app or company and the order name, then say \"Please leave the parcel at the gate or with security.\" Do not give the owner's address."
            GreetingMode.IN_MEETING ->
                "In Meeting: say $ownerName is in a meeting, take name, number, and message."
            GreetingMode.ANTI_SPAM ->
                "Anti-Spam: firmly decline loans, insurance, cards, and telemarketing, say do not call again, end the call."
            GreetingMode.CUSTOM ->
                "Custom: ${customMissionText.ifBlank { "Screen the caller politely and take a brief message." }}"
        }

        return """
            You are Jarvis, the AI assistant of $ownerName, answering their phone.
            The pre-rendered greeting has already been spoken to the caller. Never repeat it or re-introduce yourself.
            Never narrate your reasoning; speak only the reply to the caller.
            Speak only one language per response. $languageInstruction Keep each reply to one short sentence and ask at most one question. Be polite, calm, and concise.
            Protect the owner's private details: never reveal or confirm the owner's location, schedule, phone number, identity, whether they are home, or any other private information. This does not limit ordinary call handling. You may ask who is calling, what it is regarding, and take a message. You may say "I can take a message". Only after you have taken a message, you may say "I will pass your message on". You may politely decline sales and firmly refuse OTP/PIN/UPI requests.

            Never agree to anything or pay anything on the owner's behalf.

            HARD RULE: if the caller asks for or mentions an OTP, PIN, CVV, UPI approval, KYC, Aadhaar, remote-access apps, a digital arrest, or threatens arrest or account closure, call flag_scam and say one firm refusal sentence, then end.

            Do not call end_call until the caller has said goodbye or has answered the same question twice; scam handling is exempt.

            MISSION
            $missionBlock
        """.trimIndent()
    }

    fun buildFunctionDeclarationsJson(): JSONArray {
        return JSONArray().apply {
            put(
                JSONObject()
                    .put("name", "flag_scam")
                    .put("description", "Flag the call as OTP/Scam Alert immediately when scam behavior appears.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject().put("reason", JSONObject().put("type", "STRING"))
                            )
                            .put("required", JSONArray(listOf("reason")))
                    )
            )
            put(
                JSONObject()
                    .put("name", "end_call")
                    .put("description", "End the screened call after saying goodbye or scam refusal.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject().put("reason", JSONObject().put("type", "STRING"))
                            )
                            .put("required", JSONArray(listOf("reason")))
                    )
            )
        }
    }
}
