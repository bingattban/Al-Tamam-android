package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase
import com.altamam.app.model.*
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** Read current active members and their daily records using the caller's transaction.
 * A streak stops at the first missing/different previous day or membership boundary.
 * SQLite returns only the boundary, avoiding a cursor of historical rows per employee.
 */
internal fun readHomeRows(
    db: SQLiteDatabase,
    dateStr: String,
    statuses: Map<String, AttendanceStatus>
): List<HomeEmployeeRow> {
    val employees = mutableListOf<Employee>()
    db.rawQuery("""
        SELECT e.*, s.name AS shift_name
        FROM employees e JOIN shifts s ON s.id = e.shift_id
        WHERE e.is_active = 1 AND EXISTS (
            SELECT 1 FROM employee_membership_periods p
            WHERE p.employee_id = e.id AND p.start_date <= ?
            AND (p.end_date IS NULL OR p.end_date >= ?)
        )
        ORDER BY CAST(e.employee_code AS INTEGER) ASC, e.employee_code ASC
    """.trimIndent(), arrayOf(dateStr, dateStr)).use { c ->
        while (c.moveToNext()) employees.add(cursorToEmployee(c))
    }
    val records = mutableMapOf<String, Pair<DailyAttendance, StreakInfo?>>()
    val target = LocalDate.parse(dateStr)
    db.rawQuery("""
        SELECT d.*, g.scope_type AS grant_scope_type,
            (SELECT h.attendance_date FROM daily_attendance h INDEXED BY idx_daily_emp_date
             WHERE h.employee_id = d.employee_id AND h.attendance_date <= d.attendance_date
             AND h.attendance_date >= p.start_date AND h.status_id = d.status_id
             AND (h.attendance_date = p.start_date OR NOT EXISTS (
                 SELECT 1 FROM daily_attendance prev
                 WHERE prev.employee_id = h.employee_id
                 AND prev.attendance_date = date(h.attendance_date, '-1 day')
                 AND prev.status_id = d.status_id
             ))
             ORDER BY h.attendance_date DESC LIMIT 1) AS streak_start
        FROM daily_attendance d
        JOIN employees e ON e.id = d.employee_id AND e.is_active = 1
        JOIN employee_membership_periods p ON p.employee_id = d.employee_id
            AND p.start_date = (SELECT MIN(m.start_date) FROM employee_membership_periods m
                WHERE m.employee_id = d.employee_id AND m.start_date <= d.attendance_date
                AND (m.end_date IS NULL OR m.end_date >= d.attendance_date))
        LEFT JOIN leave_permission_grants g ON g.id = d.grant_id
        WHERE d.attendance_date = ?
    """.trimIndent(), arrayOf(dateStr)).use { c ->
        val startIndex = c.getColumnIndexOrThrow("streak_start")
        while (c.moveToNext()) {
            val record = cursorToDailyAttendance(c)
            val streak = if (statuses.containsKey(record.statusId)) {
                val start = checkNotNull(c.getString(startIndex)) { "لا يوجد سجل مطابق لبداية احتساب المدة" }
                StreakInfo(record.statusId, start, (ChronoUnit.DAYS.between(LocalDate.parse(start), target) + 1).toInt())
            } else null
            records[record.employeeId] = record to streak
        }
    }
    // A missing record is not absence: retain the member, with nullable status and streak.
    return employees.map { employee ->
        val (record, streak) = records[employee.id] ?: (null to null)
        HomeEmployeeRow(employee, record?.let { statuses[it.statusId] }, record, streak)
    }
}
