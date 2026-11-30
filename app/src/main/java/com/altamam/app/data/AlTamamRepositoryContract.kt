package com.altamam.app.data

import com.altamam.app.model.*
import com.altamam.app.util.DateUtils
import java.time.LocalDate
import java.time.YearMonth

/** Authentication, active session verification, and user settings boundary. */
interface AuthSessionGateway {
    fun login(usernameInput: String, passwordInput: String): UserAccount
    fun saveAuthorizedSettings(settings: AppSettings)
    fun logout()
    fun requireActiveSession(): UserAccount
    fun isLocalRootSetupPending(): Boolean
    fun needsLegacyCredentialReview(): Boolean
    fun completeLocalRootSetup(newPassword: String, confirmPassword: String)
    fun changeOwnPassword(oldPassword: String, newPassword: String, confirmPassword: String)
}

/** Administrative user account lifecycle boundary. */
interface UserManagementGateway {
    fun listUsers(): List<UserAccount>
    fun createUser(
        username: String,
        role: UserRole,
        fullNameInput: String,
        linkedEmployeeId: String?,
        password: String,
        confirmPassword: String
    ): UserAccount
    fun updateUser(targetUserId: String, newFullName: String, newLinkedEmployeeId: String?, expected: UserAccount): UserAccount
    fun setUserActive(targetUserId: String, active: Boolean, expected: UserAccount)
    fun resetUserPassword(targetUserId: String, newPassword: String, confirmPassword: String, expected: UserAccount)
    fun deleteUser(targetUserId: String, expected: UserAccount)
}

/** Personnel roster, history, and identity boundary. */
interface PersonnelGateway {
    fun listActiveEmployees(searchQuery: String = "", shiftId: String? = null): List<Employee>
    fun checkDuplicateFullName(fullName: String, excludeEmployeeId: String? = null): Boolean
    fun addEmployee(
        employeeCode: String,
        rank: String,
        fullName: String,
        shiftId: String,
        joinedDate: String = DateUtils.todayStr(),
        duplicateNameConfirmed: Boolean = false
    ): Employee
    fun updateEmployee(
        employeeId: String,
        expectedVersion: Int,
        newEmployeeCode: String,
        newRank: String,
        newFullName: String,
        newShiftId: String,
        effectiveDate: String = DateUtils.todayStr(),
        duplicateNameConfirmed: Boolean = false
    ): Employee
    fun removeEmployeesFromForce(employeeIds: List<String>, expectedVersions: Map<String, Int>): Pair<Int, Int>
    fun listRemovedEmployees(): List<Employee>
    fun rejoinEmployee(employeeId: String, expectedVersion: Int): Employee
    fun getEmployeeProfile(employeeId: String): EmployeeProfileData
}

/** Daily attendance, quick attendance, past correction, and rollover boundary. */
interface AttendanceGateway {
    fun runAutoRolloverIfNeeded(targetEndDate: LocalDate = DateUtils.today()): Int
    fun getHomeData(dateStr: String = DateUtils.todayStr()): Pair<List<HomeSummaryCard>, List<HomeEmployeeRow>>
    fun getAttendanceGapsForDate(dateStr: String): List<Employee>
    fun previewDailyApprovalConflicts(
        employeeIds: List<String>, statusId: String,
        startDateStr: String, endDateStr: String,
        leaveScopeShiftId: String? = null
    ): List<String>
    fun previewDailyStatusReplacements(
        employeeIds: List<String>, statusId: String, startDateStr: String, endDateStr: String
    ): List<String>
    fun previewDailyApproval(
        employeeIds: List<String>, statusId: String, startDateStr: String,
        endDateStr: String, reason: String, leaveScopeShiftId: String? = null,
        fullShiftId: String? = null
    ): DailyApprovalPreview
    fun approveDailyStatus(
        employeeIds: List<String>,
        statusId: String,
        startDateStr: String,
        endDateStr: String,
        reason: String,
        leaveScopeShiftId: String? = null, // null = individual; non-null = group shift leave
        expectedGroupEmployeeIds: List<String>? = null,
        expectedPreviewSignature: String,
        fullShiftId: String? = null
    ): Int
    fun previewQuickAttendance(input: QuickAttendanceInput): QuickAttendancePreview
    fun commitQuickAttendance(preview: QuickAttendancePreview): Int
    fun getEmployeeAttendanceInRange(employeeId: String, startDate: String, endDate: String): List<Pair<DailyAttendance, AttendanceStatus>>
    fun previewPastCorrectionImpact(
        employeeId: String, startDateStr: String, endDateStr: String,
        newStatusId: String, reason: String,
        exceptionalClosedMonthOverride: Boolean = false
    ): CorrectionImpactPreview
    fun applyPastCorrection(
        employeeId: String,
        startDateStr: String,
        endDateStr: String,
        newStatusId: String,
        reason: String,
        exceptionalClosedMonthOverride: Boolean = false,
        expectedPreviewSignature: String
    ): Int
}

/** Monthly roster, reporting, analytics, and smart notifications boundary. */
interface RosterAnalyticsGateway {
    fun getMonthlyRoster(
        yearMonth: YearMonth,
        shiftIdFilter: String? = null,
        searchQuery: String = "",
        employeeIdFilter: String? = null
    ): List<MonthlyEmployeeRow>
    fun getMonthlyRosterPage(yearMonth: YearMonth, shiftIdFilter: String?, searchQuery: String, page: Int, pageSize: Int): MonthlyRosterPage
    fun listEmployeesForReporting(startDateStr: String, endDateStr: String): List<Employee>
    fun generateReports(
        employeeIds: List<String>,
        startDateStr: String,
        endDateStr: String
    ): List<EmployeePeriodReport>
    fun getEmployeePeriodDetails(employeeId: String, startDate: String, endDate: String): Pair<EmployeePeriodReport, List<Pair<DailyAttendance, AttendanceStatus>>>
    fun addReminderNote(title: String, message: String, reminderDate: String = com.altamam.app.util.DateUtils.todayStr(), reminderTime: String = "00:00", repeatCount: Int = 1, intervalMinutes: Int = 5)
    fun changeReminderNoteState(id: String, delete: Boolean)
    fun nextReminderPopup(): SmartNotification?
    fun acknowledgeReminderPopup(id: String, expectedCount: Int): Boolean
    fun listReminderNotes(): List<SmartNotification>
    fun getSmartNotifications(): List<SmartNotification>
    fun getAnalytics(
        startDateStr: String, endDateStr: String, shiftIdFilter: String? = null,
        employeeIdFilter: String? = null
    ): AnalyticsSummary
}

/** Status catalog, shift definitions, and 2-stage Excel import boundary. */
interface CatalogImportGateway {
    fun listStatuses(includeArchived: Boolean = false): List<AttendanceStatus>
    fun addCustomStatus(name: String, symbol: String, colorHex: String): AttendanceStatus
    fun updateCustomStatus(statusId: String, newName: String, newSymbol: String, newColorHex: String, expected: AttendanceStatus)
    fun archiveOrDeleteCustomStatus(statusId: String, expected: AttendanceStatus): String
    fun getStatusDefinitionHistory(statusId: String): List<StatusHistoryRecord>
    fun listShifts(includeEmptyUnassigned: Boolean = false): List<Shift>
    fun addShift(name: String): Shift
    fun renameShift(shiftId: String, newName: String, expectedName: String)
    fun previewExcelImport(rawRows: List<Pair<Int, List<String>>>): ImportPreviewResult
    fun commitExcelImport(preview: ImportPreviewResult): ImportCommitSummary
}

/** Audit trail and encrypted backup/restore boundary. */
interface GovernanceBackupGateway {
    fun listAuditLogs(searchQuery: String = "", limit: Int = 300): List<AuditLogEntry>
    fun deleteAuditLog(id: Long, operatorPassword: String)
    fun configureDailyBackup(passphrase: String)
    fun dailyBackupStatus(): String
    fun readDailyBackup(index: Int = 0): ByteArray
    fun createEncryptedBackup(passphrase: String): ByteArray
    fun readPreRestoreSafetyBackup(index: Int = 0): ByteArray
    fun verifyBackup(encryptedBytes: ByteArray, passphrase: String): String
    fun verifyRestoreOperatorPassword(password: String)
    fun restoreEncryptedBackup(encryptedBytes: ByteArray, passphrase: String, operatorPassword: String, safetyPassphrase: String = passphrase)
}

/**
 * Local-first composite application boundary. Stable IDs, no SQLite or network handles.
 * Composed of 7 domain-focused gateways to support incremental Strangler migration (e.g. Supabase).
 */
interface AlTamamRepositoryContract :
    AuthSessionGateway,
    UserManagementGateway,
    PersonnelGateway,
    AttendanceGateway,
    RosterAnalyticsGateway,
    CatalogImportGateway,
    GovernanceBackupGateway
