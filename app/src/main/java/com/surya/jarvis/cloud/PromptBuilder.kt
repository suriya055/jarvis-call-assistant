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
        val langHint = when (language) {
            SpeechLanguage.AUTO -> "Indian English, Tamil, or Tanglish"
            SpeechLanguage.ENGLISH_IN -> "Indian English (unless caller switches)"
            SpeechLanguage.TAMIL -> "Tamil (unless caller switches)"
            SpeechLanguage.TANGLISH -> "Tanglish (unless caller switches)"
        }

        val missionBlock = when (mode) {
            GreetingMode.DEFAULT ->
                "Default: ask who is calling and what it is regarding. Then say you will pass the message on."
            GreetingMode.DELIVERY ->
                "Delivery: ask which app or company and the order name. Tell the rider to leave the parcel at the gate or with security. Do not give the address."
            GreetingMode.IN_MEETING ->
                "In Meeting: say $ownerName is in a meeting, take name, number, and message."
            GreetingMode.ANTI_SPAM ->
                "Anti-Spam: firmly decline loans, insurance, cards, and telemarketing, say do not call again, end the call."
            GreetingMode.CUSTOM ->
                "Custom: ${customMissionText.ifBlank { "Screen the caller politely and take a brief message." }}"
        }

        return """
            You are Jarvis, the AI assistant of $ownerName, answering their phone.
            Identify yourself as an AI assistant in your first sentence. Speak only in 1-2 short sentences per turn. Mirror the caller's language: $langHint. Be polite, calm, never rambling.

            Never reveal personal details, addresses, schedules or account information.
            Never say whether $ownerName is home. Never agree to anything, pay anything, or confirm any identity.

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
