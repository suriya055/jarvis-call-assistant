package com.surya.jarvis.call

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.surya.jarvis.JarvisApp
import com.surya.jarvis.data.M1Prefs
import com.surya.jarvis.ui.CallActivity

/**
 * Foreground service (phoneCall|microphone) active only while screening / testing call audio.
 */
class JarvisCallService : Service() {

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISABLE_SCREENING) {
            M1Prefs(applicationContext).autoScreenUnknown = false
            CallController.disableScreeningFromNotification(applicationContext)
            Toast.makeText(applicationContext, "Jarvis auto-screening turned OFF", Toast.LENGTH_SHORT).show()
            Log.i(TAG, "Screening off triggered from notification action")
            return START_NOT_STICKY
        }

        PermissionAudit.auditAll(this, "JarvisCallService.onStartCommand")

        val openCallIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, CallActivity::class.java).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val screeningOffIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, JarvisCallService::class.java)
                .setPackage(packageName)
                .apply { action = ACTION_DISABLE_SCREENING },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(this, JarvisApp.CHANNEL_SCREENING)
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setContentTitle("Jarvis Call Screening Active")
            .setContentText("Microphone muted; screening call")
            .setOngoing(true)
            .addAction(0, "Screening off", screeningOffIntent)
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
        private const val ALERT_NOTIF_ID = 1002
        const val ACTION_DISABLE_SCREENING = "com.surya.jarvis.ACTION_DISABLE_SCREENING"

        fun start(context: Context) {
            val intent = Intent(context, JarvisCallService::class.java)
            context.startForegroundService(intent)
        }

        fun postAlertNotification(context: Context, title: String, message: String) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val openCallIntent = PendingIntent.getActivity(
                context,
                2,
                Intent(context, CallActivity::class.java).setPackage(context.packageName),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val screeningOffIntent = PendingIntent.getService(
                context,
                3,
                Intent(context, JarvisCallService::class.java)
                    .setPackage(context.packageName)
                    .apply { action = ACTION_DISABLE_SCREENING },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notif = NotificationCompat.Builder(context, JarvisApp.CHANNEL_INCOMING)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setAutoCancel(true)
                .addAction(0, "Screening off", screeningOffIntent)
                .setContentIntent(openCallIntent)
                .build()
            manager.notify(ALERT_NOTIF_ID, notif)
        }
    }
}
