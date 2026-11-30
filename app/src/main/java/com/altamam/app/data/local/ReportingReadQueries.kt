package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase
import com.altamam.app.model.*
import com.altamam.app.util.DateUtils
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** Read-only reporting projections. Repository owns authentication, validated dates and transactions. */
internal fun readEmployeesForReporting(db: SQLiteDatabase, startDateStr: String, endDateStr: String): List<Employee> {
    val result = mutableListOf<Employee>()
    db.rawQuery("""
        SELECT e.*, s.name AS shift_name FROM employees e
        JOIN shifts s ON e.shift_id = s.id
        WHERE EXISTS (SELECT 1 FROM employee_membership_periods p WHERE p.employee_id=e.id AND p.start_date<=? AND (p.end_date IS NULL OR p.end_date>=?))
        ORDER BY CAST(e.employee_code AS INTEGER), e.employee_code
    """.trimIndent(), arrayOf(endDateStr, startDateStr)).use { c ->
        while (c.moveToNext()) result.add(cursorToEmployee(c))
    }
    return result
}

/** Range read and historical labels within the caller's authorized snapshot. */
internal fun readEmployeeAttendanceRange(db: SQLiteDatabase, employeeId: String, startDate: String, endDate: String): List<Pair<DailyAttendance, AttendanceStatus>> {
    val statuses = getAllStatusesInternal(db, includeArchived = true).associateBy { it.id }
    val records = mutableListOf<DailyAttendance>()
    db.rawQuery(
        """
        SELECT d.*, g.scope_type AS grant_scope_type
        FROM daily_attendance d
        JOIN employees e ON e.id = d.employee_id
        LEFT JOIN leave_permission_grants g ON g.id = d.grant_id
        WHERE d.employee_id = ? AND d.attendance_date >= ? AND d.attendance_date <= ?
          AND EXISTS (SELECT 1 FROM employee_membership_periods p WHERE p.employee_id=d.employee_id AND p.start_date<=d.attendance_date AND (p.end_date IS NULL OR p.end_date>=d.attendance_date))
        ORDER BY d.attendance_date ASC
        """.trimIndent(),
        arrayOf(employeeId, startDate, endDate)
    ).use { c ->
        while (c.moveToNext()) records.add(cursorToDailyAttendance(c))
    }
    return resolveHistoricalAttendance(db, statuses, records)
}

internal fun buildEmployeeReports(db: SQLiteDatabase, employeeIds: List<String>, startDateStr: String, endDateStr: String, start: LocalDate, end: LocalDate, totalCalendarDays: Int): List<EmployeePeriodReport> {
    val statusMap = getAllStatusesInternal(db, includeArchived = true).associateBy { it.id }
    val shiftMap = getAllShiftsInternal(db, includeEmptyUnassigned = true).associateBy { it.id }

    val reports = mutableListOf<EmployeePeriodReport>()
    val statusByDate = mutableMapOf<Pair<String, String>, AttendanceStatus>()
    // Limit the intermediate attendance batch to about 5,000 rows (or one
    // employee for unusually long periods). The returned report list is unchanged.
    val batchSize = minOf(100, (5000 / totalCalendarDays.coerceAtLeast(1)).coerceAtLeast(1))
    for (chunk in employeeIds.distinct().chunked(batchSize)) {
        val employees = readApprovalEmployees(db, chunk)
        if (employees.isEmpty()) continue
        val history = MonthlyIdentityHistory.load(db, chunk.filter { it in employees }, startDateStr, endDateStr)
        val activeIds = chunk.filter { it in employees }
        val placeholders = activeIds.joinToString(",") { "?" }
        val recordsByEmployee = mutableMapOf<String, MutableList<DailyAttendance>>()
        db.rawQuery(
            """
            SELECT d.*, g.scope_type AS grant_scope_type
            FROM daily_attendance d
            LEFT JOIN leave_permission_grants g ON g.id = d.grant_id
            WHERE d.employee_id IN ($placeholders) AND d.attendance_date >= ? AND d.attendance_date <= ?
              AND EXISTS (SELECT 1 FROM employee_membership_periods p WHERE p.employee_id=d.employee_id AND p.start_date<=d.attendance_date AND (p.end_date IS NULL OR p.end_date>=d.attendance_date))
            ORDER BY d.employee_id ASC, d.attendance_date ASC
            """.trimIndent(),
            activeIds.toTypedArray() + arrayOf(startDateStr, endDateStr)
        ).use { c ->
            while (c.moveToNext()) {
                val record = cursorToDailyAttendance(c)
                recordsByEmployee.getOrPut(record.employeeId) { mutableListOf() }.add(record)
            }
        }
        val missingPairs = recordsByEmployee.values.asSequence().flatten()
            .map { it.statusId to it.attendanceDate }
            .filter { it.first in statusMap && it !in statusByDate }.distinct().toList()
        val loaded = loadHistoricalStatusPairs(db, statusMap, missingPairs)
        for (pair in missingPairs) statusByDate[pair] = loaded[pair] ?: statusMap.getValue(pair.first)
        for (empId in chunk) {
            val emp = employees[empId] ?: continue
            val snap = history.snapshot(emp, endDateStr, shiftMap)
            val eligiblePeriods = history.periodsFor(empId).mapNotNull { p ->
                val a = maxOf(start, DateUtils.parseDate(p.startDate))
                val b = minOf(end, p.endDate?.let(DateUtils::parseDate) ?: end)
                if (b < a) null else a to b
            }
            val identitySpans = mutableListOf<HistoricalIdentitySpan>()
            for ((eligibilityStart, eligibilityEnd) in eligiblePeriods) {
                val boundaries = mutableListOf(eligibilityStart)
                boundaries.addAll(history.changeDates(empId, DateUtils.formatDate(eligibilityStart), DateUtils.formatDate(eligibilityEnd)).map(DateUtils::parseDate))
                for (index in boundaries.indices) {
                    val begin = boundaries[index]
                    val finish = if (index + 1 < boundaries.size) boundaries[index + 1].minusDays(1) else eligibilityEnd
                    val atDate = history.snapshot(emp, DateUtils.formatDate(begin), shiftMap)
                    identitySpans.add(HistoricalIdentitySpan(DateUtils.formatDate(begin), DateUtils.formatDate(finish),
                        atDate.employeeCode, atDate.rank, atDate.fullName, atDate.shiftName))
                }
            }

            val records = recordsByEmployee[empId].orEmpty()

            val grouped = records.mapNotNull { rec ->
                statusMap[rec.statusId]?.let { current ->
                    rec to (statusByDate[rec.statusId to rec.attendanceDate] ?: current)
                }
            }.groupBy { (rec, status) ->
                status to (if (status.isSmartPending) rec.pendingOriginType else null)
            }
            val buckets = mutableListOf<StatusReportBucket>()

            for ((key, pairs) in grouped) {
                val (st, pendingOrigin) = key
                val recs = pairs.map { it.first }
                // Group shift leaves show day count ONLY without listing individual dates (Sections 6.4 & 15)
                val groupLeaveRecs = recs.filter { it.grantScopeType == "shift_group" }
                val individualRecs = recs.filter { it.grantScopeType != "shift_group" }

                val labelOverride = if (st.isSmartPending) {
                    when (pendingOrigin) {
                        "permission" -> "انتهى الإذن (؟)"
                        "leave" -> "انتهت الإجازة (؟)"
                        else -> "بانتظار التأكيد (؟)"
                    }
                } else null
                buckets.add(
                    StatusReportBucket(
                        status = st,
                        totalDays = recs.size,
                        individualDates = individualRecs.map { it.attendanceDate },
                        groupLeaveDaysCount = groupLeaveRecs.size,
                        labelOverride = labelOverride
                    )
                )
            }

            // Sort buckets: core order then pending last
            buckets.sortBy { it.status.sortOrder }

            // Differentiate non-eligible days from missing eligible attendance records.
            val eligibleDays = eligiblePeriods.sumOf { (a,b) -> ChronoUnit.DAYS.between(a,b).toInt()+1 }
            val validRecorded = records.size
            val missingEligibleDays = (eligibleDays - validRecorded).coerceAtLeast(0)
            val outOfForce = totalCalendarDays - eligibleDays
            reports.add(
                EmployeePeriodReport(
                    employee = snap,
                    startDate = startDateStr,
                    endDate = endDateStr,
                    totalCalendarDays = totalCalendarDays,
                    recordedDays = records.size,
                    outOfForceDays = outOfForce,
                    missingEligibleDays = missingEligibleDays,
                    buckets = buckets,
                    historicalIdentityPeriods = identitySpans
                )
            )
        }
    }
    return reports
}

internal fun buildAttendanceAnalytics(db: SQLiteDatabase, startDateStr: String, endDateStr: String, from: LocalDate, to: LocalDate, today: LocalDate, shiftIdFilter: String?, employeeIdFilter: String?): AnalyticsSummary {
    val selectedShift = shiftIdFilter?.takeUnless { it.isBlank() }
    val statuses = getAllStatusesInternal(db, includeArchived = true).associateBy { it.id }
    val shifts = getAllShiftsInternal(db, includeEmptyUnassigned = true).associateBy { it.id }

    val history = AnalyticsHistorySnapshot.load(db, startDateStr, endDateStr, statuses, employeeIdFilter)
    val recordEmployeeClause = if (employeeIdFilter != null) "AND d.employee_id = ?" else ""
    val membershipEmployeeClause = if (employeeIdFilter != null) "AND employee_id = ?" else ""
    val employeeArgs = listOfNotNull(employeeIdFilter)

    val countsByStatus = mutableMapOf<String, Int>()
    val historicalBreakdown = mutableMapOf<AttendanceStatus, Int>()
    val knownRecords = mutableSetOf<String>()
    val shiftAgg = mutableMapOf<String?, IntArray>() // [total, present, absent, leave, perm, pending, custom]
    var total = 0

    db.rawQuery(
        """
        SELECT d.employee_id, d.attendance_date, d.status_id
        FROM daily_attendance d
        JOIN employees e ON e.id = d.employee_id
        WHERE d.attendance_date >= ? AND d.attendance_date <= ?
          AND EXISTS (SELECT 1 FROM employee_membership_periods p WHERE p.employee_id=d.employee_id AND p.start_date<=d.attendance_date AND (p.end_date IS NULL OR p.end_date>=d.attendance_date))
          $recordEmployeeClause
        """.trimIndent(),
        arrayOf(startDateStr, endDateStr) + employeeArgs
    ).use { c ->
        while (c.moveToNext()) {
            val empId = c.getString(0)
            val dStr = c.getString(1)
            val stId = c.getString(2)
            if (employeeIdFilter != null && empId != employeeIdFilter) continue
            knownRecords.add("$empId|$dStr")
            val effectiveShiftId = history.shiftAt(empId, dStr)

            if (selectedShift != null && effectiveShiftId != selectedShift) continue

            total++
            countsByStatus[stId] = (countsByStatus[stId] ?: 0) + 1
            statuses[stId]?.let { base ->
                val actual = history.statusAt(base, dStr)
                historicalBreakdown[actual] = (historicalBreakdown[actual] ?: 0) + 1
            }
            val arr = shiftAgg.getOrPut(effectiveShiftId) { IntArray(7) }
            arr[0]++
            when (stId) {
                AlTamamDbHelper.STATUS_PRESENT_ID -> arr[1]++
                AlTamamDbHelper.STATUS_ABSENT_ID -> arr[2]++
                AlTamamDbHelper.STATUS_LEAVE_ID -> arr[3]++
                AlTamamDbHelper.STATUS_PERMISSION_ID -> arr[4]++
                AlTamamDbHelper.STATUS_PENDING_ID -> arr[5]++
                else -> arr[6]++
            }
        }
    }

    // D09/B11: Count eligible missing dates separately, never as absence or presence.
    val employeeCandidates = db.rawQuery(
        "SELECT employee_id, start_date, end_date FROM employee_membership_periods WHERE start_date <= ? AND (end_date IS NULL OR end_date >= ?) $membershipEmployeeClause",
        arrayOf(endDateStr, startDateStr) + employeeArgs
    )
    var missingEligible = 0
    employeeCandidates.use { c ->
        while (c.moveToNext()) {
            val empId = c.getString(0)
            if (employeeIdFilter != null && empId != employeeIdFilter) continue
            val joined = DateUtils.parseDate(c.getString(1))
            val removed = c.getString(2)?.let { DateUtils.parseDate(it) }
            var date = maxOf(from, joined)
            val end = if (removed == null) minOf(to, today)
                      else minOf(to, removed, today)
            while (!date.isAfter(end)) {
                val d = DateUtils.formatDate(date)
                if ("$empId|$d" !in knownRecords &&
                    (selectedShift == null || selectedShift == history.shiftAt(empId, d))) missingEligible++
                date = date.plusDays(1)
            }
        }
    }

    val breakdown = historicalBreakdown.entries.map { it.key to it.value }
        .sortedByDescending { it.second }

    val byShift = shiftAgg.map { (shId, a) ->
        ShiftAnalyticsItem(
            shiftName = shifts[shId]?.name ?: "شفت غير موثق تاريخيا",
            totalRecordedDays = a[0],
            presentDays = a[1],
            absentDays = a[2],
            leaveDays = a[3],
            permissionDays = a[4],
            pendingDays = a[5],
            customDays = a[6]
        )
    }.sortedByDescending { it.totalRecordedDays }

    return AnalyticsSummary(
        startDate = startDateStr,
        endDate = endDateStr,
        totalRecordedDays = total,
        presentDays = countsByStatus[AlTamamDbHelper.STATUS_PRESENT_ID] ?: 0,
        absentDays = countsByStatus[AlTamamDbHelper.STATUS_ABSENT_ID] ?: 0,
        leaveDays = countsByStatus[AlTamamDbHelper.STATUS_LEAVE_ID] ?: 0,
        permissionDays = countsByStatus[AlTamamDbHelper.STATUS_PERMISSION_ID] ?: 0,
        pendingDays = countsByStatus[AlTamamDbHelper.STATUS_PENDING_ID] ?: 0,
        statusBreakdown = breakdown,
        byShift = byShift,
        missingEligibleDays = missingEligible
    )
}
