package com.surya.jarvis.call

import android.Manifest
import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import android.util.Log

data class ContactNumber(
    val number: String,
    val label: String
)

data class ContactInfo(
    val displayName: String,
    val number: String,
    val isInContacts: Boolean,
    val isStarred: Boolean,
    val contactId: Long = 0L,
    val lookupKey: String = "",
    val photoThumbUri: String? = null,
    val numbers: List<ContactNumber> = if (number.isNotBlank()) listOf(ContactNumber(number, "Mobile")) else emptyList()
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
            ContactsContract.PhoneLookup.CONTACT_ID,
            ContactsContract.PhoneLookup.LOOKUP_KEY,
            ContactsContract.PhoneLookup.DISPLAY_NAME,
            ContactsContract.PhoneLookup.STARRED,
            ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI
        )
        return try {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idIdx = cursor.getColumnIndex(ContactsContract.PhoneLookup.CONTACT_ID)
                    val keyIdx = cursor.getColumnIndex(ContactsContract.PhoneLookup.LOOKUP_KEY)
                    val nameIdx = cursor.getColumnIndex(ContactsContract.PhoneLookup.DISPLAY_NAME)
                    val starIdx = cursor.getColumnIndex(ContactsContract.PhoneLookup.STARRED)
                    val photoIdx = cursor.getColumnIndex(ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI)
                    val cid = if (idIdx >= 0) cursor.getLong(idIdx) else 0L
                    val key = if (keyIdx >= 0) cursor.getString(keyIdx).orEmpty() else ""
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) ?: number else number
                    val starred = starIdx >= 0 && cursor.getInt(starIdx) == 1
                    val photo = if (photoIdx >= 0) cursor.getString(photoIdx) else null
                    ContactInfo(
                        displayName = name,
                        number = number,
                        isInContacts = true,
                        isStarred = starred,
                        contactId = cid,
                        lookupKey = key,
                        photoThumbUri = photo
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

    fun loadAllContacts(context: Context): List<ContactInfo> {
        if (!PermissionAudit.hasPermission(context, Manifest.permission.READ_CONTACTS)) {
            return emptyList()
        }
        val grouped = LinkedHashMap<Long, MutableContactBuilder>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.TYPE,
            ContactsContract.CommonDataKinds.Phone.LABEL,
            ContactsContract.CommonDataKinds.Phone.STARRED,
            ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI
        )
        val sortOrder = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} COLLATE NOCASE ASC"

        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                sortOrder
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
                val keyIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY)
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val typeIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TYPE)
                val labelIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LABEL)
                val starIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.STARRED)
                val photoIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI)

                while (cursor.moveToNext()) {
                    val rawNum = if (numIdx >= 0) cursor.getString(numIdx).orEmpty().trim() else ""
                    if (rawNum.isBlank()) continue
                    val contactId = if (idIdx >= 0) cursor.getLong(idIdx) else rawNum.hashCode().toLong()
                    val lookupKey = if (keyIdx >= 0) cursor.getString(keyIdx).orEmpty() else ""
                    val displayName = (if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty().trim() else "")
                        .ifBlank { rawNum }
                    val type = if (typeIdx >= 0) cursor.getInt(typeIdx) else ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                    val customLabel = if (labelIdx >= 0) cursor.getString(labelIdx) else null
                    val label = ContactsContract.CommonDataKinds.Phone.getTypeLabel(
                        context.resources,
                        type,
                        customLabel
                    ).toString()
                    val starred = starIdx >= 0 && cursor.getInt(starIdx) == 1
                    val photo = if (photoIdx >= 0) cursor.getString(photoIdx) else null

                    val builder = grouped.getOrPut(contactId) {
                        MutableContactBuilder(
                            contactId = contactId,
                            lookupKey = lookupKey,
                            displayName = displayName,
                            isStarred = starred,
                            photoThumbUri = photo
                        )
                    }
                    builder.addNumber(rawNum, label)
                }
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException loading contacts: ${PhoneNumberMask.maskText(e.message.orEmpty())}")
        }
        return grouped.values.map { it.build() }
    }

    fun searchContacts(context: Context, query: String, limit: Int = 500): List<ContactInfo> {
        val all = loadAllContacts(context)
        return filterContacts(all, query, limit)
    }

    fun filterContacts(all: List<ContactInfo>, query: String, limit: Int = 500): List<ContactInfo> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return all.take(limit)
        return all.asSequence()
            .filter { matchesQuery(it, trimmed) }
            .take(limit)
            .toList()
    }

    fun matchesQuery(contact: ContactInfo, query: String): Boolean {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return true
        if (contact.displayName.lowercase().contains(q)) return true
        val queryDigits = q.filter { it.isDigit() }
        val isPureDialQuery = q.all { it.isDigit() || it in setOf('+', '*', '#', ' ', '-') }
        for (item in contact.numbers) {
            if (item.number.lowercase().contains(q)) return true
            if (queryDigits.isNotEmpty() && item.number.filter(Char::isDigit).contains(queryDigits)) {
                return true
            }
        }
        if (isPureDialQuery && queryDigits.isNotEmpty()) {
            return matchesT9(contact.displayName, queryDigits)
        }
        return false
    }

    fun matchesT9(displayName: String, digitQuery: String): Boolean {
        if (digitQuery.isEmpty()) return true
        val fullT9 = toT9Digits(displayName)
        if (fullT9.contains(digitQuery)) return true
        val initials = displayName
            .split(Regex("""\s+"""))
            .filter { it.isNotBlank() }
            .joinToString("") { toT9Digits(it.take(1)) }
        return initials.contains(digitQuery)
    }

    fun toT9Digits(text: String): String = buildString {
        for (ch in text.lowercase()) {
            when (ch) {
                'a', 'b', 'c' -> append('2')
                'd', 'e', 'f' -> append('3')
                'g', 'h', 'i' -> append('4')
                'j', 'k', 'l' -> append('5')
                'm', 'n', 'o' -> append('6')
                'p', 'q', 'r', 's' -> append('7')
                't', 'u', 'v' -> append('8')
                'w', 'x', 'y', 'z' -> append('9')
                in '0'..'9' -> append(ch)
            }
        }
    }

    private class MutableContactBuilder(
        val contactId: Long,
        val lookupKey: String,
        val displayName: String,
        val isStarred: Boolean,
        val photoThumbUri: String?
    ) {
        private val seenDigits = HashSet<String>()
        private val numbers = ArrayList<ContactNumber>()

        fun addNumber(number: String, label: String) {
            val key = number.filter { it.isDigit() || it == '+' }.ifBlank { number }
            if (seenDigits.add(key)) {
                numbers.add(ContactNumber(number, label))
            }
        }

        fun build(): ContactInfo {
            val primary = numbers.firstOrNull()?.number.orEmpty()
            return ContactInfo(
                displayName = displayName,
                number = primary,
                isInContacts = true,
                isStarred = isStarred,
                contactId = contactId,
                lookupKey = lookupKey,
                photoThumbUri = photoThumbUri,
                numbers = numbers.toList()
            )
        }
    }
}
