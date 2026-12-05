package com.surya.jarvis.call

import android.Manifest
import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import android.util.Log

data class ContactInfo(
    val displayName: String,
    val number: String,
    val isInContacts: Boolean,
    val isStarred: Boolean
)

object ContactsLookup {

    private const val TAG = "JarvisContacts"

    fun lookupByNumber(context: Context, number: String?): ContactInfo? {
        if (number.isNullOrBlank()) return null
        if (!PermissionAudit.hasPermission(context, Manifest.permission.READ_CONTACTS)) {
            Log.e(TAG, "READ_CONTACTS denied; treating caller as unknown")
            return null
        }

        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(number)
        )
        val projection = arrayOf(
            ContactsContract.PhoneLookup.DISPLAY_NAME,
            ContactsContract.PhoneLookup.STARRED
        )
        return try {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(ContactsContract.PhoneLookup.DISPLAY_NAME)
                    val starIdx = cursor.getColumnIndex(ContactsContract.PhoneLookup.STARRED)
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) ?: number else number
                    val starred = starIdx >= 0 && cursor.getInt(starIdx) == 1
                    ContactInfo(
                        displayName = name,
                        number = number,
                        isInContacts = true,
                        isStarred = starred
                    )
                } else {
                    null
                }
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException querying PhoneLookup: ${PhoneNumberMask.maskText(e.message.orEmpty())}")
            null
        }
    }

    fun searchContacts(context: Context, query: String, limit: Int = 30): List<ContactInfo> {
        if (!PermissionAudit.hasPermission(context, Manifest.permission.READ_CONTACTS)) {
            return emptyList()
        }
        val results = ArrayList<ContactInfo>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.STARRED
        )
        val selection = if (query.isBlank()) null else
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? OR ${ContactsContract.CommonDataKinds.Phone.NUMBER} LIKE ?"
        val args = if (query.isBlank()) null else arrayOf("%$query%", "%$query%")
        val sortOrder = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC LIMIT $limit"

        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                selection,
                args,
                sortOrder
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val starIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.STARRED)
                while (cursor.moveToNext()) {
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else ""
                    val num = if (numIdx >= 0) cursor.getString(numIdx).orEmpty() else ""
                    val starred = starIdx >= 0 && cursor.getInt(starIdx) == 1
                    if (num.isNotBlank()) {
                        results.add(ContactInfo(name.ifBlank { num }, num, isInContacts = true, isStarred = starred))
                    }
                }
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException searching contacts: ${PhoneNumberMask.maskText(e.message.orEmpty())}")
        }
        return results
    }
}
