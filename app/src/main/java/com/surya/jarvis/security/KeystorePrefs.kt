package com.surya.jarvis.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import com.surya.jarvis.call.ScreeningPolicy
import com.surya.jarvis.cloud.GreetingMode
import com.surya.jarvis.cloud.SpeechLanguage
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores API keys encrypted with an Android Keystore AES-GCM key and M2 screening preferences.
 */
class KeystorePrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("jarvis_m2_secure_prefs", Context.MODE_PRIVATE)

    var geminiApiKey: String
        get() = decrypt(prefs.getString(KEY_GEMINI_API_ENC, null)).orEmpty()
        set(value) {
            if (value.isBlank()) {
                prefs.edit().remove(KEY_GEMINI_API_ENC).apply()
            } else {
                prefs.edit().putString(KEY_GEMINI_API_ENC, encrypt(value.trim())).apply()
            }
        }

    var geminiModelId: String
        get() = GeminiModelIdValidator.normalize(
            prefs.getString(KEY_GEMINI_MODEL, DEFAULT_GEMINI_LIVE_MODEL).orEmpty()
        )
        set(value) = prefs.edit().putString(KEY_GEMINI_MODEL, GeminiModelIdValidator.normalize(value)).apply()

    var lastConnectionError: String
        get() = prefs.getString(KEY_LAST_CONNECTION_ERROR, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_LAST_CONNECTION_ERROR, value.take(300)).apply()

    var voiceEnglish: String
        get() = prefs.getString(KEY_VOICE_ENGLISH, DEFAULT_VOICE_ENGLISH) ?: DEFAULT_VOICE_ENGLISH
        set(value) = prefs.edit().putString(KEY_VOICE_ENGLISH, value.trim().ifBlank { DEFAULT_VOICE_ENGLISH }).apply()

    var voiceTamil: String
        get() = prefs.getString(KEY_VOICE_TAMIL, DEFAULT_VOICE_TAMIL) ?: DEFAULT_VOICE_TAMIL
        set(value) = prefs.edit().putString(KEY_VOICE_TAMIL, value.trim().ifBlank { DEFAULT_VOICE_TAMIL }).apply()

    var voiceTanglish: String
        get() = prefs.getString(KEY_VOICE_TANGLISH, DEFAULT_VOICE_TANGLISH) ?: DEFAULT_VOICE_TANGLISH
        set(value) = prefs.edit().putString(KEY_VOICE_TANGLISH, value.trim().ifBlank { DEFAULT_VOICE_TANGLISH }).apply()

    fun resolvedVoiceFor(lang: SpeechLanguage = language): String =
        ScreeningPolicy.resolveLiveVoice(lang, voiceEnglish, voiceTamil, voiceTanglish)

    var ownerName: String
        get() = prefs.getString(KEY_OWNER_NAME, "Surya") ?: "Surya"
        set(value) = prefs.edit().putString(KEY_OWNER_NAME, value.trim().ifBlank { "Surya" }).apply()

    var language: SpeechLanguage
        get() = SpeechLanguage.fromCode(prefs.getString(KEY_LANGUAGE, SpeechLanguage.AUTO.name))
        set(value) = prefs.edit().putString(KEY_LANGUAGE, value.name).apply()

    var reduceGeminiThinking: Boolean
        get() = prefs.getBoolean(KEY_REDUCE_GEMINI_THINKING, true)
        set(value) = prefs.edit().putBoolean(KEY_REDUCE_GEMINI_THINKING, value).apply()

    var saveTranscriptsForDebug: Boolean
        get() = prefs.getBoolean(KEY_SAVE_TRANSCRIPTS_FOR_DEBUG, false)
        set(value) = prefs.edit().putBoolean(KEY_SAVE_TRANSCRIPTS_FOR_DEBUG, value).apply()

    var latencyTestLogging: Boolean
        get() = prefs.getBoolean(KEY_LATENCY_TEST_LOGGING, false)
        set(value) = prefs.edit().putBoolean(KEY_LATENCY_TEST_LOGGING, value).apply()

    var vadStartSensitivity: String
        get() = prefs.getString(KEY_VAD_START_SENSITIVITY, "LOW").validatedChoice("LOW", "HIGH")
        set(value) = prefs.edit().putString(KEY_VAD_START_SENSITIVITY, value.validatedChoice("LOW", "HIGH")).apply()

    var vadEndSensitivity: String
        get() = prefs.getString(KEY_VAD_END_SENSITIVITY, "DEFAULT").validatedChoice("DEFAULT", "LOW", "HIGH")
        set(value) = prefs.edit().putString(KEY_VAD_END_SENSITIVITY, value.validatedChoice("DEFAULT", "LOW", "HIGH")).apply()

    var vadPrefixPaddingMs: Int
        get() = prefs.getInt(KEY_VAD_PREFIX_PADDING_MS, 120).coerceIn(0, 1_000)
        set(value) = prefs.edit().putInt(KEY_VAD_PREFIX_PADDING_MS, value.coerceIn(0, 1_000)).apply()

    var vadSilenceDurationMs: Int
        get() = prefs.getInt(KEY_VAD_SILENCE_DURATION_MS, 600).coerceIn(100, 5_000)
        set(value) = prefs.edit().putInt(KEY_VAD_SILENCE_DURATION_MS, value.coerceIn(100, 5_000)).apply()

    var greetingMode: GreetingMode
        get() = GreetingMode.fromName(prefs.getString(KEY_MODE, GreetingMode.DEFAULT.name))
        set(value) = prefs.edit().putString(KEY_MODE, value.name).apply()

    var customMissionText: String
        get() = prefs.getString(KEY_CUSTOM_MISSION, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_CUSTOM_MISSION, value).apply()

    var userScamKeywordsRaw: String
        get() = prefs.getString(KEY_USER_SCAM_KEYWORDS, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_USER_SCAM_KEYWORDS, value).apply()

    fun userScamKeywords(): List<String> =
        userScamKeywordsRaw.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    private fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val packed = ByteArray(1 + iv.size + ct.size)
        packed[0] = iv.size.toByte()
        System.arraycopy(iv, 0, packed, 1, iv.size)
        System.arraycopy(ct, 0, packed, 1 + iv.size, ct.size)
        return Base64.encodeToString(packed, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String?): String? {
        if (encoded.isNullOrBlank()) return null
        return try {
            val packed = Base64.decode(encoded, Base64.NO_WRAP)
            val ivLen = packed[0].toInt() and 0xFF
            val iv = packed.copyOfRange(1, 1 + ivLen)
            val ct = packed.copyOfRange(1 + ivLen, packed.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.e(TAG, "Failed decrypting Keystore secret", e)
            null
        }
    }

    companion object {
        private const val TAG = "JarvisKeystorePrefs"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "jarvis_api_key_aes"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_GEMINI_API_ENC = "gemini_api_key_enc"
        private const val KEY_GEMINI_MODEL = "gemini_model_id"
        private const val KEY_LAST_CONNECTION_ERROR = "last_gemini_connection_error"
        private const val KEY_VOICE_ENGLISH = "voice_name_en"
        private const val KEY_VOICE_TAMIL = "voice_name_ta"
        private const val KEY_VOICE_TANGLISH = "voice_name_tanglish"
        private const val KEY_OWNER_NAME = "owner_name"
        private const val KEY_LANGUAGE = "speech_language"
        private const val KEY_REDUCE_GEMINI_THINKING = "reduce_gemini_thinking"
        private const val KEY_SAVE_TRANSCRIPTS_FOR_DEBUG = "save_transcripts_for_debug"
        private const val KEY_LATENCY_TEST_LOGGING = "latency_test_logging"
        private const val KEY_VAD_START_SENSITIVITY = "vad_start_sensitivity"
        private const val KEY_VAD_END_SENSITIVITY = "vad_end_sensitivity"
        private const val KEY_VAD_PREFIX_PADDING_MS = "vad_prefix_padding_ms"
        private const val KEY_VAD_SILENCE_DURATION_MS = "vad_silence_duration_ms"
        private const val KEY_MODE = "greeting_mode"
        private const val KEY_CUSTOM_MISSION = "custom_mission"
        private const val KEY_USER_SCAM_KEYWORDS = "user_scam_keywords"

        const val DEFAULT_GEMINI_LIVE_MODEL = "gemini-2.5-flash-native-audio-preview-12-2025"
        const val DEFAULT_VOICE_ENGLISH = "Charon"
        const val DEFAULT_VOICE_TAMIL = "Kore"
        const val DEFAULT_VOICE_TANGLISH = "Kore"
        val PREBUILT_VOICES = listOf("Charon", "Kore", "Aoede", "Puck", "Zephyr", "Fenrir", "Leda", "Orus")
    }

    private fun String?.validatedChoice(vararg allowed: String): String =
        this?.takeIf { value -> allowed.any { it == value } } ?: allowed.first()
}
