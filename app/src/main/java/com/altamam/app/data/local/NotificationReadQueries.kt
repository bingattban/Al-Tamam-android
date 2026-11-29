package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase
import com.altamam.app.model.Employee

/** Read current members and pending state in a single caller-owned snapshot. */
internal data class NotificationMember(val employee: Employee, val isPending: Boolean, val pendingOrigin: String?, val pendingStreakStart: String?)

internal fun readNotificationMembers(db: SQLiteDatabase, day: String): List<NotificationMember> {
    val result = mutableListOf<NotificationMember>()
    db.rawQuery("""
        SELECT e.*, s.name AS shift_name,
               CASE WHEN d.id IS NOT NULL THEN (
                   SELECT h.attendance_date FROM daily_attendance h
                   WHERE h.employee_id = d.employee_id AND h.attendance_date BETWEEN p.start_date AND d.attendance_date
                     AND h.status_id = d.status_id
                     AND (h.attendance_date = p.start_date OR NOT EXISTS (
                         SELECT 1 FROM daily_attendance prev
                         WHERE prev.employee_id = h.employee_id
                           AND prev.attendance_date = date(h.attendance_date, '-1 day')
                           AND prev.status_id = d.status_id
                     ))
                   ORDER BY h.attendance_date DESC LIMIT 1
               ) END AS notification_streak_start,
               p.start_date AS notification_membership_start,
               d.id AS pending_record_id,
               d.pending_origin_type AS notification_pending_origin
        FROM employees e JOIN shifts s ON s.id = e.shift_id
        JOIN employee_membership_periods p ON p.employee_id = e.id
            AND p.start_date = (SELECT min(m.start_date) FROM employee_membership_periods m
                WHERE m.employee_id = e.id AND m.start_date <= ?1
                  AND (m.end_date IS NULL OR m.end_date >= ?1))
        LEFT JOIN daily_attendance d ON d.employee_id = e.id
            AND d.attendance_date = ?1 AND d.status_id = ?2
        WHERE e.is_active = 1
        ORDER BY CAST(e.employee_code AS INTEGER) ASC, e.employee_code ASC
    """.trimIndent(), arrayOf(day, AlTamamDbHelper.STATUS_PENDING_ID)).use { c ->
        val pendingIndex = c.getColumnIndexOrThrow("pending_record_id")
        val originIndex = c.getColumnIndexOrThrow("notification_pending_origin")
        val streakIndex = c.getColumnIndexOrThrow("notification_streak_start")
        while (c.moveToNext()) result.add(NotificationMember(cursorToEmployee(c), !c.isNull(pendingIndex), c.getString(originIndex), c.getString(streakIndex)))
    }
    return result
}
