package com.surya.jarvis.call

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.surya.jarvis.JarvisApp
import com.surya.jarvis.ui.CallActivity

/**
 * Foreground service (phoneCall|microphone) active only while screening / testing call audio.
 */
class JarvisCallService : Service() {

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        PermissionAudit.auditAll(this, "JarvisCallService.onStartCommand")

        val openCallIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, CallActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(this, JarvisApp.CHANNEL_SCREENING)
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setContentTitle("Jarvis Call Screening Active")
            .setContentText("Microphone muted; Audio Lab / call path active")
            .setOngoing(true)
            .setContentIntent(openCallIntent)
            .build()

        startForeground(
            NOTIF_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        )
        Log.i(TAG, "Foreground service started (phoneCall|microphone)")
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Log.i(TAG, "JarvisCallService stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "JarvisCallService"
        private const val NOTIF_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, JarvisCallService::class.java)
            context.startForegroundService(intent)
        }
    }
}
