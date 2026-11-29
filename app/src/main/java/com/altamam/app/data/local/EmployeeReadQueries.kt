package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase
import com.altamam.app.model.*
import com.altamam.app.util.DateUtils

/** Employee projections; callers own authentication and database transactions. */
internal fun filterActiveEmployees(db: SQLiteDatabase, searchQuery: String, shiftId: String?): List<Employee> {
    val all = if (shiftId.isNullOrBlank()) getActiveEmployeesInternal(db) else readActiveShiftEmployees(db, shiftId)
    val q = searchQuery.trim().lowercase()
    if (q.isEmpty()) return all
    return all.filter { emp ->
        emp.fullName.lowercase().contains(q) || emp.employeeCode.lowercase().contains(q) || emp.rank.lowercase().contains(q)
    }
}

internal fun readDuplicateFullName(db: SQLiteDatabase, fullName: String, excludeEmployeeId: String?): Boolean {
    val cursor = if (excludeEmployeeId != null) {
        db.rawQuery("SELECT 1 FROM employees WHERE TRIM(full_name) = TRIM(?) AND id != ? LIMIT 1", arrayOf(fullName, excludeEmployeeId))
    } else {
        db.rawQuery("SELECT 1 FROM employees WHERE TRIM(full_name) = TRIM(?) LIMIT 1", arrayOf(fullName))
    }
    return cursor.use { it.moveToFirst() }
}

internal fun readRemovedEmployees(db: SQLiteDatabase): List<Employee> {
    val result = mutableListOf<Employee>()
    db.rawQuery("SELECT e.*,s.name AS shift_name FROM employees e JOIN shifts s ON s.id=e.shift_id WHERE e.is_active=0 ORDER BY e.employee_code", null).use { c ->
        while (c.moveToNext()) result.add(cursorToEmployee(c))
    }
    return result
}

internal fun readEmployeeProfile(db: SQLiteDatabase, employeeId: String): EmployeeProfileData {
    val emp = getEmployeeByIdInternal(db, employeeId) ?: throw DomainException("الموظف غير موجود")
    val statuses = getAllStatusesInternal(db, includeArchived = true).associateBy { it.id }
    val shifts = getAllShiftsInternal(db, includeEmptyUnassigned = true).associateBy { it.id }

    val todayStr = DateUtils.todayStr()
    val actualEnd = minOf(todayStr, emp.removedDate ?: todayStr)
    val todayRec = if (isMemberOn(db,emp.id,todayStr)) getDailyRecordInternal(db, emp.id, todayStr) else null
    val curStatus = todayRec?.let { statuses[it.statusId] }
    val curStreak = if (todayRec != null) calculateStreakInternal(db, emp.id, todayStr, todayRec.statusId) else null

    val recentRecords = mutableListOf<DailyAttendance>()
    db.rawQuery(
        """
        SELECT d.*, g.scope_type AS grant_scope_type
        FROM daily_attendance d
        LEFT JOIN leave_permission_grants g ON g.id = d.grant_id
        WHERE d.employee_id = ? AND d.attendance_date BETWEEN ? AND ?
          AND EXISTS (SELECT 1 FROM employee_membership_periods p WHERE p.employee_id=d.employee_id AND p.start_date<=d.attendance_date AND (p.end_date IS NULL OR p.end_date>=d.attendance_date))
        ORDER BY d.attendance_date DESC
        LIMIT 60
        """.trimIndent(),
        arrayOf(emp.id, emp.joinedDate, actualEnd)
    ).use { c ->
        while (c.moveToNext()) recentRecords.add(cursorToDailyAttendance(c))
    }
    val recentLogs = resolveHistoricalAttendance(db, statuses, recentRecords)

    val totalsMap = mutableMapOf<String, Int>()
    db.rawQuery(
        "SELECT status_id, COUNT(*) FROM daily_attendance d WHERE employee_id = ? AND attendance_date BETWEEN ? AND ? AND EXISTS (SELECT 1 FROM employee_membership_periods p WHERE p.employee_id=d.employee_id AND p.start_date<=d.attendance_date AND (p.end_date IS NULL OR p.end_date>=d.attendance_date)) GROUP BY status_id",
        arrayOf(emp.id, emp.joinedDate, actualEnd)
    ).use { c ->
        while (c.moveToNext()) {
            totalsMap[c.getString(0)] = c.getInt(1)
        }
    }
    val statusTotals = totalsMap.mapNotNull { (stId, cnt) -> statuses[stId]?.let { it to cnt } }
        .sortedByDescending { it.second }

    val history = mutableListOf<EmployeeHistoryRecord>()
    db.rawQuery(
        "SELECT * FROM employee_history WHERE employee_id = ? ORDER BY effective_date DESC, created_at DESC",
        arrayOf(emp.id)
    ).use { c ->
        while (c.moveToNext()) {
            val shId = c.getString(c.getColumnIndexOrThrow("shift_id"))
            history.add(
                EmployeeHistoryRecord(
                    id = c.getString(c.getColumnIndexOrThrow("id")),
                    employeeId = emp.id,
                    effectiveDate = c.getString(c.getColumnIndexOrThrow("effective_date")),
                    employeeCode = c.getString(c.getColumnIndexOrThrow("employee_code")),
                    fullName = c.getString(c.getColumnIndexOrThrow("full_name")),
                    rank = c.getString(c.getColumnIndexOrThrow("rank")),
                    shiftId = shId,
                    shiftName = c.getString(c.getColumnIndexOrThrow("shift_name_snapshot"))
                        ?: shifts[shId]?.name ?: "غير محدد",
                    changedByName = c.getString(c.getColumnIndexOrThrow("changed_by_name")),
                    createdAt = c.getString(c.getColumnIndexOrThrow("created_at"))
                )
            )
        }
    }

    return EmployeeProfileData(emp, curStatus, curStreak, recentLogs, statusTotals, history, membershipPeriods(db, emp.id))
}
