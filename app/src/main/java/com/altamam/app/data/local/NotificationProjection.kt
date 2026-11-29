package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase
import com.altamam.app.model.SmartNotification
import com.altamam.app.util.DateUtils
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** Read-only projection; caller owns the authenticated transaction and the clock snapshot. */
internal fun buildSmartNotifications(db: SQLiteDatabase, today: LocalDate, readIds: Set<String>): List<SmartNotification> {
    val todayStr = DateUtils.formatDate(today)
    val tomorrowStr = DateUtils.formatDate(today.plusDays(1))
    val list = mutableListOf<SmartNotification>()

    // 1. Employees currently in Smart Pending (?) with count of consecutive pending days
    val members = readNotificationMembers(db, todayStr)
    for (member in members) {
        val emp = member.employee
        if (member.isPending) {
            val streakStart = checkNotNull(member.pendingStreakStart) { "لا يوجد سجل مطابق لبداية احتساب المدة" }
            val streakDays = ChronoUnit.DAYS.between(LocalDate.parse(streakStart), today) + 1
            check(streakDays > 0) { "مدة انتظار غير صالحة" }
            val originLabel = when (member.pendingOrigin) {
                "permission" -> "انتهى الإذن"
                "leave" -> "انتهت الإجازة"
                else -> "بانتظار تحديد الحالة"
            }
            val nId = "pending_${emp.id}_$todayStr"
            list.add(
                SmartNotification(
                    id = nId,
                    title = "$originLabel — بانتظار التأكيد (؟)",
                    message = "${emp.rank} ${emp.fullName} (${emp.employeeCode}) — معلّق منذ ${streakStart} ($streakDays يوم)",
                    severity = "urgent",
                    employeeId = emp.id,
                    isRead = nId in readIds
                )
            )
        }
    }

    // 2. Leaves / permissions ending today or tomorrow
    db.rawQuery(
        """
        SELECT g.id, g.grant_type, g.end_date, e.id, e.full_name, e.employee_code
        FROM leave_permission_grants g
        JOIN effective_grant_members m ON m.grant_id = g.id
        JOIN employees e ON e.id = m.employee_id
        WHERE e.is_active = 1 AND m.period_end IS NULL AND g.end_date IN (?, ?) AND m.period_start <= g.end_date
        ORDER BY g.end_date ASC
        """.trimIndent(),
        arrayOf(todayStr, tomorrowStr)
    ).use { c ->
        while (c.moveToNext()) {
            val gId = c.getString(0)
            val gType = if (c.getString(1) == "leave") "إجازة" else "إذن"
            val endD = c.getString(2)
            val empId = c.getString(3)
            val empName = c.getString(4)
            val empCode = c.getString(5)
            val whenTxt = if (endD == todayStr) "اليوم" else "غداً"
            val nId = "expiring_${gId}_${empId}_$todayStr"
            list.add(
                SmartNotification(
                    id = nId,
                    title = "قرب انتهاء $gType ($whenTxt)",
                    message = "$empName ($empCode) — تاريخ انتهاء $gType: $endD",
                    severity = "warning",
                    employeeId = empId,
                    isRead = nId in readIds,
                    expirationDate = endD
                )
            )
        }
    }

    // D07/B11: Cover EVERY eligible historical date, including removed employees.
    // Unique, validated ISO dates mean that a period with one record per eligible day is complete.
    // Skip only those complete periods using the covering index; analyze incomplete periods exactly as before.
    // No cache, no date cut-off and no inferred attendance; count and scan share the same snapshot.
    db.rawQuery(
        """
        SELECT e.id, e.employee_code, e.full_name, e.rank, p.start_date, p.end_date,
               d.attendance_date
        FROM employees e JOIN employee_membership_periods p ON p.employee_id=e.id
        LEFT JOIN daily_attendance d ON d.employee_id = e.id
            AND d.attendance_date BETWEEN p.start_date AND min(coalesce(p.end_date, ?1), ?1)
        WHERE p.start_date <= ?1
            AND (SELECT COUNT(*) FROM daily_attendance counted INDEXED BY idx_daily_emp_date
                 WHERE counted.employee_id = p.employee_id
                   AND counted.attendance_date BETWEEN p.start_date AND min(coalesce(p.end_date, ?1), ?1))
                <> julianday(min(coalesce(p.end_date, ?1), ?1)) - julianday(p.start_date) + 1
        ORDER BY e.id, p.start_date, d.attendance_date
        """.trimIndent(), arrayOf(todayStr)
    ).use { c ->
        var previousEmployeeId: String? = null
        var previousPeriodStart: String? = null
        var checker: com.altamam.app.util.AttendanceGapAnalyzer? = null
        var name = ""
        var code = ""
        var rank = ""
        fun finishEmployee() {
            val employeeId = previousEmployeeId ?: return
            val result = checker?.finish() ?: return
            if (result.count == 0L) return
            // Include the gap signature so a newly detected historical gap becomes unread.
            val id = "integrity_${employeeId}_${result.firstDate}_${result.lastDate}_${result.count}"
            list.add(SmartNotification(
                id = id,
                title = "سجلات حضور تاريخية ناقصة (${result.count} يوم)",
                message = "$rank $name ($code) — من ${result.firstDate} إلى ${result.lastDate}. يلزم مراجعة السجلات المستحقة دون افتراض حضور أو غياب.",
                severity = "urgent", employeeId = employeeId, isRead = id in readIds
            ))
        }
        while (c.moveToNext()) {
            val employeeId = c.getString(0)
            if (previousEmployeeId != employeeId || previousPeriodStart != c.getString(4)) {
                finishEmployee()
                previousEmployeeId = employeeId
                previousPeriodStart = c.getString(4)
                code = c.getString(1)
                name = c.getString(2)
                rank = c.getString(3)
                val start = DateUtils.parseDate(c.getString(4))
                val removed = c.getString(5)?.let { DateUtils.parseDate(it) }
                checker = com.altamam.app.util.AttendanceGapAnalyzer(start, minOf(today, removed ?: today))
            }
            c.getString(6)?.let { checker?.accept(DateUtils.parseDate(it)) }
        }
        finishEmployee()
    }

    // 3. Employees placed in default 'غير محدد' shift needing review after Excel import
    for (member in members) {
        val emp = member.employee
        if (emp.shiftId != AlTamamDbHelper.SHIFT_UNASSIGNED_ID) continue
        val nId = "unassigned_${emp.id}"
        val origShift = emp.importedUnknownShiftName?.ifBlank { "لم يرد اسم شفت في الملف" } ?: "غير معروف"
        list.add(
            SmartNotification(
                id = nId,
                title = "موظف في شفت «غير محدد» للمراجعة",
                message = "${emp.fullName} (${emp.employeeCode}) — الشفت الوارد بالملف: $origShift",
                severity = "info",
                employeeId = emp.id,
                isRead = nId in readIds
            )
        )
    }

    return list
}
