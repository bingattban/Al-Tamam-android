package com.altamam.app.security

import com.altamam.app.model.*
import java.time.LocalDate
import java.util.UUID

/** Offline review of a consistent, single-organization source snapshot. No writes, ID generation
 * or network access. A clean result is necessary, not sufficient, for a migration. */
object CloudMigrationPreflight {
    enum class Entity { SHIFT, STATUS, EMPLOYEE, GRANT }
    data class Mapping(val entity: Entity, val localId: String, val cloudId: UUID)
    data class ReservedCode(val code: String, val employeeId: String)
    data class Snapshot(
        val shifts: List<Shift>, val statuses: List<AttendanceStatus>, val employees: List<Employee>,
        val grants: List<LeavePermissionGrant>, val employeeHistory: List<EmployeeHistoryRecord>,
        val statusHistory: List<StatusHistoryRecord>, val attendance: List<DailyAttendance>,
        val reservedCodes: List<ReservedCode>
    )
    enum class Issue {
        INVALID_SOURCE_ID, DUPLICATE_SOURCE_ID, MISSING_MAPPING, UNKNOWN_MAPPING,
        DUPLICATE_MAPPING, INVALID_CLOUD_ID, DUPLICATE_CLOUD_ID,
        INVALID_DATE, INVALID_REVISION, INVALID_CODE, MISSING_REFERENCE,
        DUPLICATE_ATTENDANCE_DAY, DUPLICATE_RESERVED_CODE, MISSING_RESERVED_CODE,
        RESERVED_CODE_OWNER_MISMATCH, INVALID_COLOR
    }
    // No names, codes, tokens or row contents in diagnostic output.
    data class Finding(val area: String, val issue: Issue, val count: Int)

    fun inspect(source: Snapshot, mappings: List<Mapping>): List<Finding> {
        val counts = linkedMapOf<Pair<String, Issue>, Int>()
        fun flag(area: String, issue: Issue) {
            val key = area to issue
            counts[key] = (counts[key] ?: 0) + 1
        }
        fun ids(area: String, rows: List<String>): Set<String> {
            val seen = hashSetOf<String>()
            for (id in rows) {
                if (id.isBlank()) flag(area, Issue.INVALID_SOURCE_ID)
                if (!seen.add(id)) flag(area, Issue.DUPLICATE_SOURCE_ID)
            }
            return seen
        }
        val inventories = mapOf(
            Entity.SHIFT to ids("SHIFT", source.shifts.map { it.id }),
            Entity.STATUS to ids("STATUS", source.statuses.map { it.id }),
            Entity.EMPLOYEE to ids("EMPLOYEE", source.employees.map { it.id }),
            Entity.GRANT to ids("GRANT", source.grants.map { it.id })
        )
        val plan = mappings.groupBy { it.entity }
        for ((entity, inventory) in inventories) {
            val area = entity.name
            val seen = hashSetOf<String>()
            val cloudIds = hashSetOf<UUID>()
            for (row in plan[entity].orEmpty()) {
                if (row.localId !in inventory) flag(area, Issue.UNKNOWN_MAPPING)
                if (!seen.add(row.localId)) flag(area, Issue.DUPLICATE_MAPPING)
                if (row.cloudId == UUID(0L, 0L)) flag(area, Issue.INVALID_CLOUD_ID)
                // Target primary keys are per entity/table and organization.
                if (!cloudIds.add(row.cloudId)) flag(area, Issue.DUPLICATE_CLOUD_ID)
            }
            for (id in inventory) if (id !in seen) flag(area, Issue.MISSING_MAPPING)
        }
        fun ref(area: String, entity: Entity, id: String) {
            if (id !in inventories.getValue(entity) || id.isBlank()) flag(area, Issue.MISSING_REFERENCE)
        }
        fun day(area: String, value: String): LocalDate? {
            val date = if (value.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")))
                runCatching { LocalDate.parse(value) }.getOrNull() else null
            if (date == null || date.year !in 1..9999) {
                flag(area, Issue.INVALID_DATE)
                return null
            }
            return date
        }
        fun color(area: String, value: String) {
            if (!value.matches(Regex("#[0-9A-Fa-f]{6}"))) flag(area, Issue.INVALID_COLOR)
        }
        fun validCode(value: String): Boolean {
            val trimmed = value.trim()
            return trimmed.isNotEmpty() && trimmed.codePointCount(0, trimmed.length) <= 128 && '\u0000' !in value
        }
        val codeOwners = mutableMapOf<String, String>()
        for (row in source.reservedCodes) {
            ref("REGISTRY", Entity.EMPLOYEE, row.employeeId)
            if (!validCode(row.code)) flag("REGISTRY", Issue.INVALID_CODE)
            if (codeOwners.putIfAbsent(row.code, row.employeeId) != null)
                flag("REGISTRY", Issue.DUPLICATE_RESERVED_CODE)
        }
        fun code(area: String, value: String, employee: String) {
            if (!validCode(value)) flag(area, Issue.INVALID_CODE)
            val owner = codeOwners[value]
            if (owner == null) flag(area, Issue.MISSING_RESERVED_CODE)
            else if (owner != employee) flag(area, Issue.RESERVED_CODE_OWNER_MISMATCH)
        }
        for (row in source.employees) {
            ref("EMPLOYEE", Entity.SHIFT, row.shiftId)
            code("EMPLOYEE", row.employeeCode, row.id)
            val joined = day("EMPLOYEE", row.joinedDate)
            val removed = row.removedDate?.let { day("EMPLOYEE", it) }
            if (joined != null && removed != null && removed < joined) flag("EMPLOYEE", Issue.INVALID_DATE)
            if (row.version < 1) flag("EMPLOYEE", Issue.INVALID_REVISION)
        }
        for (row in source.statuses) color("STATUS", row.colorHex)
        ids("EMPLOYEE_HISTORY", source.employeeHistory.map { it.id })
        for (row in source.employeeHistory) {
            ref("EMPLOYEE_HISTORY", Entity.EMPLOYEE, row.employeeId)
            ref("EMPLOYEE_HISTORY", Entity.SHIFT, row.shiftId)
            code("EMPLOYEE_HISTORY", row.employeeCode, row.employeeId)
            day("EMPLOYEE_HISTORY", row.effectiveDate)
        }
        ids("STATUS_HISTORY", source.statusHistory.map { it.id })
        for (row in source.statusHistory) {
            ref("STATUS_HISTORY", Entity.STATUS, row.statusId)
            day("STATUS_HISTORY", row.effectiveDate)
            color("STATUS_HISTORY", row.colorHex)
        }
        for (row in source.grants) {
            row.sourceShiftId?.let { ref("GRANT", Entity.SHIFT, it) }
            val start = day("GRANT", row.startDate)
            val end = day("GRANT", row.endDate)
            if (start != null && end != null && end < start) flag("GRANT", Issue.INVALID_DATE)
        }
        ids("ATTENDANCE", source.attendance.map { it.id })
        val days = hashSetOf<Pair<String, String>>()
        for (row in source.attendance) {
            ref("ATTENDANCE", Entity.EMPLOYEE, row.employeeId)
            ref("ATTENDANCE", Entity.STATUS, row.statusId)
            row.grantId?.let { ref("ATTENDANCE", Entity.GRANT, it) }
            day("ATTENDANCE", row.attendanceDate)
            if (!days.add(row.employeeId to row.attendanceDate)) flag("ATTENDANCE", Issue.DUPLICATE_ATTENDANCE_DAY)
            if (row.version < 1) flag("ATTENDANCE", Issue.INVALID_REVISION)
        }
        return counts.map { (key, count) -> Finding(key.first, key.second, count) }
    }
}
