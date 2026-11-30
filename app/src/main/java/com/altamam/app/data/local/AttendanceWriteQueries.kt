package com.altamam.app.data.local

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.altamam.app.model.DomainException
import java.util.UUID

/** Internal attendance persistence primitives. Caller owns authentication, transaction and audit. */
internal fun insertDailyAttendanceRow(
    db: SQLiteDatabase, employeeId: String, dateStr: String, statusId: String,
    sourceType: String, grantId: String?, pendingOriginType: String?, reason: String?,
    approvedByUserId: String?, approvedByName: String?, approvedAt: String
): Boolean {
    return db.insertWithOnConflict(
        "daily_attendance",
        null,
        ContentValues().apply {
            put("id", UUID.randomUUID().toString())
            put("employee_id", employeeId)
            put("attendance_date", dateStr)
            put("status_id", statusId)
            put("source_type", sourceType)
            if (grantId != null) put("grant_id", grantId)
            if (pendingOriginType != null) put("pending_origin_type", pendingOriginType)
            if (reason != null) put("reason", reason)
            if (approvedByUserId != null) put("approved_by_user_id", approvedByUserId)
            if (approvedByName != null) put("approved_by_name", approvedByName)
            put("approved_at", approvedAt)
            put("version", 1)
        },
        SQLiteDatabase.CONFLICT_IGNORE
    ) != -1L
}

internal fun upsertDailyAttendanceRow(
    db: SQLiteDatabase, employeeId: String, dateStr: String, statusId: String,
    sourceType: String, grantId: String?, pendingOriginType: String?, reason: String?,
    approvedByUserId: String?, approvedByName: String?, approvedAt: String
) {
    val existing = getDailyRecordInternal(db, employeeId, dateStr)
    if (existing == null) {
        if (!insertDailyAttendanceRow(
            db, employeeId, dateStr, statusId, sourceType,
            grantId, pendingOriginType, reason, approvedByUserId, approvedByName, approvedAt
        )) {
            throw DomainException("تعذر حفظ سجل اليوم $dateStr؛ تم التراجع عن العملية")
        }
    } else {
        val updated = db.update(
            "daily_attendance",
            ContentValues().apply {
                put("status_id", statusId)
                put("source_type", sourceType)
                if (grantId != null) put("grant_id", grantId) else putNull("grant_id")
                if (pendingOriginType != null) put("pending_origin_type", pendingOriginType) else putNull("pending_origin_type")
                if (reason != null) put("reason", reason) else putNull("reason")
                if (approvedByUserId != null) put("approved_by_user_id", approvedByUserId)
                if (approvedByName != null) put("approved_by_name", approvedByName)
                put("approved_at", approvedAt)
                put("version", existing.version + 1)
            },
            "id = ? AND version = ?",
            arrayOf(existing.id, existing.version.toString())
        )
        if (updated != 1) throw DomainException("تغير سجل التمام؛ أعد المعاينة")
    }
}
