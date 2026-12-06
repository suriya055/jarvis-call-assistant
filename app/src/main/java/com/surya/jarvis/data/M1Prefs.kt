package com.surya.jarvis.data

import android.content.Context
import android.content.SharedPreferences

/**
 * Lightweight Milestone 1 settings backed by SharedPreferences.
 */
class M1Prefs(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("jarvis_m1_prefs", Context.MODE_PRIVATE)

    init {
        val storedVersion = prefs.getInt(KEY_PREFS_VERSION, 0)
        val migration = M1PrefsMigration.migrate(
            storedVersion = storedVersion,
            halfDuplexEnabled = prefs.getBoolean(KEY_HALF_DUPLEX, false),
            offlineMessageTakerEnabled = prefs.getBoolean(KEY_OFFLINE_MESSAGE_TAKER, false)
        )
        if (migration.version != storedVersion) {
            prefs.edit()
                .putBoolean(KEY_HALF_DUPLEX, migration.halfDuplexEnabled)
                .putBoolean(KEY_OFFLINE_MESSAGE_TAKER, migration.offlineMessageTakerEnabled)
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
        get() = prefs.getInt(KEY_MAX_CALL_MINUTES, 3).coerceIn(1, 10)
        set(value) = prefs.edit().putInt(KEY_MAX_CALL_MINUTES, value.coerceIn(1, 10)).apply()

    var offlineMessageTakerEnabled: Boolean
        get() = prefs.getBoolean(KEY_OFFLINE_MESSAGE_TAKER, false)
        set(value) = prefs.edit().putBoolean(KEY_OFFLINE_MESSAGE_TAKER, value).apply()

    companion object {
        private const val KEY_AUTO_SCREEN = "auto_screen_unknown"
        private const val KEY_SKIP_CONTACTS = "skip_contacts_starred"
        private const val KEY_RING_DELAY_SEC = "ring_delay_sec"
        private const val KEY_ACOUSTIC_FALLBACK = "acoustic_fallback"
        private const val KEY_HALF_DUPLEX = "half_duplex"
        private const val KEY_MAX_CALL_MINUTES = "max_call_minutes"
        private const val KEY_OFFLINE_MESSAGE_TAKER = "offline_message_taker"
        private const val KEY_PREFS_VERSION = "prefs_version"
    }
}

object M1PrefsMigration {
    const val CURRENT_VERSION = 2

    data class State(
        val version: Int,
        val halfDuplexEnabled: Boolean,
        val offlineMessageTakerEnabled: Boolean = false
    )

    fun migrate(
        storedVersion: Int,
        halfDuplexEnabled: Boolean,
        offlineMessageTakerEnabled: Boolean = false
    ): State {
        val resolvedHalfDuplex = if (storedVersion < 1) false else halfDuplexEnabled
        val resolvedOfflineTaker = if (storedVersion < 2) false else offlineMessageTakerEnabled
        return if (storedVersion < CURRENT_VERSION) {
            State(
                version = CURRENT_VERSION,
                halfDuplexEnabled = resolvedHalfDuplex,
                offlineMessageTakerEnabled = resolvedOfflineTaker
            )
        } else {
            State(storedVersion, resolvedHalfDuplex, resolvedOfflineTaker)
        }
    }
}
