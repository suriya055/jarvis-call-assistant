package com.surya.jarvis.call

import android.Manifest
import android.content.Context
import android.provider.CallLog
import android.util.Log
import com.surya.jarvis.security.EncryptedCallLogStore
import kotlin.math.abs

enum class CallDirection(val label: String) {
    INCOMING("Incoming"),
    OUTGOING("Outgoing"),
    MISSED("Missed"),
    REJECTED("Rejected"),
    SCREENED("AI Screened")
}

data class DeviceCallEntry(
    val id: Long,
    val number: String,
    val cachedName: String,
    val type: Int,
    val timestampMs: Long,
    val durationSec: Long
)

data class UnifiedCallLogItem(
    val id: String,
    val timestampMs: Long,
    val number: String,
    val isLegacyMasked: Boolean,
    val contactName: String,
    val isScreenedByJarvis: Boolean,
    val direction: CallDirection,
    val durationSec: Long,
    val category: String,
    val categoryLabel: String,
    val scamFlagged: Boolean,
    val scamReason: String,
    val outcome: String,
    val engineMode: String,
    val summary: String,
    val transcriptLines: List<String>,
    val audioFileName: String? = null,
    val screenedRecordId: String? = null
)

object CallLogMerger {

    private const val MATCH_WINDOW_MS = 180_000L

    fun merge(
        screenedRecords: List<EncryptedCallLogStore.ScreenedCallRecord>,
        deviceCalls: List<DeviceCallEntry>,
        contactResolver: (String) -> String? = { null }
    ): List<UnifiedCallLogItem> {
        val consumedDeviceIds = HashSet<Long>()
        val items = ArrayList<UnifiedCallLogItem>(screenedRecords.size + deviceCalls.size)

        for (rec in screenedRecords) {
            val rawRecorded = rec.callerNumber.trim()
            val matchedDevice = findMatchingDeviceCall(
                timestampMs = rec.timestampMs,
                rawNumber = rawRecorded,
                maskedNumber = rec.maskedNumber,
                deviceCalls = deviceCalls,
                consumedIds = consumedDeviceIds
            )
            if (matchedDevice != null) {
                consumedDeviceIds.add(matchedDevice.id)
            }

            val resolvedNumber = when {
                rawRecorded.isNotBlank() -> rawRecorded
                matchedDevice != null && matchedDevice.number.isNotBlank() -> matchedDevice.number
                else -> rec.maskedNumber.ifBlank { "Unknown" }
            }
            val legacyMasked = resolvedNumber.startsWith("******")
            val resolvedContact = rec.contactName.trim().ifBlank {
                matchedDevice?.cachedName?.trim().orEmpty().ifBlank {
                    if (!legacyMasked) contactResolver(resolvedNumber).orEmpty() else ""
                }
            }

            items.add(
                UnifiedCallLogItem(
                    id = rec.id,
                    timestampMs = rec.timestampMs,
                    number = resolvedNumber,
                    isLegacyMasked = legacyMasked,
                    contactName = resolvedContact,
                    isScreenedByJarvis = true,
                    direction = CallDirection.SCREENED,
                    durationSec = matchedDevice?.durationSec ?: 0L,
                    category = rec.category,
                    categoryLabel = rec.categoryLabel,
                    scamFlagged = rec.scamFlagged,
                    scamReason = rec.scamReason,
                    outcome = rec.outcome,
                    engineMode = rec.engineMode,
                    summary = rec.summary,
                    transcriptLines = rec.transcriptLines,
                    audioFileName = rec.audioFileName,
                    screenedRecordId = rec.id
                )
            )
        }

        for (dc in deviceCalls) {
            if (dc.id in consumedDeviceIds) continue
            val cleanNum = dc.number.trim().ifBlank { "Unknown" }
            val resolvedName = dc.cachedName.trim().ifBlank {
                contactResolver(cleanNum).orEmpty()
            }
            val dir = when (dc.type) {
                CallLog.Calls.OUTGOING_TYPE -> CallDirection.OUTGOING
                CallLog.Calls.MISSED_TYPE -> CallDirection.MISSED
                CallLog.Calls.REJECTED_TYPE, CallLog.Calls.BLOCKED_TYPE -> CallDirection.REJECTED
                else -> CallDirection.INCOMING
            }
            val outcome = when (dir) {
                CallDirection.OUTGOING -> if (dc.durationSec > 0L) "Connected (${CallActionHelper.formatDuration(dc.durationSec)})" else "Cancelled / No Answer"
                CallDirection.INCOMING -> if (dc.durationSec > 0L) "Answered (${CallActionHelper.formatDuration(dc.durationSec)})" else "Answered"
                CallDirection.MISSED -> "Missed Call"
                CallDirection.REJECTED -> "Declined / Blocked"
                CallDirection.SCREENED -> "Screened"
            }
            items.add(
                UnifiedCallLogItem(
                    id = "sys_${dc.id}",
                    timestampMs = dc.timestampMs,
                    number = cleanNum,
                    isLegacyMasked = false,
                    contactName = resolvedName,
                    isScreenedByJarvis = false,
                    direction = dir,
                    durationSec = dc.durationSec,
                    category = dir.name,
                    categoryLabel = dir.label,
                    scamFlagged = false,
                    scamReason = "",
                    outcome = outcome,
                    engineMode = "PHONE",
                    summary = "",
                    transcriptLines = emptyList(),
                    audioFileName = null,
                    screenedRecordId = null
                )
            )
        }

        items.sortByDescending { it.timestampMs }
        return items
    }

    private fun findMatchingDeviceCall(
        timestampMs: Long,
        rawNumber: String,
        maskedNumber: String,
        deviceCalls: List<DeviceCallEntry>,
        consumedIds: Set<Long>
    ): DeviceCallEntry? {
        val rawDigits = rawNumber.filter(Char::isDigit)
        val maskedTail = maskedNumber.filter(Char::isDigit).takeLast(2)

        return deviceCalls
            .asSequence()
            .filter { it.id !in consumedIds && abs(it.timestampMs - timestampMs) <= MATCH_WINDOW_MS }
            .filter { dc ->
                val dcDigits = dc.number.filter(Char::isDigit)
                when {
                    rawDigits.length >= 7 && dcDigits.length >= 7 ->
                        rawDigits.takeLast(7) == dcDigits.takeLast(7)
                    rawDigits.isNotEmpty() && dcDigits.isNotEmpty() ->
                        rawDigits == dcDigits
                    maskedTail.length == 2 && dcDigits.length >= 2 ->
                        dcDigits.endsWith(maskedTail)
                    else -> false
                }
            }
            .minByOrNull { abs(it.timestampMs - timestampMs) }
    }
}

object DeviceCallLogRepository {

    private const val TAG = "JarvisDeviceCallLog"

    fun hasCallLogPermission(context: Context): Boolean =
        PermissionAudit.hasPermission(context, Manifest.permission.READ_CALL_LOG)

    fun loadRecentCalls(context: Context, limit: Int = 150): List<DeviceCallEntry> {
        if (!hasCallLogPermission(context)) return emptyList()
        val out = ArrayList<DeviceCallEntry>()
        val projection = arrayOf(
            CallLog.Calls._ID,
            CallLog.Calls.NUMBER,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.TYPE,
            CallLog.Calls.DATE,
            CallLog.Calls.DURATION
        )
        val sortOrder = "${CallLog.Calls.DATE} DESC LIMIT $limit"
        try {
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                sortOrder
            )?.use { c ->
                val idIdx = c.getColumnIndex(CallLog.Calls._ID)
                val numIdx = c.getColumnIndex(CallLog.Calls.NUMBER)
                val nameIdx = c.getColumnIndex(CallLog.Calls.CACHED_NAME)
                val typeIdx = c.getColumnIndex(CallLog.Calls.TYPE)
                val dateIdx = c.getColumnIndex(CallLog.Calls.DATE)
                val durIdx = c.getColumnIndex(CallLog.Calls.DURATION)
                while (c.moveToNext()) {
                    val id = if (idIdx >= 0) c.getLong(idIdx) else out.size.toLong()
                    val num = if (numIdx >= 0) c.getString(numIdx).orEmpty().trim() else ""
                    val name = if (nameIdx >= 0) c.getString(nameIdx).orEmpty().trim() else ""
                    val type = if (typeIdx >= 0) c.getInt(typeIdx) else CallLog.Calls.INCOMING_TYPE
                    val date = if (dateIdx >= 0) c.getLong(dateIdx) else 0L
                    val dur = if (durIdx >= 0) c.getLong(durIdx) else 0L
                    out.add(DeviceCallEntry(id, num, name, type, date, dur))
                }
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "READ_CALL_LOG denied", e)
        } catch (e: Exception) {
            Log.e(TAG, "Failed reading system call log", e)
        }
        return out
    }
}
