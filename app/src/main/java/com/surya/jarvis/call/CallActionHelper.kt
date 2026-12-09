package com.surya.jarvis.call

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract
import android.telecom.TelecomManager
import android.util.Log
import android.widget.Toast

object CallActionHelper {

    private const val TAG = "JarvisCallAction"

    fun isCallableNumber(number: String?): Boolean {
        val trimmed = number?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith("******")) return false
        if (trimmed.equals("Unknown", ignoreCase = true)) return false
        return trimmed.any { it.isDigit() }
    }

    fun placeCall(context: Context, rawNumber: String): Boolean {
        val number = rawNumber.trim()
        if (!isCallableNumber(number)) {
            Toast.makeText(context, "Valid phone number unavailable", Toast.LENGTH_SHORT).show()
            return false
        }
        val hasCallPhone = PermissionAudit.hasPermission(context, Manifest.permission.CALL_PHONE)
        val hasCallPriv = PermissionAudit.hasPermission(context, "android.permission.CALL_PRIVILEGED")
        if (!hasCallPhone && !hasCallPriv) {
            Toast.makeText(context, "Grant Phone (CALL_PHONE) permission to place calls", Toast.LENGTH_LONG).show()
            return false
        }
        val uri = Uri.fromParts("tel", number, null)
        return try {
            val tm = context.getSystemService(TelecomManager::class.java)
            if (tm != null) {
                tm.placeCall(uri, Bundle())
                true
            } else {
                context.startActivity(Intent(Intent.ACTION_CALL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "TelecomManager.placeCall denied", e)
            try {
                context.startActivity(Intent(Intent.ACTION_CALL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            } catch (ex: Exception) {
                Toast.makeText(context, "Unable to place call: ${ex.message}", Toast.LENGTH_SHORT).show()
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed placing call", e)
            Toast.makeText(context, "Unable to place call", Toast.LENGTH_SHORT).show()
            false
        }
    }

    fun openAddContact(context: Context, number: String = "", name: String = "") {
        val intent = Intent(ContactsContract.Intents.Insert.ACTION).apply {
            type = ContactsContract.Contacts.CONTENT_TYPE
            if (number.isNotBlank() && isCallableNumber(number)) {
                putExtra(ContactsContract.Intents.Insert.PHONE, number.trim())
            }
            if (name.isNotBlank()) {
                putExtra(ContactsContract.Intents.Insert.NAME, name.trim())
            }
        }
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(context, "No Contacts app available", Toast.LENGTH_SHORT).show()
        }
    }

    fun openContactInSystem(context: Context, contactId: Long, lookupKey: String, edit: Boolean = false) {
        if (contactId <= 0L || lookupKey.isBlank()) {
            Toast.makeText(context, "Contact record unavailable", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = ContactsContract.Contacts.getLookupUri(contactId, lookupKey)
        val action = if (edit) Intent.ACTION_EDIT else Intent.ACTION_VIEW
        val intent = Intent(action, uri)
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (_: Exception) {
                Toast.makeText(context, "Cannot open contact", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun openSms(context: Context, number: String) {
        if (!isCallableNumber(number)) {
            Toast.makeText(context, "Valid phone number unavailable", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(number.trim())}"))
            context.startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(context, "No messaging app found", Toast.LENGTH_SHORT).show()
        }
    }

    fun copyToClipboard(context: Context, label: String, text: String) {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(context, "Copied $text", Toast.LENGTH_SHORT).show()
    }

    fun formatDuration(durationSec: Long): String {
        if (durationSec <= 0L) return "0s"
        val hrs = durationSec / 3600L
        val mins = (durationSec % 3600L) / 60L
        val secs = durationSec % 60L
        return when {
            hrs > 0L -> "${hrs}h ${mins}m"
            mins > 0L -> "${mins}m ${secs}s"
            else -> "${secs}s"
        }
    }

    fun initialsFor(name: String, fallbackNumber: String = ""): String {
        val words = name.trim()
            .split(Regex("""\s+"""))
            .filter { it.isNotBlank() && it.any(Char::isLetterOrDigit) }
        if (words.size >= 2) {
            val a = words[0].firstOrNull(Char::isLetterOrDigit)
            val b = words[1].firstOrNull(Char::isLetterOrDigit)
            if (a != null && b != null) return "${a.uppercaseChar()}${b.uppercaseChar()}"
        }
        val firstWord = words.firstOrNull()
        val firstLetter = firstWord?.firstOrNull(Char::isLetter)
        if (firstLetter != null) return firstLetter.uppercaseChar().toString()
        val digits = fallbackNumber.filter(Char::isDigit)
        return if (digits.isNotEmpty()) "#" else "?"
    }
}
