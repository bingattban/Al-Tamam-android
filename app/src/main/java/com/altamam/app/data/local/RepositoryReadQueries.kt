package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase
import com.altamam.app.model.*

/** Read-only persistence primitives. The caller supplies its existing database/transaction.
 *  Authentication, transaction boundaries and business rules remain in the repository.
 *  No independent connection, cache, mutable state or write operation is introduced.
 */
internal fun membershipPeriods(db: SQLiteDatabase, employeeId: String): List<MembershipPeriod> {
    val periods = mutableListOf<MembershipPeriod>()
    db.rawQuery("SELECT start_date,end_date FROM employee_membership_periods WHERE employee_id=? ORDER BY start_date", arrayOf(employeeId)).use { c ->
        while (c.moveToNext()) periods.add(MembershipPeriod(c.getString(0), c.getString(1)))
    }
    return periods
}

internal fun isMemberOn(db: SQLiteDatabase, employeeId: String, day: String): Boolean =
    db.rawQuery("SELECT 1 FROM employee_membership_periods WHERE employee_id=? AND start_date<=? AND (end_date IS NULL OR end_date>=?)", arrayOf(employeeId,day,day)).use { it.moveToFirst() }

/** Resolve the definition in force on a recorded calendar date, not today's editable label. */
internal fun historicalStatusFor(db: SQLiteDatabase, current: AttendanceStatus, day: String): AttendanceStatus {
    return db.rawQuery("""
        SELECT name, symbol, color_hex, text_color_hex FROM status_definition_history
        WHERE status_id = ? AND effective_date <= ?
        ORDER BY effective_date DESC, created_at DESC, rowid DESC LIMIT 1
    """.trimIndent(), arrayOf(current.id, day)).use { c ->
        if (c.moveToFirst()) current.copy(
            name = c.getString(0), symbol = c.getString(1),
            colorHex = c.getString(2), textColorHex = c.getString(3)
        ) else current
    }
}

/** Resolve requested status/day pairs with the same ordering as the point read.
 * At most 800 bound parameters per query; transaction ownership remains with caller.
 */
internal fun loadHistoricalStatusPairs(
    db: SQLiteDatabase, current: Map<String, AttendanceStatus>, pairs: Collection<Pair<String, String>>
): Map<Pair<String, String>, AttendanceStatus> {
    val result = mutableMapOf<Pair<String, String>, AttendanceStatus>()
    for (chunk in pairs.distinct().filter { it.first in current }.chunked(400)) {
        val placeholders = chunk.joinToString(",") { "(?,?)" }
        db.rawQuery("""
            WITH requested(status_id, day) AS (VALUES $placeholders)
            SELECT r.status_id, r.day, h.name, h.symbol, h.color_hex, h.text_color_hex
            FROM requested r JOIN status_definition_history h ON h.rowid = (
                SELECT v.rowid FROM status_definition_history v
                WHERE v.status_id = r.status_id AND v.effective_date <= r.day
                ORDER BY v.effective_date DESC, v.created_at DESC, v.rowid DESC LIMIT 1
            )
        """.trimIndent(), chunk.flatMap { listOf(it.first, it.second) }.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val base = current[id] ?: continue
                result[id to c.getString(1)] = base.copy(name = c.getString(2), symbol = c.getString(3),
                    colorHex = c.getString(4), textColorHex = c.getString(5))
            }
        }
    }
    return result
}

/** Preserve input order and point-read fallback; skip unknown status definitions. */
internal fun resolveHistoricalAttendance(
    db: SQLiteDatabase, statuses: Map<String, AttendanceStatus>, records: List<DailyAttendance>
): List<Pair<DailyAttendance, AttendanceStatus>> {
    val historical = loadHistoricalStatusPairs(db, statuses, records.map { it.statusId to it.attendanceDate })
    return records.mapNotNull { record ->
        val current = statuses[record.statusId] ?: return@mapNotNull null
        record to (historical[record.statusId to record.attendanceDate] ?: current)
    }
}

internal fun getEmployeeSnapshotAsOf(
    db: SQLiteDatabase,
    employeeId: String,
    asOfDate: String,
    fallback: Employee,
    shiftMap: Map<String, Shift>
): Employee {
    db.rawQuery(
        """
        SELECT employee_code, full_name, rank, shift_id, shift_name_snapshot
        FROM employee_history
        WHERE employee_id = ? AND effective_date <= ?
        ORDER BY effective_date DESC, created_at DESC, rowid DESC
        LIMIT 1
        """.trimIndent(),
        arrayOf(employeeId, asOfDate)
    ).use { c ->
        if (c.moveToFirst()) {
            val shId = c.getString(3)
            return fallback.copy(
                employeeCode = c.getString(0),
                fullName = c.getString(1),
                rank = c.getString(2),
                shiftId = shId,
                shiftName = c.getString(4) ?: shiftMap[shId]?.name ?: fallback.shiftName
            )
        }
    }
    return fallback
}

internal fun getHistoricalShiftIdAsOf(db: SQLiteDatabase, employeeId: String, asOfDate: String): String? {
    return db.rawQuery(
        """
        SELECT shift_id FROM employee_history
        WHERE employee_id = ? AND effective_date <= ?
        ORDER BY effective_date DESC, created_at DESC, rowid DESC
        LIMIT 1
        """.trimIndent(),
        arrayOf(employeeId, asOfDate)
    ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
}

internal fun findGrantCovering(db: SQLiteDatabase, employeeId: String, dateStr: String): LeavePermissionGrant? {
    return db.rawQuery(
        """
        SELECT g.*
        FROM leave_permission_grants g
        JOIN effective_grant_members m ON m.grant_id = g.id
        WHERE m.employee_id = ? AND g.start_date <= ? AND g.end_date >= ?
          AND m.period_start<=? AND (m.period_end IS NULL OR m.period_end>=?)
        ORDER BY g.created_at DESC
        LIMIT 1
        """.trimIndent(),
        arrayOf(employeeId, dateStr, dateStr, dateStr, dateStr)
    ).use { c ->
        if (!c.moveToFirst()) null else LeavePermissionGrant(
            id = c.getString(c.getColumnIndexOrThrow("id")),
            grantType = c.getString(c.getColumnIndexOrThrow("grant_type")),
            scopeType = c.getString(c.getColumnIndexOrThrow("scope_type")),
            sourceShiftId = c.getString(c.getColumnIndexOrThrow("source_shift_id")),
            sourceShiftNameSnapshot = c.getString(c.getColumnIndexOrThrow("source_shift_name_snapshot")),
            startDate = c.getString(c.getColumnIndexOrThrow("start_date")),
            endDate = c.getString(c.getColumnIndexOrThrow("end_date")),
            reason = c.getString(c.getColumnIndexOrThrow("reason")),
            createdByUserId = c.getString(c.getColumnIndexOrThrow("created_by_user_id")) ?: "",
            createdAt = c.getString(c.getColumnIndexOrThrow("created_at"))
        )
    }
}

internal fun getDailyRecordInternal(db: SQLiteDatabase, employeeId: String, dateStr: String): DailyAttendance? {
    return db.rawQuery(
        """
        SELECT d.*, g.scope_type AS grant_scope_type
        FROM daily_attendance d
        LEFT JOIN leave_permission_grants g ON g.id = d.grant_id
        WHERE d.employee_id = ? AND d.attendance_date = ?
        LIMIT 1
        """.trimIndent(),
        arrayOf(employeeId, dateStr)
    ).use { c -> if (c.moveToFirst()) cursorToDailyAttendance(c) else null }
}

internal fun isEmployeeActive(db: SQLiteDatabase, empId: String): Boolean =
    db.rawQuery("SELECT is_active FROM employees WHERE id = ?", arrayOf(empId)).use { c ->
        c.moveToFirst() && c.getInt(0) == 1
    }

internal fun getUserByIdInternal(db: SQLiteDatabase, userId: String): UserAccount? =
    db.rawQuery("SELECT * FROM users WHERE id = ? LIMIT 1", arrayOf(userId)).use { c ->
        if (c.moveToFirst()) cursorToUser(c) else null
    }

internal fun getActiveEmployeesInternal(db: SQLiteDatabase): List<Employee> {
    val list = mutableListOf<Employee>()
    db.rawQuery(
        """
        SELECT e.*, s.name AS shift_name
        FROM employees e
        JOIN shifts s ON s.id = e.shift_id
        WHERE e.is_active = 1
        ORDER BY CAST(e.employee_code AS INTEGER) ASC, e.employee_code ASC
        """.trimIndent(),
        null
    ).use { c -> while (c.moveToNext()) list.add(cursorToEmployee(c)) }
    return list
}

/** Only materialize the requested active shift, preserving the roster ordering. */
internal fun readActiveShiftEmployees(db: SQLiteDatabase, shiftId: String): List<Employee> {
    val list = mutableListOf<Employee>()
    db.rawQuery(
        """
        SELECT e.*, s.name AS shift_name
        FROM employees e JOIN shifts s ON s.id = e.shift_id
        WHERE e.is_active = 1 AND e.shift_id = ?
        ORDER BY CAST(e.employee_code AS INTEGER) ASC, e.employee_code ASC
        """.trimIndent(), arrayOf(shiftId)
    ).use { c -> while (c.moveToNext()) list.add(cursorToEmployee(c)) }
    return list
}

internal fun getEmployeeByIdInternal(db: SQLiteDatabase, id: String): Employee? =
    db.rawQuery(
        "SELECT e.*, s.name AS shift_name FROM employees e JOIN shifts s ON s.id = e.shift_id WHERE e.id = ? LIMIT 1",
        arrayOf(id)
    ).use { c -> if (c.moveToFirst()) cursorToEmployee(c) else null }

internal fun getAllStatusesInternal(db: SQLiteDatabase, includeArchived: Boolean): List<AttendanceStatus> {
    val list = mutableListOf<AttendanceStatus>()
    val sql = if (includeArchived) {
        "SELECT * FROM statuses ORDER BY sort_order ASC, name ASC"
    } else {
        "SELECT * FROM statuses WHERE is_archived = 0 ORDER BY sort_order ASC, name ASC"
    }
    db.rawQuery(sql, null).use { c ->
        while (c.moveToNext()) {
            list.add(
                AttendanceStatus(
                    id = c.getString(c.getColumnIndexOrThrow("id")),
                    codeKey = c.getString(c.getColumnIndexOrThrow("code_key")),
                    name = c.getString(c.getColumnIndexOrThrow("name")),
                    symbol = c.getString(c.getColumnIndexOrThrow("symbol")),
                    colorHex = c.getString(c.getColumnIndexOrThrow("color_hex")),
                    textColorHex = c.getString(c.getColumnIndexOrThrow("text_color_hex")),
                    isSystem = c.getInt(c.getColumnIndexOrThrow("is_system")) == 1,
                    isSmartPending = c.getInt(c.getColumnIndexOrThrow("is_smart_pending")) == 1,
                    isArchived = c.getInt(c.getColumnIndexOrThrow("is_archived")) == 1,
                    sortOrder = c.getInt(c.getColumnIndexOrThrow("sort_order"))
                )
            )
        }
    }
    return list
}

internal fun getStatusByIdInternal(db: SQLiteDatabase, id: String): AttendanceStatus? =
    getAllStatusesInternal(db, includeArchived = true).firstOrNull { it.id == id }

internal fun getAllShiftsInternal(db: SQLiteDatabase, includeEmptyUnassigned: Boolean): List<Shift> {
    val list = mutableListOf<Shift>()
    db.rawQuery(
        """
        SELECT s.id, s.name, s.is_default_unassigned,
               (SELECT COUNT(*) FROM employees e WHERE e.shift_id = s.id AND e.is_active = 1) AS active_cnt
        FROM shifts s
        ORDER BY s.is_default_unassigned ASC, s.name ASC
        """.trimIndent(),
        null
    ).use { c ->
        while (c.moveToNext()) {
            val isUnassigned = c.getInt(2) == 1
            val cnt = c.getInt(3)
            if (isUnassigned && cnt == 0 && !includeEmptyUnassigned) continue
            list.add(Shift(c.getString(0), c.getString(1), isUnassigned, cnt))
        }
    }
    return list
}

internal fun getShiftByIdInternal(db: SQLiteDatabase, id: String): Shift? =
    db.rawQuery(
        """
        SELECT s.id, s.name, s.is_default_unassigned,
               (SELECT COUNT(*) FROM employees e WHERE e.shift_id = s.id AND e.is_active = 1) AS active_cnt
        FROM shifts s WHERE s.id = ?
        """.trimIndent(), arrayOf(id)
    ).use { c ->
        if (c.moveToFirst()) Shift(c.getString(0), c.getString(1), c.getInt(2) == 1, c.getInt(3)) else null
    }
