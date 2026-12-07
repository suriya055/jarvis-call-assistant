package com.surya.jarvis

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import com.surya.jarvis.call.CallController
import com.surya.jarvis.call.PermissionAudit
import com.surya.jarvis.data.AppThemeMode
import com.surya.jarvis.data.M1Prefs

class JarvisApp : Application() {

    override fun onCreate() {
        super.onCreate()
        applyThemeMode(M1Prefs(this).appThemeMode)
        createNotificationChannels()
        PermissionAudit.auditAll(this, "JarvisApp.onCreate")
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        CallController.onTrimMemory(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        @Suppress("DEPRECATION")
        CallController.onTrimMemory(TRIM_MEMORY_COMPLETE)
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val screeningChannel = NotificationChannel(
            CHANNEL_SCREENING,
            "Jarvis Call Screening",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Active while Jarvis is screening or testing call audio"
        }

        val incomingChannel = NotificationChannel(
            CHANNEL_INCOMING,
            "Incoming Calls",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Incoming call alerts for Jarvis Dialer"
            lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
        }

        manager.createNotificationChannel(screeningChannel)
        manager.createNotificationChannel(incomingChannel)
    }

    companion object {
        const val CHANNEL_SCREENING = "jarvis_screening"
        const val CHANNEL_INCOMING = "jarvis_incoming"

        fun applyThemeMode(mode: AppThemeMode) {
            val nightMode = when (mode) {
                AppThemeMode.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                AppThemeMode.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                AppThemeMode.DARK -> AppCompatDelegate.MODE_NIGHT_YES
            }
            AppCompatDelegate.setDefaultNightMode(nightMode)
        }
    }
}
