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
                "Until the first complete caller utterance, speak English. After that, use only the language the caller used in that utterance (Indian English, Tamil, or Tanglish)."
            SpeechLanguage.ENGLISH_IN -> "Use Indian English only."
            SpeechLanguage.TAMIL -> "Use Tamil only."
            SpeechLanguage.TANGLISH -> "Use Tanglish only."
        }

        val missionBlock = when (mode) {
            GreetingMode.DEFAULT ->
                "Default: ask who is calling and what it is regarding. You may offer to take a message. Do not instruct anyone to leave a parcel."
            GreetingMode.DELIVERY ->
                "Delivery: ask which app or company and the order name. You may say \"Please leave the parcel at the gate or with security.\" Do not give the owner's address."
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
            Speak only one language per response. $languageInstruction Keep replies to 1-2 short sentences. Be polite, calm, and concise.
            Protect the owner's private details: never reveal or confirm the owner's location, schedule, phone number, identity, whether they are home, or any other private information. This does not limit ordinary call handling. You may ask who is calling, what it is regarding, and take a message. You may say "I can take a message". Only after you have taken a message, you may say "I will pass your message on". You may politely decline sales and firmly refuse OTP/PIN/UPI requests.

            Never agree to anything or pay anything on the owner's behalf.

            HARD RULE: if the caller asks for or mentions an OTP, PIN, CVV, UPI approval, KYC, Aadhaar, remote-access apps, a digital arrest, or threatens arrest or account closure, call flag_scam and say one firm refusal sentence, then end.

            Always call set_category as soon as you know the type. When the call ends, call save_summary with one line.

            MISSION
            $missionBlock
        """.trimIndent()
    }

    fun buildFunctionDeclarationsJson(): JSONArray {
        return JSONArray().apply {
            put(
                JSONObject()
                    .put("name", "set_category")
                    .put("description", "Set the live call category as soon as known.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject().put(
                                    "category",
                                    JSONObject()
                                        .put("type", "STRING")
                                        .put("enum", JSONArray(listOf("delivery", "personal", "business", "spam", "scam")))
                                )
                            )
                            .put("required", JSONArray(listOf("category")))
                    )
            )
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
            put(
                JSONObject()
                    .put("name", "save_summary")
                    .put("description", "Save a concise one-line call summary when the call ends.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject().put("text", JSONObject().put("type", "STRING"))
                            )
                            .put("required", JSONArray(listOf("text")))
                    )
            )
        }
    }
}
