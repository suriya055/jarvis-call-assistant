package com.surya.jarvis.remote.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * Checks HyperOS / Android 16 background reliability prerequisites and launches deep links.
 */
object HyperOsSetupHelper {

    data class ChecklistStatus(
        val batteryUnrestricted: Boolean,
        val notificationsGranted: Boolean,
        val micPermissionGranted: Boolean
    ) {
        val summary: String
            get() = buildString {
                appendLine("1. Battery Saver -> No restrictions: ${if (batteryUnrestricted) "OK" else "ACTION NEEDED"}")
                appendLine("2. Notifications: ${if (notificationsGranted) "OK" else "ACTION NEEDED"}")
                appendLine("3. PTT Mic Permission: ${if (micPermissionGranted) "GRANTED" else "LAZY (requested on Hold)"}")
                append("4. HyperOS Autostart & Recents Lock: Verify manually in Security / App Info")
            }
    }

    fun inspect(context: Context): ChecklistStatus {
        val pm = context.getSystemService(PowerManager::class.java)
        val batteryOk = pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        val notifOk = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        val micOk = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        return ChecklistStatus(
            batteryUnrestricted = batteryOk,
            notificationsGranted = notifOk,
            micPermissionGranted = micOk
        )
    }

    fun openIgnoreBatteryOptimizations(context: Context) {
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (_: Throwable) {
            openAppDetails(context)
        }
    }

    fun openHyperOsAutostart(context: Context) {
        val candidates = listOf(
            Intent().setComponent(
                ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
            ),
            Intent("miui.intent.action.OP_AUTO_START").addCategory(Intent.CATEGORY_DEFAULT)
        )
        for (candidate in candidates) {
            try {
                context.startActivity(candidate.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (_: Throwable) {
            }
        }
        openAppDetails(context)
    }

    fun openAppDetails(context: Context) {
        val fallback = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(fallback)
    }
}
