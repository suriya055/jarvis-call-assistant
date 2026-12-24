package com.surya.jarvis.data

import android.content.Context
import android.content.SharedPreferences

enum class AppThemeMode(val label: String) {
    SYSTEM("Follow System"),
    LIGHT("Light"),
    DARK("Dark");

    companion object {
        fun fromName(name: String?): AppThemeMode =
            entries.firstOrNull { it.name == name } ?: SYSTEM
    }
}

enum class ScreeningEngineMode(val label: String) {
    REMOTE_BRAIN("Remote Brain (POCO)"),
    AUTO_HYBRID("Auto Hybrid (POCO \u2192 Offline AI)"),
    OFFLINE_AI("Offline AI"),
    OFFLINE_MESSAGE_ONLY("Offline Message Taker");

    val requiresRemoteOnStart: Boolean
        get() = this == REMOTE_BRAIN

    val requiresCloudOnStart: Boolean
        get() = requiresRemoteOnStart

    companion object {
        fun fromName(name: String?): ScreeningEngineMode = when (name) {
            "CLOUD_GEMINI" -> REMOTE_BRAIN
            else -> entries.firstOrNull { it.name == name } ?: AUTO_HYBRID
        }
    }
}

/**
 * Lightweight Milestone 1/2/Offline settings backed by SharedPreferences.
 */
class M1Prefs(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("jarvis_m1_prefs", Context.MODE_PRIVATE)

    init {
        val storedVersion = prefs.getInt(KEY_PREFS_VERSION, 0)
        val migration = M1PrefsMigration.migrate(
            storedVersion = storedVersion,
            halfDuplexEnabled = prefs.getBoolean(KEY_HALF_DUPLEX, false),
            offlineMessageTakerEnabled = prefs.getBoolean(KEY_OFFLINE_MESSAGE_TAKER, false),
            engineModeName = prefs.getString(KEY_ENGINE_MODE, null)
        )
        if (migration.version != storedVersion) {
            prefs.edit()
                .putBoolean(KEY_HALF_DUPLEX, migration.halfDuplexEnabled)
                .putBoolean(KEY_OFFLINE_MESSAGE_TAKER, migration.offlineMessageTakerEnabled)
                .putString(KEY_ENGINE_MODE, migration.engineMode.name)
                .putInt(KEY_PREFS_VERSION, migration.version)
                .apply()
        }
    }

    var autoScreenUnknown: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SCREEN, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SCREEN, value).apply()

    var skipContactsAndStarred: Boolean
        get() = prefs.getBoolean(KEY_SKIP_CONTACTS, true)
        set(value) = prefs.edit().putBoolean(KEY_SKIP_CONTACTS, value).apply()

    var ringDelaySec: Int
        get() = prefs.getInt(KEY_RING_DELAY_SEC, 4).coerceIn(0, 15)
        set(value) = prefs.edit().putInt(KEY_RING_DELAY_SEC, value.coerceIn(0, 15)).apply()

    var acousticFallbackEnabled: Boolean
        get() = prefs.getBoolean(KEY_ACOUSTIC_FALLBACK, false)
        set(value) = prefs.edit().putBoolean(KEY_ACOUSTIC_FALLBACK, value).apply()

    var halfDuplexEnabled: Boolean
        get() = prefs.getBoolean(KEY_HALF_DUPLEX, false)
        set(value) = prefs.edit().putBoolean(KEY_HALF_DUPLEX, value).apply()

    var maxCallMinutes: Int
        get() = M1PrefsMigration.clampMaxCallMinutes(
            prefs.getInt(KEY_MAX_CALL_MINUTES, M1PrefsMigration.DEFAULT_MAX_CALL_MINUTES)
        )
        set(value) = prefs.edit().putInt(
            KEY_MAX_CALL_MINUTES,
            M1PrefsMigration.clampMaxCallMinutes(value)
        ).apply()

    var appThemeMode: AppThemeMode
        get() = AppThemeMode.fromName(prefs.getString(KEY_THEME_MODE, AppThemeMode.SYSTEM.name))
        set(value) = prefs.edit().putString(KEY_THEME_MODE, value.name).apply()

    var engineMode: ScreeningEngineMode
        get() = ScreeningEngineMode.fromName(prefs.getString(KEY_ENGINE_MODE, ScreeningEngineMode.AUTO_HYBRID.name))
        set(value) {
            prefs.edit()
                .putString(KEY_ENGINE_MODE, value.name)
                .putBoolean(KEY_OFFLINE_MESSAGE_TAKER, value == ScreeningEngineMode.OFFLINE_MESSAGE_ONLY)
                .apply()
        }

    var offlineMessageTakerEnabled: Boolean
        get() = engineMode == ScreeningEngineMode.OFFLINE_MESSAGE_ONLY
        set(value) {
            engineMode = if (value) ScreeningEngineMode.OFFLINE_MESSAGE_ONLY else ScreeningEngineMode.OFFLINE_AI
        }

    companion object {
        private const val KEY_AUTO_SCREEN = "auto_screen_unknown"
        private const val KEY_SKIP_CONTACTS = "skip_contacts_starred"
        private const val KEY_RING_DELAY_SEC = "ring_delay_sec"
        private const val KEY_ACOUSTIC_FALLBACK = "acoustic_fallback"
        private const val KEY_HALF_DUPLEX = "half_duplex"
        private const val KEY_MAX_CALL_MINUTES = "max_call_minutes"
        private const val KEY_OFFLINE_MESSAGE_TAKER = "offline_message_taker"
        private const val KEY_ENGINE_MODE = "screening_engine_mode"
        private const val KEY_THEME_MODE = "app_theme_mode"
        private const val KEY_PREFS_VERSION = "prefs_version"
    }
}

object M1PrefsMigration {
    const val CURRENT_VERSION = 4
    const val DEFAULT_MAX_CALL_MINUTES = 3
    const val MIN_CALL_MINUTES = 1
    const val MAX_CALL_MINUTES = 5

    fun clampMaxCallMinutes(minutes: Int): Int = minutes.coerceIn(MIN_CALL_MINUTES, MAX_CALL_MINUTES)

    data class State(
        val version: Int,
        val halfDuplexEnabled: Boolean,
        val offlineMessageTakerEnabled: Boolean = false,
        val engineMode: ScreeningEngineMode = ScreeningEngineMode.AUTO_HYBRID
    )

    fun migrate(
        storedVersion: Int,
        halfDuplexEnabled: Boolean,
        offlineMessageTakerEnabled: Boolean = false,
        engineModeName: String? = null
    ): State {
        val resolvedHalfDuplex = if (storedVersion < 1) false else halfDuplexEnabled
        val resolvedOfflineTaker = if (storedVersion < 2) false else offlineMessageTakerEnabled
        val resolvedMode = when {
            storedVersion >= 4 && engineModeName != null -> ScreeningEngineMode.fromName(engineModeName)
            storedVersion == 3 && engineModeName != null -> {
                val prev = ScreeningEngineMode.fromName(engineModeName)
                if (prev == ScreeningEngineMode.REMOTE_BRAIN) ScreeningEngineMode.AUTO_HYBRID else prev
            }
            resolvedOfflineTaker -> ScreeningEngineMode.OFFLINE_MESSAGE_ONLY
            else -> ScreeningEngineMode.AUTO_HYBRID
        }
        return if (storedVersion < CURRENT_VERSION) {
            State(
                version = CURRENT_VERSION,
                halfDuplexEnabled = resolvedHalfDuplex,
                offlineMessageTakerEnabled = resolvedMode == ScreeningEngineMode.OFFLINE_MESSAGE_ONLY,
                engineMode = resolvedMode
            )
        } else {
            State(storedVersion, resolvedHalfDuplex, resolvedMode == ScreeningEngineMode.OFFLINE_MESSAGE_ONLY, resolvedMode)
        }
    }
}
