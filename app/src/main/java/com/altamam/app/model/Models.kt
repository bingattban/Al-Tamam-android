package com.altamam.app.model

enum class UserRole(val dbValue: String, val arabicLabel: String) {
    SUPER_ADMIN("super_admin", "الإدارة العامة"),
    ADMIN("admin", "الإدارة"),
    SUPERVISOR("supervisor", "مشرف");

    companion object {
        fun fromDb(value: String): UserRole =
            entries.firstOrNull { it.dbValue == value }
                ?: throw DomainException("دور الحساب غير صالح")
    }
}

enum class MonthArchiveState(val arabicLabel: String) {
    OPEN("شهر جارٍ"),
    PRELIM_CLOSED("مكتمل مبدئياً (ضمن نافذة 10 أيام)"),
    LOCKED("مغلق نهائياً")
}

data class UserAccount(
    val id: String,
    val username: String,
    val internalEmail: String,
    val fullName: String,
    val role: UserRole,
    val linkedEmployeeId: String?,
    val isActive: Boolean,
    val isProtectedRoot: Boolean,
    val createdAt: String,
    val updatedAt: String,
    val authVersion: Long = 0L,
    // Assigned only by SessionManager; database account rows never contain a session token.
    val sessionId: String = ""
) {
    /** Reject inconsistent privileged account records even if storage guards are bypassed. */
    fun hasValidRoleShape(): Boolean = when (role) {
        UserRole.SUPER_ADMIN -> isProtectedRoot && linkedEmployeeId == null
        UserRole.ADMIN -> !isProtectedRoot
        UserRole.SUPERVISOR -> !isProtectedRoot && (!isActive || !linkedEmployeeId.isNullOrBlank())
    }

    /** Opaque UI owner key. Unbound account models retain their ordinary identifier. */
    val sessionOwnerId: String get() = sessionId.ifBlank { id }
}

data class Shift(
    val id: String,
    val name: String,
    val isDefaultUnassigned: Boolean = false,
    val activeEmployeeCount: Int = 0
)

data class AttendanceStatus(
    val id: String,
    val codeKey: String,
    val name: String,
    val symbol: String,
    val colorHex: String,
    val textColorHex: String = "#FFFFFF",
    val isSystem: Boolean = false,
    val isSmartPending: Boolean = false,
    val isArchived: Boolean = false,
    val sortOrder: Int = 100
)

data class StatusHistoryRecord(
    val id: String,
    val statusId: String,
    val effectiveDate: String,
    val name: String,
    val symbol: String,
    val colorHex: String,
    val createdAt: String
)

data class Employee(
    val id: String,
    val employeeCode: String,
    val rank: String,
    val fullName: String,
    val shiftId: String,
    val shiftName: String = "",
    val joinedDate: String,
    val isActive: Boolean = true,
    val removedDate: String? = null,
    val importedUnknownShiftName: String? = null,
    val version: Int = 1
)

data class EmployeeHistoryRecord(
    val id: String,
    val employeeId: String,
    val effectiveDate: String,
    val employeeCode: String,
    val fullName: String,
    val rank: String,
    val shiftId: String,
    val shiftName: String,
    val changedByName: String,
    val createdAt: String
)

data class LeavePermissionGrant(
    val id: String,
    val grantType: String,
    val scopeType: String,
    val sourceShiftId: String?,
    val sourceShiftNameSnapshot: String?,
    val startDate: String,
    val endDate: String,
    val reason: String,
    val createdByUserId: String,
    val createdAt: String
)

data class DailyAttendance(
    val id: String,
    val employeeId: String,
    val attendanceDate: String,
    val statusId: String,
    val sourceType: String,
    val grantId: String?,
    val grantScopeType: String?,
    val pendingOriginType: String?,
    val reason: String?,
    val approvedByUserId: String?,
    val approvedByName: String?,
    val approvedAt: String,
    val version: Int = 1
)

data class StreakInfo(
    val statusId: String,
    val startDate: String,
    val daysCount: Int
) {
    fun formatArabic(): String = "$daysCount يوم (منذ $startDate)"

    companion object {
        /** Rows must be newest first. A missing date or different status ends the streak. */
        fun fromDescending(targetDate: String, statusId: String, rows: Sequence<Pair<String, String>>): StreakInfo {
            var expected = java.time.LocalDate.parse(targetDate)
            var start = targetDate
            var count = 0
            for ((date, status) in rows) {
                if (java.time.LocalDate.parse(date) != expected || status != statusId) break
                count++
                start = date
                expected = expected.minusDays(1)
            }
            check(count > 0) { "لا يوجد سجل مطابق لبداية احتساب المدة" }
            return StreakInfo(statusId, start, count)
        }
    }
}

data class HomeEmployeeRow(
    val employee: Employee,
    val status: AttendanceStatus?,
    val dailyAttendance: DailyAttendance?,
    val streak: StreakInfo?
) {
    val contextualStatusName: String
        get() = when {
            status == null || dailyAttendance == null -> "سجل ناقص — بحاجة للمراجعة"
            status.isSmartPending -> when (dailyAttendance.pendingOriginType) {
                "permission" -> "انتهى الإذن (؟)"
                "leave" -> "انتهت الإجازة (؟)"
                else -> "بانتظار التأكيد (؟)"
            }
            else -> status.name
        }
}

data class HomeSummaryCard(
    val key: String,
    val title: String,
    val symbol: String,
    val count: Int,
    val bgColorHex: String,
    val textColorHex: String,
    val isSmartPending: Boolean = false
)

data class MonthlyEmployeeRow(
    val employeeId: String,
    val employeeCode: String,
    val rank: String,
    val fullName: String,
    val shiftId: String,
    val shiftName: String,
    val joinedDate: String,
    val removedDate: String?,
    val dayStatuses: Map<Int, AttendanceStatus>,
    val dayRecords: Map<Int, DailyAttendance>,
    // Eligible date without an approved attendance entry (not a regular status).
    val missingEligibleDays: Set<Int> = emptySet(),
    // With a shift filter, these days belong to a different shift (NOT absence or data gaps).
    val outsideSelectedShiftDays: Set<Int> = emptySet(),
    // Eligible future date without a scheduled/approved record, not an absence or integrity gap.
    val futureUnrecordedDays: Set<Int> = emptySet()
) {
    fun daySymbol(day: Int): String = dayStatuses[day]?.symbol ?: when (day) {
        in outsideSelectedShiftDays -> "·"
        in missingEligibleDays -> "!"
        in futureUnrecordedDays -> "…"
        else -> "-"
    }
}

data class MonthlyRosterPage(val page: Int, val totalCount: Int, val rows: List<MonthlyEmployeeRow>)

data class AuditLogEntry(
    val id: Long,
    val actionName: String,
    val actorUserId: String?,
    val actorName: String,
    val targetDisplay: String,
    val createdAt: String,
    val beforeDetails: String,
    val afterDetails: String,
    val transactionId: String? = null
)

data class SmartNotification(
    val id: String,
    val title: String,
    val message: String,
    val severity: String,
    val employeeId: String?,
    val isRead: Boolean = false,
    val expirationDate: String? = null,
    val isReminderNote: Boolean = false,
    val reminderDate: String? = null,
    val reminderTime: String = "00:00",
    val reminderRepeatCount: Int = 1,
    val reminderStopped: Boolean = false,
    val reminderShownCount: Int = 0,
    val reminderNextAt: Long = 0L,
    val reminderIntervalMinutes: Int = 5
)

data class StatusReportBucket(
    val status: AttendanceStatus,
    val totalDays: Int,
    val individualDates: List<String>,
    val groupLeaveDaysCount: Int = 0,
    val labelOverride: String? = null
)

data class HistoricalIdentitySpan(
    val fromDate: String,
    val toDate: String,
    val employeeCode: String,
    val rank: String,
    val fullName: String,
    val shiftName: String
)

data class EmployeePeriodReport(
    val employee: Employee,
    val startDate: String,
    val endDate: String,
    val totalCalendarDays: Int,
    val recordedDays: Int,
    val outOfForceDays: Int,
    val missingEligibleDays: Int,
    val buckets: List<StatusReportBucket>,
    val historicalIdentityPeriods: List<HistoricalIdentitySpan> = emptyList()
)

data class MembershipPeriod(val startDate: String, val endDate: String?) {
    fun contains(date: String): Boolean = date >= startDate && (endDate == null || date <= endDate)
}

data class EmployeeProfileData(
    val employee: Employee,
    val currentStatus: AttendanceStatus?,
    val currentStreak: StreakInfo?,
    val recentDailyLogs: List<Pair<DailyAttendance, AttendanceStatus>>,
    val statusTotals: List<Pair<AttendanceStatus, Int>>,
    val history: List<EmployeeHistoryRecord>,
    val membershipPeriods: List<MembershipPeriod> = emptyList()
)

data class ImportRowCandidate(
    val excelRowNumber: Int,
    val employeeCode: String,
    val rank: String,
    val fullName: String,
    val shiftName: String,
    val resolvedShiftId: String?,
    val isUnknownShift: Boolean,
    val duplicateNameWarning: Boolean,
    val nonQuadrupleNameWarning: Boolean,
    val rejectionReason: String?
)

data class ImportPreviewResult(
    val totalRows: Int,
    val validNewRows: List<ImportRowCandidate>,
    val rejectedRows: List<ImportRowCandidate>,
    val unknownShiftRows: List<ImportRowCandidate>,
    val warningRows: List<ImportRowCandidate>,
    val previewOwnerId: String,
    val previewAuthVersion: Long,
    val previewSessionId: String = ""
) {
    val previewOwnerKey: String get() = previewSessionId.ifBlank { previewOwnerId }
}

data class ImportCommitSummary(
    val importedCount: Int,
    val rejectedCount: Int,
    val unknownShiftAssignedCount: Int,
    val warningsCount: Int,
    val details: List<String>
)

data class ShiftAnalyticsItem(
    val shiftName: String,
    val totalRecordedDays: Int,
    val presentDays: Int,
    val absentDays: Int,
    val leaveDays: Int,
    val permissionDays: Int,
    val pendingDays: Int,
    val customDays: Int
) {
}

data class AnalyticsSummary(
    val startDate: String,
    val endDate: String,
    val totalRecordedDays: Int,
    val presentDays: Int,
    val absentDays: Int,
    val leaveDays: Int,
    val permissionDays: Int,
    val pendingDays: Int,
    val statusBreakdown: List<Pair<AttendanceStatus, Int>>,
    val byShift: List<ShiftAnalyticsItem>,
    // Eligible days without a verified record must not disappear from statistics.
    val missingEligibleDays: Int = 0
) {
}

data class AppSettings(
    val autoLogoutMinutes: Int = 15,
    val notificationLeadMinutes: Int = 0,
    val notificationDurationSeconds: Int = 4,
    val notificationSoundEnabled: Boolean = true,
    val notificationToneUri: String = "",
    val arabicFontFamily: String = "PAIRED", // PAIRED (Cairo+Tajawal) | CAIRO | TAJAWAL
    val themeMode: String = "SYSTEM" // SYSTEM | LIGHT | DARK
)

class DomainException(message: String) : Exception(message)

/** Preview only; the caller confirms this exact snapshot before any attendance changes. */
data class CorrectionImpactPreview(
    val selectedDays: Int,
    val changedDerivedDays: Int,
    val filledMissingDays: Int,
    val firstAffectedDate: String?,
    val lastAffectedDate: String?,
    val protectedNextDate: String?,
    val signature: String
)


data class DailyApprovalPreview(val conflicts: List<String>, val replacements: List<String>, val signature: String, val members: List<Employee>, val status: AttendanceStatus)

/** Quick attendance is a read-only preview followed by one atomic commit. */
data class QuickTextEntry(val line: Int, val statusLabel: String, val name: String)
data class QuickParsedText(val date: String, val entries: List<QuickTextEntry>, val warnings: List<String>)
data class QuickGrantInput(val endDate: String, val reason: String)
data class QuickAttendanceInput(val text: String, val selectedIds: Map<Int,String> = emptyMap(), val excludedLines: Set<Int> = emptySet(), val grants: Map<Int,QuickGrantInput> = emptyMap())
data class QuickAttendanceRow(val entry: QuickTextEntry, val status: AttendanceStatus?, val candidates: List<Employee>, val selected: Employee?, val excluded: Boolean, val issue: String?, val note: String, val signature: String? = null, val correction: Boolean = false, val grantRequired: Boolean = false, val alreadyApproved: Boolean = false)
data class QuickAttendancePreview(val input: QuickAttendanceInput, val date: String, val officialToday: String, val actorId: String, val authVersion: Long, val warnings: List<String>, val rows: List<QuickAttendanceRow>, val sessionId: String = "") {
    val ready: List<QuickAttendanceRow> get() = rows.filter { !it.excluded && it.issue == null && !it.alreadyApproved && it.signature != null }
    val canCommit: Boolean get() = ready.isNotEmpty() && rows.none { !it.excluded && it.issue != null }
}
