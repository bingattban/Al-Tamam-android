package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase
import com.altamam.app.model.Employee

/** Batch reads only; caller owns the transaction and authorization. Bound IDs are
 * chunked below the legacy Android SQLite variable limit. No persistent cache. */
internal fun readApprovalEmployees(db: SQLiteDatabase, employeeIds: List<String>): Map<String, Employee> {
    val result = mutableMapOf<String, Employee>()
    for (ids in employeeIds.distinct().chunked(400)) {
        val marks = ids.joinToString(",") { "?" }
        db.rawQuery("""SELECT e.*, s.name AS shift_name FROM employees e JOIN shifts s ON s.id = e.shift_id
            WHERE e.id IN ($marks)""".trimIndent(), ids.toTypedArray()).use { c ->
            while (c.moveToNext()) cursorToEmployee(c).let { result[it.id] = it }
        }
    }
    return result
}

/** An open membership must cover the entire approval interval. */
internal fun readApprovalEligibleIds(db: SQLiteDatabase, employeeIds: List<String>, start: String, end: String): Set<String> {
    val result = mutableSetOf<String>()
    for (ids in employeeIds.distinct().chunked(400)) {
        val marks = ids.joinToString(",") { "?" }
        db.rawQuery("""SELECT employee_id FROM employee_membership_periods
            WHERE employee_id IN ($marks) AND end_date IS NULL AND start_date <= ? AND start_date <= ?""".trimIndent(),
            ids.toTypedArray() + arrayOf(start, end)).use { c ->
            while (c.moveToNext()) result.add(c.getString(0))
        }
    }
    return result
}

/** Return each member's first existing record in a backdated range. */
internal fun readApprovalHistoricalDates(db: SQLiteDatabase, employeeIds: List<String>, start: String, end: String): Map<String, String> {
    if (start > end) return emptyMap()
    val result = mutableMapOf<String, String>()
    for (ids in employeeIds.distinct().chunked(400)) {
        val marks = ids.joinToString(",") { "?" }
        db.rawQuery("""SELECT employee_id, MIN(attendance_date) FROM daily_attendance
            WHERE employee_id IN ($marks) AND attendance_date BETWEEN ? AND ? GROUP BY employee_id""".trimIndent(),
            ids.toTypedArray() + arrayOf(start, end)).use { c ->
            while (c.moveToNext()) result[c.getString(0)] = c.getString(1)
        }
    }
    return result
}

/** Intersect request, frozen grant, and original membership period (inclusive).
 * Return earliest conflicting day per employee, preserving the old employee/day
 * rejection order. Resolve the grant type using the existing single-day lookup. */
internal fun readApprovalGrantConflictDates(db: SQLiteDatabase, employeeIds: List<String>, start: String, end: String): Map<String, String> {
    if (start > end) return emptyMap()
    val result = mutableMapOf<String, String>()
    for (ids in employeeIds.distinct().chunked(400)) {
        val marks = ids.joinToString(",") { "?" }
        db.rawQuery("""SELECT m.employee_id, MIN(MAX(g.start_date, m.period_start, b.first_day))
            FROM effective_grant_members m JOIN leave_permission_grants g ON g.id = m.grant_id
            CROSS JOIN (SELECT ? AS first_day, ? AS last_day) b
            WHERE m.employee_id IN ($marks)
              AND MAX(g.start_date, m.period_start, b.first_day) <= MIN(g.end_date, COALESCE(m.period_end, b.last_day), b.last_day)
            GROUP BY m.employee_id""".trimIndent(), arrayOf(start, end) + ids.toTypedArray()).use { c ->
            while (c.moveToNext()) result[c.getString(0)] = c.getString(1)
        }
    }
    return result
}

/** Preserve the legacy leave protection even when a daily row has no grant link. */
internal fun hasApprovalExistingLeave(db: SQLiteDatabase, employeeIds: List<String>, start: String, end: String): Boolean {
    for (ids in employeeIds.distinct().chunked(400)) {
        val marks = ids.joinToString(",") { "?" }
        if (db.rawQuery("""SELECT 1 FROM daily_attendance
            WHERE employee_id IN ($marks) AND attendance_date BETWEEN ? AND ? AND status_id = ? LIMIT 1""".trimIndent(),
            ids.toTypedArray() + arrayOf(start, end, AlTamamDbHelper.STATUS_LEAVE_ID)).use { it.moveToFirst() }) return true
    }
    return false
}
