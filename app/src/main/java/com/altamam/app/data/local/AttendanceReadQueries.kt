package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase
import com.altamam.app.model.*
import com.altamam.app.util.RolloverGrant

/** Read-only attendance queries using the caller-owned database. */
/** Exact approved interval ending yesterday, using the frozen beneficiary list. */
internal fun findApprovedGrantEndingOn(db: SQLiteDatabase, employeeId: String, endDate: String): RolloverGrant? =
    db.rawQuery(
        """SELECT g.id, g.grant_type, g.reason
           FROM leave_permission_grants g
           JOIN effective_grant_members m ON m.grant_id = g.id
           WHERE m.employee_id = ? AND g.end_date = ?
           AND g.end_date>=m.period_start AND (m.period_end IS NULL OR g.end_date<=m.period_end)
           ORDER BY g.created_at DESC LIMIT 1""".trimIndent(),
        arrayOf(employeeId, endDate)
    ).use { c ->
        if (c.moveToFirst()) RolloverGrant(c.getString(0), c.getString(1), c.getString(2)) else null
    }

/**
 * Section 3.3 & 17.1: Current consecutive streak of the employee's status on targetDate.
 * Resets immediately whenever a different status interrupts the chain.
 */
internal fun calculateStreakInternal(
    db: SQLiteDatabase,
    employeeId: String,
    targetDateStr: String,
    targetStatusId: String,
    membershipStart: String = membershipPeriods(db, employeeId).firstOrNull { it.contains(targetDateStr) }?.startDate ?: targetDateStr
): StreakInfo {
    return db.rawQuery(
        """
        SELECT attendance_date, status_id
        FROM daily_attendance
        WHERE employee_id = ? AND attendance_date <= ? AND attendance_date >= ?
        ORDER BY attendance_date DESC
        """.trimIndent(),
        arrayOf(employeeId, targetDateStr, membershipStart)
    ).use { c ->
        StreakInfo.fromDescending(targetDateStr, targetStatusId, generateSequence {
            if (c.moveToNext()) c.getString(0) to c.getString(1) else null
        })
    }
}

internal fun loadMonthlyAttendance(db: SQLiteDatabase, startDate: String, endDate: String, employeeIdFilter: String?): Map<String, List<DailyAttendance>> {
    val byEmployee = mutableMapOf<String, MutableList<DailyAttendance>>()
    db.rawQuery("""
        SELECT d.*, g.scope_type AS grant_scope_type
        FROM daily_attendance d
        LEFT JOIN leave_permission_grants g ON g.id = d.grant_id
        WHERE d.attendance_date >= ? AND d.attendance_date <= ?
        ${if (employeeIdFilter != null) "AND d.employee_id = ?" else ""}
        ORDER BY d.attendance_date
    """.trimIndent(), arrayOf(startDate, endDate) + listOfNotNull(employeeIdFilter)).use { cursor ->
        while (cursor.moveToNext()) {
            val record = cursorToDailyAttendance(cursor)
            byEmployee.getOrPut(record.employeeId) { mutableListOf() }.add(record)
        }
    }
    return byEmployee
}

/** Bound immutable IDs; materialize only the selected page. */
internal fun loadMonthlyAttendancePage(db: SQLiteDatabase, startDate: String, endDate: String, employeeIds: List<String>): Map<String, List<DailyAttendance>> {
    require(employeeIds.size <= 50)
    if (employeeIds.isEmpty()) return emptyMap()
    val placeholders = employeeIds.joinToString(",") { "?" }
    val byEmployee = mutableMapOf<String, MutableList<DailyAttendance>>()
    db.rawQuery("""
        SELECT d.*, g.scope_type AS grant_scope_type
        FROM daily_attendance d
        LEFT JOIN leave_permission_grants g ON g.id = d.grant_id
        WHERE d.employee_id IN ($placeholders) AND d.attendance_date >= ? AND d.attendance_date <= ?
        ORDER BY d.attendance_date
    """.trimIndent(), employeeIds.toTypedArray() + arrayOf(startDate, endDate)).use { cursor ->
        while (cursor.moveToNext()) {
            val record = cursorToDailyAttendance(cursor)
            byEmployee.getOrPut(record.employeeId) { mutableListOf() }.add(record)
        }
    }
    return byEmployee
}

/** Local point-in-time observation. The SQLite version is NOT a cloud revision.
 * No inferred identity, authentication, write authority or commit evidence.
 */
internal class MappedLocalAttendance internal constructor(
    val organizationId: java.util.UUID,
    val sourceLineage: java.util.UUID,
    val employeeId: java.util.UUID,
    val day: java.time.LocalDate,
    val statusId: java.util.UUID,
    val localVersion: Long
) {
    override fun toString() = "MappedLocalAttendance(redacted)"
}

/** Read exactly one local natural key using a separately reviewed migration
 * identity plan. The trusted caller must supply the actual source database,
 * its independently pinned lineage/organization and a current read checkpoint.
 * No UUID guessing, employee-code matching, migration or attendance writes.
 */
internal fun readMappedLocalAttendance(db: SQLiteDatabase,
    approved: MigrationIdentityMap.Plan?, expectedScope: MigrationIdentityMap.Scope,
    employeeId: java.util.UUID, day: java.time.LocalDate,
    current: () -> Boolean
): MappedLocalAttendance? {
    fun live() = try { current() } catch (_: Exception) { false }
    if (approved == null || approved.scope != expectedScope ||
        expectedScope.organization == java.util.UUID(0,0) ||
        expectedScope.sourceLineage == java.util.UUID(0,0) ||
        employeeId == java.util.UUID(0,0) || day.year !in 1..9999 || !live()) return null
    return try {
        val employee = approved.entries.entries.singleOrNull {
            it.key.kind == MigrationIdentityMap.Kind.EMPLOYEE && it.value == employeeId
        }?.key?.localId ?: return null
        if (!live()) return null
        val observed = db.rawQuery("""
            SELECT d.employee_id, d.attendance_date, d.status_id, d.version
            FROM daily_attendance d
            JOIN employees e ON e.id = d.employee_id
            JOIN statuses s ON s.id = d.status_id
            WHERE d.employee_id = ? AND d.attendance_date = ?
              AND NOT EXISTS (SELECT 1 FROM system_meta WHERE meta_key = 'integrity_restore_mode')
            LIMIT 2
        """.trimIndent(), arrayOf(employee,day.toString())).use { cursor ->
            if (!cursor.moveToNext() || !live()) return null
            if ((0..2).any { cursor.getType(it) != android.database.Cursor.FIELD_TYPE_STRING } ||
                cursor.getType(3) != android.database.Cursor.FIELD_TYPE_INTEGER ||
                cursor.getString(0) != employee || cursor.getString(1) != day.toString()) return null
            val localStatus = cursor.getString(2)
            val version = cursor.getLong(3)
            if (version <= 0 || cursor.moveToNext() || !live()) return null
            val cloudStatus = approved.resolve(MigrationIdentityMap.Kind.STATUS,localStatus)
            MappedLocalAttendance(expectedScope.organization,expectedScope.sourceLineage,
                employeeId,day,cloudStatus,version)
        }
        observed.takeIf { live() }
    } catch (_: Exception) { null }
}
