package com.surya.jarvis.call

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Checks runtime, privileged, and Telecom role grants and logs every denial loudly.
 */
object PermissionAudit {

    private const val TAG = "JarvisPermAudit"

    val RUNTIME_PERMISSIONS = listOf(
        Manifest.permission.ANSWER_PHONE_CALLS,
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.READ_CALL_LOG,
        Manifest.permission.POST_NOTIFICATIONS,
        Manifest.permission.CALL_PHONE
    )

    val PRIVILEGED_PERMISSIONS = listOf(
        "android.permission.CAPTURE_AUDIO_OUTPUT",
        "android.permission.CALL_PRIVILEGED",
        "android.permission.MODIFY_PHONE_STATE",
        "android.permission.MODIFY_AUDIO_ROUTING"
    )

    data class AuditReport(
        val runtimeStatus: Map<String, Boolean>,
        val privilegedStatus: Map<String, Boolean>,
        val holdsDialerRole: Boolean
    ) {
        val missingRuntime: List<String> get() = runtimeStatus.filterValues { !it }.keys.toList()
        val missingPrivileged: List<String> get() = privilegedStatus.filterValues { !it }.keys.toList()

        fun toDisplayString(): String = buildString {
            appendLine("Dialer Role (ROLE_DIALER): ${if (holdsDialerRole) "GRANTED" else "MISSING"}")
            appendLine("Privileged Permissions:")
            privilegedStatus.forEach { (perm, granted) ->
                appendLine("  ${perm.substringAfterLast('.')}: ${if (granted) "GRANTED" else "DENIED"}")
            }
            appendLine("Runtime Permissions:")
            runtimeStatus.forEach { (perm, granted) ->
                appendLine("  ${perm.substringAfterLast('.')}: ${if (granted) "GRANTED" else "DENIED"}")
            }
        }
    }

    fun auditAll(context: Context, callerTag: String): AuditReport {
        val runtime = linkedMapOf<String, Boolean>()
        for (perm in RUNTIME_PERMISSIONS) {
            val granted = ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
            runtime[perm] = granted
            if (!granted) {
                Log.e(TAG, "[$callerTag] RUNTIME PERMISSION DENIED: $perm")
            }
        }

        val privileged = linkedMapOf<String, Boolean>()
        for (perm in PRIVILEGED_PERMISSIONS) {
            val granted = ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
            privileged[perm] = granted
            if (!granted) {
                Log.e(TAG, "[$callerTag] PRIVILEGED PERMISSION DENIED: $perm (check /system/priv-app & privapp-permissions-jarvis.xml)")
            }
        }

        val roleManager = context.getSystemService(RoleManager::class.java)
        val holdsDialer = roleManager?.isRoleHeld(RoleManager.ROLE_DIALER) == true
        if (!holdsDialer) {
            Log.w(TAG, "[$callerTag] ROLE_DIALER not held by com.surya.jarvis")
        } else {
            Log.i(TAG, "[$callerTag] ROLE_DIALER held; privileged missing=${privileged.count { !it.value }}, runtime missing=${runtime.count { !it.value }}")
        }

        return AuditReport(runtime, privileged, holdsDialer)
    }

    fun hasPermission(context: Context, permission: String): Boolean {
        val granted = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            Log.e(TAG, "Permission check failed for $permission")
        }
        return granted
    }
}
