package com.surya.jarvis.remote.security

import android.content.Context
import android.content.SharedPreferences
import com.surya.jarvis.remote.audio.PocoTtsSynthesizer
import com.surya.jarvis.shared.model.GreetingMode
import com.surya.jarvis.shared.model.SpeechLanguage
import com.surya.jarvis.shared.protocol.ProtocolConstants
import java.util.UUID

class RemoteKeystorePrefs internal constructor(
    private val prefs: SharedPreferences
) {

    constructor(context: Context) : this(
        context.getSharedPreferences("jarvis_remote_brain_prefs", Context.MODE_PRIVATE)
    )

    var serverId: String
        get() {
            val existing = prefs.getString(KEY_SERVER_ID, null).orEmpty()
            if (existing.isNotBlank()) return existing
            val created = "poco-${UUID.randomUUID()}"
            prefs.edit().putString(KEY_SERVER_ID, created).apply()
            return created
        }
        set(value) = prefs.edit().putString(KEY_SERVER_ID, value.trim()).apply()

    var listenPort: Int
        get() = prefs.getInt(KEY_LISTEN_PORT, ProtocolConstants.DEFAULT_BRIDGE_PORT).coerceIn(1024, 65535)
        set(value) = prefs.edit().putInt(KEY_LISTEN_PORT, value.coerceIn(1024, 65535)).apply()

    var serverEnabled: Boolean
        get() = prefs.getBoolean(KEY_SERVER_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_SERVER_ENABLED, value).apply()

    var ownerName: String
        get() = KeystoreCrypto.decryptPrefString(prefs.getString(KEY_OWNER_NAME, null))
            ?.takeIf { it.isNotBlank() } ?: "Surya"
        set(value) = prefs.edit().putString(
            KEY_OWNER_NAME,
            KeystoreCrypto.encryptPrefString(value.trim().ifBlank { "Surya" })
        ).apply()

    var language: SpeechLanguage
        get() = SpeechLanguage.fromCode(prefs.getString(KEY_LANGUAGE, SpeechLanguage.AUTO.name))
        set(value) = prefs.edit().putString(KEY_LANGUAGE, value.name).apply()

    var greetingMode: GreetingMode
        get() = GreetingMode.fromName(prefs.getString(KEY_MODE, GreetingMode.DEFAULT.name))
        set(value) = prefs.edit().putString(KEY_MODE, value.name).apply()

    var customMissionText: String
        get() = KeystoreCrypto.decryptPrefString(prefs.getString(KEY_CUSTOM_MISSION, null)).orEmpty()
        set(value) = prefs.edit().putString(
            KEY_CUSTOM_MISSION,
            KeystoreCrypto.encryptPrefString(value.trim())
        ).apply()

    var vadSilenceDurationMs: Int
        get() = prefs.getInt(KEY_VAD_SILENCE_MS, 600).coerceIn(100, 5_000)
        set(value) = prefs.edit().putInt(KEY_VAD_SILENCE_MS, value.coerceIn(100, 5_000)).apply()

    var autoReplyEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_REPLY_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_REPLY_ENABLED, value).commit()
        }

    var preferredEnglishMaleVoiceId: String
        get() = prefs.getString(KEY_PREF_EN_MALE_VOICE, "").orEmpty()
            .takeUnless { PocoTtsSynthesizer.isExcludedFemaleVoice(it) }.orEmpty()
        set(value) {
            val clean = value.trim()
            if (clean.isBlank() || PocoTtsSynthesizer.isExcludedFemaleVoice(clean)) {
                prefs.edit().remove(KEY_PREF_EN_MALE_VOICE).apply()
            } else {
                prefs.edit().putString(KEY_PREF_EN_MALE_VOICE, clean).apply()
            }
        }

    var preferredTamilMaleVoiceId: String
        get() = prefs.getString(KEY_PREF_TA_MALE_VOICE, "").orEmpty()
            .takeUnless { PocoTtsSynthesizer.isExcludedFemaleVoice(it) }.orEmpty()
        set(value) {
            val clean = value.trim()
            if (clean.isBlank() || PocoTtsSynthesizer.isExcludedFemaleVoice(clean)) {
                prefs.edit().remove(KEY_PREF_TA_MALE_VOICE).apply()
            } else {
                prefs.edit().putString(KEY_PREF_TA_MALE_VOICE, clean).apply()
            }
        }

    var ttsSpeechRate: Float
        get() = PocoTtsSynthesizer.clampSpeechRate(
            prefs.getFloat(KEY_TTS_SPEECH_RATE, PocoTtsSynthesizer.DEFAULT_SPEECH_RATE)
        )
        set(value) = prefs.edit().putFloat(
            KEY_TTS_SPEECH_RATE,
            PocoTtsSynthesizer.clampSpeechRate(value)
        ).apply()

    var ttsPitch: Float
        get() = PocoTtsSynthesizer.clampPitch(
            prefs.getFloat(KEY_TTS_PITCH, PocoTtsSynthesizer.DEFAULT_PITCH)
        )
        set(value) = prefs.edit().putFloat(
            KEY_TTS_PITCH,
            PocoTtsSynthesizer.clampPitch(value)
        ).apply()

    var callOutputGain: Float
        get() = PocoTtsSynthesizer.clampOutputGain(
            prefs.getFloat(KEY_CALL_OUTPUT_GAIN, PocoTtsSynthesizer.DEFAULT_OUTPUT_GAIN)
        )
        set(value) = prefs.edit().putFloat(
            KEY_CALL_OUTPUT_GAIN,
            PocoTtsSynthesizer.clampOutputGain(value)
        ).apply()

    fun voiceTuningSnapshot(): PocoTtsSynthesizer.VoiceTuningConfig =
        PocoTtsSynthesizer.VoiceTuningConfig(
            preferredEnglishVoiceId = preferredEnglishMaleVoiceId,
            preferredTamilVoiceId = preferredTamilMaleVoiceId,
            speechRate = ttsSpeechRate,
            pitch = ttsPitch,
            outputGain = callOutputGain
        )

    fun resetVoiceTuningDefaults(): PocoTtsSynthesizer.VoiceTuningConfig {
        prefs.edit()
            .remove(KEY_PREF_EN_MALE_VOICE)
            .remove(KEY_PREF_TA_MALE_VOICE)
            .putFloat(KEY_TTS_SPEECH_RATE, PocoTtsSynthesizer.DEFAULT_SPEECH_RATE)
            .putFloat(KEY_TTS_PITCH, PocoTtsSynthesizer.DEFAULT_PITCH)
            .putFloat(KEY_CALL_OUTPUT_GAIN, PocoTtsSynthesizer.DEFAULT_OUTPUT_GAIN)
            .apply()
        return voiceTuningSnapshot()
    }

    var pairedClientId: String
        get() = prefs.getString(KEY_PAIRED_CLIENT_ID, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_PAIRED_CLIENT_ID, value.trim()).apply()

    var pairedClientName: String
        get() = prefs.getString(KEY_PAIRED_CLIENT_NAME, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_PAIRED_CLIENT_NAME, value.trim()).apply()

    var pairedTokenHash: String
        get() = KeystoreCrypto.decryptBase64(prefs.getString(KEY_PAIRED_TOKEN_HASH_ENC, null)).orEmpty()
        set(value) {
            if (value.isBlank()) {
                prefs.edit().remove(KEY_PAIRED_TOKEN_HASH_ENC).apply()
            } else {
                prefs.edit().putString(KEY_PAIRED_TOKEN_HASH_ENC, KeystoreCrypto.encryptBase64(value.trim())).apply()
            }
        }

    val hasPairedClient: Boolean
        get() = pairedClientId.isNotBlank() && pairedTokenHash.isNotBlank()

    fun savePairedClient(clientId: String, clientName: String, tokenHashHex: String) {
        pairedClientId = clientId
        pairedClientName = clientName.ifBlank { "Redmi Bridge" }
        pairedTokenHash = tokenHashHex
    }

    fun clearPairedClient() {
        prefs.edit()
            .remove(KEY_PAIRED_CLIENT_ID)
            .remove(KEY_PAIRED_CLIENT_NAME)
            .remove(KEY_PAIRED_TOKEN_HASH_ENC)
            .apply()
    }

    companion object {
        private const val KEY_SERVER_ID = "remote_server_id"
        private const val KEY_LISTEN_PORT = "remote_listen_port"
        private const val KEY_SERVER_ENABLED = "remote_server_enabled"
        private const val KEY_OWNER_NAME = "remote_owner_name"
        private const val KEY_LANGUAGE = "remote_language"
        private const val KEY_MODE = "remote_mode"
        private const val KEY_CUSTOM_MISSION = "remote_custom_mission"
        private const val KEY_VAD_SILENCE_MS = "remote_vad_silence_ms"
        private const val KEY_PAIRED_CLIENT_ID = "remote_paired_client_id"
        private const val KEY_AUTO_REPLY_ENABLED = "remote_auto_reply_enabled"
        private const val KEY_PAIRED_CLIENT_NAME = "remote_paired_client_name"
        private const val KEY_PAIRED_TOKEN_HASH_ENC = "remote_paired_token_hash_enc"
        private const val KEY_PREF_EN_MALE_VOICE = "remote_pref_en_male_voice"
        private const val KEY_PREF_TA_MALE_VOICE = "remote_pref_ta_male_voice"
        private const val KEY_TTS_SPEECH_RATE = "remote_tts_speech_rate"
        private const val KEY_TTS_PITCH = "remote_tts_pitch"
        private const val KEY_CALL_OUTPUT_GAIN = "remote_call_output_gain"
    }
}
