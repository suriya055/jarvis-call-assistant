package com.surya.jarvis

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.surya.jarvis.call.PermissionAudit

class JarvisApp : Application() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        PermissionAudit.auditAll(this, "JarvisApp.onCreate")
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
    }
}
