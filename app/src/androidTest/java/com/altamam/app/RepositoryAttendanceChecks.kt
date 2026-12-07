package com.altamam.app

import android.content.Context
import com.altamam.app.data.AlTamamRepository
import com.altamam.app.data.local.AlTamamDbHelper
import com.altamam.app.model.DomainException
import com.altamam.app.model.UserRole
import com.altamam.app.security.SessionManager
import com.altamam.app.security.SecurityUtils
import org.json.JSONObject
import com.altamam.app.util.DateUtils
import java.time.YearMonth
import java.util.UUID

/** Runs real repository and SQLite code on an isolated Debug Android database. */
object RepositoryAttendanceChecks {
    private fun denied(action: () -> Unit) {
        try { action() } catch (_: DomainException) { return }
        error("Expected rejection")
    }
    fun run(context: Context, onTiming: (String, Long) -> Unit = { _, _ -> }) {
        var sectionStart = android.os.SystemClock.elapsedRealtime()
        fun completedSection(name: String) {
            val end = android.os.SystemClock.elapsedRealtime()
            onTiming(name, end - sectionStart)
            sectionStart = android.os.SystemClock.elapsedRealtime()
        }
        val tag = "DEMO-attendance-${UUID.randomUUID()}"
        val name = "$tag.db"
        val password = "Demo-${UUID.randomUUID()}"
        val today = DateUtils.today()
        fun day(ago: Long) = today.minusDays(ago).toString()
        val leave = AlTamamDbHelper.STATUS_LEAVE_ID
        val present = AlTamamDbHelper.STATUS_PRESENT_ID
        val absent = AlTamamDbHelper.STATUS_ABSENT_ID
        val pending = AlTamamDbHelper.STATUS_PENDING_ID
        try {
            AlTamamDbHelper(context, name).use { helper ->
                val repo = AlTamamRepository(context, helper, SessionManager(context, tag))
                repo.completeLocalRootSetup(password, password)
                repo.login("superadmin", password)
                val shift = repo.addShift("DEMO H04 A")
                val next = repo.addShift("DEMO H04 B")
                val a = repo.addEmployee("DEMO-H04-A", "جندي", "تجريبي اسم رباعي ألف", shift.id, day(8), false)
                val b = repo.addEmployee("DEMO-H04-B", "جندي", "تجريبي اسم رباعي باء", shift.id, day(8), false)
                val ids = listOf(a.id, b.id)
                denied { repo.previewDailyApproval(ids, leave, day(9), day(3), "DEMO", shift.id) }
                val preview = repo.previewDailyApproval(ids, leave, day(5), day(3), "DEMO group", shift.id)
                check(preview.conflicts.isEmpty() && preview.members.map { it.id }.toSet() == ids.toSet())
                check(repo.approveDailyStatus(ids, leave, day(5), day(3), "DEMO group", shift.id, ids, preview.signature) == 6)
                denied { repo.approveDailyStatus(ids, leave, day(5), day(3), "DEMO group", shift.id, ids, preview.signature) }
                repo.updateEmployee(b.id, b.version, b.employeeCode, b.rank, b.fullName, next.id, day(0), false)
                val c = repo.addEmployee("DEMO-H04-C", "جندي", "تجريبي اسم رباعي جيم", shift.id, day(0), false)
                // Simulate an interrupted/missed job in the disposable test database only.
                helper.writableDatabase.execSQL("UPDATE system_meta SET meta_value=? WHERE meta_key='last_rollover_date'", arrayOf(day(3)))
                repo.runAutoRolloverIfNeeded()
                check(repo.runAutoRolloverIfNeeded() == 0)
                for (id in ids) {
                    val days = repo.getEmployeeAttendanceInRange(id, day(5), day(0)).map { it.first }
                    check(days.size == 6 && days.count { it.statusId == leave } == 3)
                    check(days.count { it.statusId == pending && it.pendingOriginType == "leave" } == 3)
                    check(days.filter { it.statusId == leave }.map { it.grantId }.distinct().single() != null)
                }
                check(repo.getEmployeeAttendanceInRange(c.id, day(5), day(0)).isEmpty())
                val correction = repo.previewPastCorrectionImpact(a.id, day(2), day(2), present, "DEMO")
                check(repo.applyPastCorrection(a.id, day(2), day(2), present, "DEMO", false, correction.signature) == 3)
                val home = repo.getHomeData()
                check(home.second.single { it.employee.id == a.id }.streak?.daysCount == 3)
                check(home.second.single { it.employee.id == b.id }.status?.id == pending)
                val total = home.first.single { it.key == "total" }.count
                check(total == home.first.filter { it.key != "total" }.sumOf { it.count } + home.second.count { it.status == null })
                denied { repo.previewPastCorrectionImpact(a.id, day(10), day(10), absent, "DEMO") }
                val monthly = repo.getMonthlyRoster(YearMonth.from(today), searchQuery = b.employeeCode).single()
                check(monthly.dayStatuses[today.dayOfMonth]?.id == pending)
                completedSection("daily-rollover-correction")
                // Page results must match full historical projection, including shift filtering.
                for (month in listOf(YearMonth.from(today), YearMonth.from(today.minusDays(5))).distinct()) {
                    for (filter in listOf(null, shift.id, next.id)) {
                        for (query in listOf("", b.employeeCode, "NO-MATCH-DEMO")) {
                            val full = repo.getMonthlyRoster(month, filter, query)
                            val last = (full.size - 1).coerceAtLeast(0)
                            for (page in 0..last) {
                                val slice = repo.getMonthlyRosterPage(month, filter, query, page, 1)
                                check(slice.totalCount == full.size && slice.page == page)
                                check(slice.rows == full.drop(page).take(1))
                            }
                            val clamped = repo.getMonthlyRosterPage(month, filter, query, Int.MAX_VALUE, 1)
                            check(clamped.page == last && clamped.rows == full.drop(last).take(1))
                        }
                    }
                }
                completedSection("monthly-pagination")
                val rows = listOf(2 to listOf("1", "DEMO-EX-DUP", "جندي", "اسم رباعي فرد تجريبي", shift.name),
                    3 to listOf("2", "DEMO-EX-DUP", "جندي", "اسم رباعي فرد آخر", shift.name),
                    4 to listOf("3", "DEMO-EX-OK", "جندي", "اسم رباعي فرد جديد", "شفت مجهول"))
                val import = repo.previewExcelImport(rows)
                check(import.validNewRows.size == 1 && import.rejectedRows.size == 2)
                check(repo.commitExcelImport(import).importedCount == 1)
                check(repo.listActiveEmployees("DEMO-EX-OK").single().importedUnknownShiftName == "شفت مجهول")
                denied { repo.commitExcelImport(import) }
                // PHASE 08: the same actual records reconcile in reports, profile and analytics.
                val report = repo.generateReports(ids, day(5), day(0))
                for (rep in report) {
                    check(rep.recordedDays == 6 && rep.buckets.sumOf { it.totalDays } == 6)
                    check(rep.missingEligibleDays == 0 && rep.outOfForceDays == 0)
                    val group = rep.buckets.single { it.status.id == leave }
                    check(group.groupLeaveDaysCount == 3 && group.individualDates.isEmpty())
                    val analytics = repo.getAnalytics(day(5), day(0), null, rep.employee.id)
                    check(analytics.totalRecordedDays == rep.recordedDays)
                    check(analytics.pendingDays == rep.buckets.filter { it.status.isSmartPending }.sumOf { it.totalDays })
                    check(analytics.missingEligibleDays == rep.missingEligibleDays)
                    check(repo.getEmployeeProfile(rep.employee.id).recentDailyLogs.count { it.first.attendanceDate >= day(5) } == 6)
                }
                check(report.single { it.employee.id == b.id }.buckets.single { it.status.isSmartPending }.individualDates.size == 3)
                check(repo.getAnalytics(day(5), day(0), next.id, b.id).pendingDays == 1)
                denied { repo.generateReports(ids, day(5), today.plusDays(1).toString()) }
                denied { repo.getAnalytics(day(5), today.plusDays(1).toString(), null, null) }

                // Future approved leave is planning data, not actual attendance in the profile.
                val tomorrow = today.plusDays(1).toString()
                val dayAfter = today.plusDays(2).toString()
                val planned = repo.previewDailyApproval(listOf(c.id), leave, tomorrow, dayAfter, "DEMO planned")
                check(repo.approveDailyStatus(listOf(c.id), leave, tomorrow, dayAfter, "DEMO planned",
                    expectedPreviewSignature = planned.signature) == 2)
                check(repo.getEmployeeAttendanceInRange(c.id, tomorrow, dayAfter).size == 2)
                val actualProfile = repo.getEmployeeProfile(c.id)
                check(actualProfile.statusTotals.isEmpty() && actualProfile.recentDailyLogs.isEmpty())
                val actualReport = repo.generateReports(listOf(c.id), day(0), day(0)).single()
                check(actualReport.recordedDays == 0 && actualReport.missingEligibleDays == 1)
                check(repo.getAnalytics(day(0), day(0), null, c.id).totalRecordedDays == 0)
                // Server fields cannot be passed through AppSettings anymore.
                check(com.altamam.app.security.CloudServerConfig.DATA_SOURCE_MODE == "LOCAL_SQLITE")
                check(com.altamam.app.model.AppSettings::class.java.declaredFields.none {
                    it.name in setOf("supabaseUrl", "supabaseAnonKey", "dataSourceMode")
                })

                // PHASE 09: opening alerts must not roll over, mutate attendance or append audit rows.
                val db = helper.writableDatabase
                fun rows(table: String): Set<List<String?>> = db.rawQuery("SELECT * FROM $table", null).use { cur ->
                    buildSet { while (cur.moveToNext()) add(cur.columnNames.indices.map { cur.getString(it) }) }
                }
                db.execSQL("UPDATE system_meta SET meta_value=? WHERE meta_key='last_rollover_date'", arrayOf(day(1)))
                val dailyBeforeAlerts = rows("daily_attendance")
                val metaBeforeAlerts = rows("system_meta")
                val auditBeforeAlerts = rows("audit_logs")
                val alerts = repo.getSmartNotifications()
                check(alerts.any { it.employeeId == b.id && it.id.startsWith("pending_") })
                check(rows("daily_attendance") == dailyBeforeAlerts && rows("system_meta") == metaBeforeAlerts && rows("audit_logs") == auditBeforeAlerts)
                db.execSQL("UPDATE system_meta SET meta_value=? WHERE meta_key='last_rollover_date'", arrayOf(day(0)))

                // J08: ordinal values are optional and need not be unique; identity columns still required.
                val optionalOrdinals = repo.previewExcelImport(listOf(
                    2 to listOf("", "DEMO-J08-1", "جندي", "اسم رباعي أول تجريبي", shift.name),
                    3 to listOf("7", "DEMO-J08-2", "جندي", "اسم رباعي ثاني تجريبي", shift.name),
                    4 to listOf("7", "DEMO-J08-3", "جندي", "اسم رباعي ثالث تجريبي", shift.name),
                    5 to listOf("", "", "جندي", "اسم رباعي رابع تجريبي", shift.name)
                ))
                check(optionalOrdinals.validNewRows.map { it.excelRowNumber } == listOf(2, 3, 4))
                check(optionalOrdinals.rejectedRows.single().excelRowNumber == 5)
                check(repo.commitExcelImport(optionalOrdinals).importedCount == 3)
                val imported = repo.listActiveEmployees("DEMO-J08-")
                check(imported.size == 3 && imported.all { it.joinedDate == day(0) })
                check(imported.all { repo.getEmployeeAttendanceInRange(it.id, day(0), day(0)).isEmpty() })

                // J13: a backdated join is an explicit data gap, including outside the ordinary window.
                val backdated = repo.addEmployee("DEMO-J13", "جندي", "اسم رباعي تاريخ تجريبي", shift.id, day(12), false)
                repo.runAutoRolloverIfNeeded()
                val gaps = repo.generateReports(listOf(backdated.id), day(13), day(0)).single()
                check(gaps.recordedDays == 0 && gaps.missingEligibleDays == 13 && gaps.outOfForceDays == 1)
                val ordinary = repo.previewPastCorrectionImpact(backdated.id, day(9), day(9), present, "DEMO J13")
                check(repo.applyPastCorrection(backdated.id, day(9), day(9), present, "DEMO J13", false, ordinary.signature) > 0)
                check(repo.getEmployeeAttendanceInRange(backdated.id, day(12), day(10)).isEmpty())
                // Exceptional correction cannot bypass membership or the closed-month rule.
                val closed = today.minusMonths(2).withDayOfMonth(1).toString()
                denied { repo.previewPastCorrectionImpact(backdated.id, closed, closed, present, "DEMO J12", true) }
                denied { repo.applyPastCorrection(backdated.id, day(10), day(10), present, "DEMO J12", true, "forged") }
                denied { repo.previewPastCorrectionImpact(backdated.id, day(10), day(10), present, "DEMO J12", false) }
                check(repo.getEmployeeAttendanceInRange(backdated.id, day(12), day(10)).isEmpty())

                // Owner-approved standalone leave/permission correction and closed-month override.
                val legacy = repo.addEmployee("DEMO-EXCEPTION", "جندي", "اسم رباعي استثنائي تجريبي", shift.id, closed, false)
                denied { repo.previewPastCorrectionImpact(legacy.id, closed, closed, present, "", true) }
                val exceptional = repo.previewPastCorrectionImpact(legacy.id, closed, closed, present, "DEMO reason", true)
                check(repo.applyPastCorrection(legacy.id, closed, closed, present, "DEMO reason", true, exceptional.signature) > 0)
                check(repo.getEmployeeAttendanceInRange(legacy.id, closed, closed).single().first.sourceType == "exceptional_correction")
                val standalone = repo.previewPastCorrectionImpact(legacy.id, day(2), day(2), leave, "DEMO standalone")
                check(repo.applyPastCorrection(legacy.id, day(2), day(2), leave, "DEMO standalone", false, standalone.signature) > 0)
                val standaloneDays = repo.getEmployeeAttendanceInRange(legacy.id, day(2), day(0)).map { it.first }
                check(standaloneDays.first().statusId == leave && standaloneDays.first().grantId == null)
                check(standaloneDays.drop(1).all { it.statusId == pending && it.pendingOriginType == "leave" })

                completedSection("reports-import-exceptions")
                // PHASE 10: real encrypted backup, preflight, forbidden role, rollback and recovery.
                val adminEmployee = repo.addEmployee("DEMO-BACKUP-ADMIN", "جندي", "تجريبي فرد إدارة مستقل", shift.id, day(0), false)
                val admin = repo.createUser("demobackupadmin", UserRole.ADMIN, "DEMO backup admin", adminEmployee.id, password, password)
                val backupSupervisor = repo.createUser("demobackupsup", UserRole.SUPERVISOR, "DEMO backup supervisor", c.id, password, password)
                val tables = listOf("employees", "employee_membership_periods", "employee_history", "employee_code_registry", "shifts", "statuses",
                    "status_definition_history", "users", "leave_permission_grants", "leave_permission_members", "grant_member_periods", "excluded_attendance", "daily_attendance", "import_runs", "import_row_results")
                val before = tables.associateWith { rows(it) }
                val priorAudit = rows("audit_logs")
                val passphrase = "DEMO-backup-${UUID.randomUUID()}"
                denied { repo.createEncryptedBackup("short") }
                val backup = repo.createEncryptedBackup(passphrase)
                val beforeVerify = rows("audit_logs")
                check(repo.verifyBackup(backup, passphrase).contains("لم تُستعد بعد"))
                check(rows("audit_logs") == beforeVerify)
                val tampered = backup.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
                check(runCatching { repo.verifyBackup(tampered, passphrase) }.isFailure)
                check(runCatching { repo.verifyBackup(backup, "DEMO-wrong-passphrase") }.isFailure)
                // Authenticated, checksum-correct but relationally invalid backup must also fail.
                // Only reuse the immutable plaintext of this exact synthetic backup for
                // fixture construction. Each mutated envelope is a fresh JSON object.
                // All real verify/restore calls and independent recovery checks remain.
                val fixturePlaintext = SecurityUtils.decryptBackup(backup, passphrase)
                val malformed = JSONObject(fixturePlaintext)
                val payload = malformed.getJSONObject("payload")
                payload.getJSONArray("daily_attendance").getJSONObject(0).put("status_id", "DEMO-missing-status")
                malformed.put("sha256", SecurityUtils.sha256Hex(payload.toString().toByteArray(Charsets.UTF_8)))
                val badRelations = SecurityUtils.encryptBackup(malformed.toString(), passphrase)
                denied { repo.verifyBackup(badRelations, passphrase) }
                denied { repo.restoreEncryptedBackup(badRelations, passphrase, password) }
                for ((table, expected) in before) check(rows(table) == expected) { "Invalid backup changed: $table" }
                check(rows("audit_logs") == beforeVerify)
                // Authenticated backup with valid reference IDs but an invalid calendar date:
                // it must fail during isolated SQLite validation, not during live replacement.
                val badDateEnvelope = JSONObject(fixturePlaintext)
                val badDatePayload = badDateEnvelope.getJSONObject("payload")
                badDatePayload.getJSONArray("daily_attendance").getJSONObject(0).put("attendance_date", "2026-02-30")
                badDateEnvelope.put("sha256", SecurityUtils.sha256Hex(badDatePayload.toString().toByteArray(Charsets.UTF_8)))
                val badDate = SecurityUtils.encryptBackup(badDateEnvelope.toString(), passphrase)
                denied { repo.verifyBackup(badDate, passphrase) }
                denied { repo.restoreEncryptedBackup(badDate, passphrase, password) }
                for ((table, expected) in before) check(rows(table) == expected)
                check(rows("audit_logs") == beforeVerify)
                completedSection("invalid-backup-fixtures")
                repo.logout()
                repo.login(admin.username, password)
                denied { repo.previewPastCorrectionImpact(legacy.id, closed, closed, present, "DEMO reason", true) }
                denied { repo.createEncryptedBackup(passphrase) }
                check(repo.verifyBackup(backup, passphrase).contains("لم تُستعد بعد"))
                denied { repo.readPreRestoreSafetyBackup() }
                denied { repo.restoreEncryptedBackup(backup, passphrase, "wrong-admin-password") }
                repo.renameShift(next.id, "DEMO admin before restore", next.name)
                check(rows("shifts") != before.getValue("shifts"))
                val originalUsers = rows("users")
                val originalMeta = rows("system_meta").filter { it.first() != "last_rollover_date" }.toSet()
                val changedEnvelope = JSONObject(fixturePlaintext)
                val changedPayload = changedEnvelope.getJSONObject("payload")
                val changedUsers = changedPayload.getJSONArray("users")
                for (i in 0 until changedUsers.length()) {
                    changedUsers.getJSONObject(i).put("password_hash", SecurityUtils.hashPassword("Other-${UUID.randomUUID()}"))
                }
                val changedMeta = changedPayload.getJSONArray("system_meta")
                for (i in 0 until changedMeta.length()) {
                    if (changedMeta.getJSONObject(i).optString("meta_key") == "local_root_setup_pending")
                        changedMeta.getJSONObject(i).put("meta_value", "1")
                }
                changedEnvelope.put("sha256", SecurityUtils.sha256Hex(changedPayload.toString().toByteArray(Charsets.UTF_8)))
                val changedAccountsBackup = SecurityUtils.encryptBackup(changedEnvelope.toString(), passphrase)
                repo.restoreEncryptedBackup(changedAccountsBackup, passphrase, password)
                denied { repo.requireActiveSession() }
                check(rows("users") == originalUsers)
                check(rows("shifts") == before.getValue("shifts"))
                check(rows("system_meta").filter { it.first() != "last_rollover_date" }.toSet() == originalMeta)
                repo.login(admin.username, password)
                repo.logout()
                denied { repo.createEncryptedBackup(passphrase) }
                denied { repo.verifyBackup(backup, passphrase) }
                denied { repo.readPreRestoreSafetyBackup() }
                denied { repo.restoreEncryptedBackup(backup, passphrase, password) }
                repo.login(backupSupervisor.username, password)
                denied { repo.previewPastCorrectionImpact(legacy.id, closed, closed, present, "DEMO reason", true) }
                denied { repo.createEncryptedBackup(passphrase) }
                denied { repo.verifyBackup(backup, passphrase) }
                denied { repo.readPreRestoreSafetyBackup() }
                denied { repo.restoreEncryptedBackup(backup, passphrase, password) }
                repo.logout()
                repo.login("superadmin", password)
                repo.renameShift(next.id, "DEMO after backup", next.name)
                val changed = rows("shifts")
                check(changed != before.getValue("shifts"))
                denied { repo.restoreEncryptedBackup(backup, passphrase, "wrong-password") }
                check(rows("shifts") == changed)
                val shortPassphrase = "old123"
                val oldWeakBackup = SecurityUtils.encryptBackup(fixturePlaintext, shortPassphrase)
                check(repo.verifyBackup(oldWeakBackup, shortPassphrase).contains("لم تُستعد بعد"))
                denied { repo.restoreEncryptedBackup(oldWeakBackup, shortPassphrase, password, "short") }
                check(rows("shifts") == changed)
                val restoreActor = repo.requireActiveSession()
                val auditImmediatelyBeforeRestore = rows("audit_logs")
                repo.restoreEncryptedBackup(oldWeakBackup, shortPassphrase, password, shortPassphrase)
                denied { repo.requireActiveSession() }
                for ((table, expected) in before) check(rows(table) == expected) { "Restore differs: $table" }
                check(rows("audit_logs").containsAll(priorAudit))
                check(rows("audit_logs").containsAll(auditImmediatelyBeforeRestore))
                check(rows("audit_logs").size == auditImmediatelyBeforeRestore.size + 1)
                denied { repo.readPreRestoreSafetyBackup() }
                repo.login("superadmin", password)
                val recoveryBytes = repo.readPreRestoreSafetyBackup()
                check(repo.verifyBackup(recoveryBytes, shortPassphrase).contains("لم تُستعد بعد"))
                val recovery = JSONObject(SecurityUtils.decryptBackup(recoveryBytes, shortPassphrase)).getJSONObject("payload")
                val recoveryShifts = recovery.getJSONArray("shifts")
                check((0 until recoveryShifts.length()).any { recoveryShifts.getJSONObject(it).optString("name") == "DEMO after backup" })
                check(recovery.getJSONArray("audit_logs").length() == auditImmediatelyBeforeRestore.size)
                val restoreAudit = repo.listAuditLogs().first { it.actionName == "استعادة نسخة احتياطية" }
                check(restoreAudit.actorUserId == restoreActor.id && restoreAudit.actorName == restoreActor.fullName)
                check(repo.getAnalytics(day(5), day(0), null, b.id).pendingDays == 3)
                val (period, detail) = repo.getEmployeePeriodDetails(b.id, day(5), day(0))
                check(period.recordedDays == detail.size && detail.count { it.second.isSmartPending } == 3)
                val filteredMonth = repo.getMonthlyRoster(YearMonth.from(today), employeeIdFilter = b.id).single()
                check(filteredMonth == repo.getMonthlyRoster(YearMonth.from(today)).single { it.employeeId == b.id })
                completedSection("authorization-restore-recovery")
                // Phase 01E: root deletion is reauthenticated and survives repeated older restores.
                val deleted = repo.listAuditLogs().first { it.actionName == "إضافة شفت" }
                val backupAudit = JSONObject(SecurityUtils.decryptBackup(backup, passphrase))
                    .getJSONObject("payload").getJSONArray("audit_logs")
                check((0 until backupAudit.length()).any { backupAudit.getJSONObject(it).getLong("id") == deleted.id })
                val beforeDelete = rows("audit_logs")
                denied { repo.deleteAuditLog(deleted.id, "wrong-password") }
                check(rows("audit_logs") == beforeDelete)
                repo.logout()
                repo.login(admin.username, password)
                denied { repo.deleteAuditLog(deleted.id, password) }
                repo.logout()
                repo.login(backupSupervisor.username, password)
                denied { repo.deleteAuditLog(deleted.id, password) }
                repo.logout()
                repo.login("superadmin", password)
                repo.deleteAuditLog(deleted.id, password)
                check(repo.listAuditLogs().none { it.id == deleted.id })
                denied { repo.deleteAuditLog(deleted.id, password) }
                check(repo.listAuditLogs().any { it.actionName == "حذف سجل عملية" && it.targetDisplay == "سجل رقم ${deleted.id}" })
                fun assertNotResurrected() {
                    check(repo.listAuditLogs(limit = 5000).none { it.copy(id = deleted.id) == deleted })
                    check(rows("system_meta").any { it.first()?.startsWith("audit_deleted_sha256:") == true })
                }
                assertNotResurrected()
                repo.logout()
                repo.login(admin.username, password)
                repo.restoreEncryptedBackup(backup, passphrase, password)
                repo.login("superadmin", password)
                assertNotResurrected()
                repo.restoreEncryptedBackup(backup, passphrase, password)
                repo.login("superadmin", password)
                assertNotResurrected()
                completedSection("audit-delete-restore")
                // T04/T22: frozen future leave evidence survives removal but does not become eligible attendance.
                val currentC = repo.listActiveEmployees().single { it.id == c.id }
                repo.removeEmployeesFromForce(listOf(c.id), mapOf(c.id to currentC.version))
                check(repo.getEmployeeAttendanceInRange(c.id, tomorrow, dayAfter).isEmpty())
                check(repo.getMonthlyRoster(YearMonth.from(today.plusDays(1)), employeeIdFilter = c.id)
                    .none { it.dayRecords.containsKey(today.plusDays(1).dayOfMonth) })
                check(db.rawQuery("SELECT COUNT(*) FROM daily_attendance WHERE employee_id=? AND attendance_date>=?", arrayOf(c.id, tomorrow)).use { it.moveToFirst(); it.getInt(0) } == 2)
                // Whole-shift selection is bound to the exact active roster at preview and commit.
                val bulkShift = repo.addShift("DEMO full shift")
                val bulkA = repo.addEmployee("DEMO-BULK-A", "جندي", "تجريبي شفت كامل ألف", bulkShift.id, day(0), false)
                val bulkB = repo.addEmployee("DEMO-BULK-B", "جندي", "تجريبي شفت كامل باء", bulkShift.id, day(0), false)
                val bulkIds = listOf(bulkA.id, bulkB.id)
                denied { repo.previewDailyApproval(listOf(bulkA.id), present, day(0), day(0), "DEMO bulk", fullShiftId = bulkShift.id) }
                val bulkPreview = repo.previewDailyApproval(bulkIds, present, day(0), day(0), "DEMO bulk", fullShiftId = bulkShift.id)
                val bulkC = repo.addEmployee("DEMO-BULK-C", "جندي", "تجريبي شفت كامل جيم", bulkShift.id, day(0), false)
                val beforeBulk = rows("daily_attendance")
                denied { repo.approveDailyStatus(bulkIds, present, day(0), day(0), "DEMO bulk", expectedPreviewSignature = bulkPreview.signature, fullShiftId = bulkShift.id) }
                check(rows("daily_attendance") == beforeBulk)
                val allBulkIds = bulkIds + bulkC.id
                val freshBulk = repo.previewDailyApproval(allBulkIds, present, day(0), day(0), "DEMO bulk", fullShiftId = bulkShift.id)
                denied { repo.approveDailyStatus(allBulkIds, present, day(0), day(0), "DEMO bulk", expectedPreviewSignature = freshBulk.signature) }
                check(repo.approveDailyStatus(allBulkIds, present, day(0), day(0), "DEMO bulk", expectedPreviewSignature = freshBulk.signature, fullShiftId = bulkShift.id) == 3)
                check(allBulkIds.all { id -> repo.getEmployeeAttendanceInRange(id, day(0), day(0)).single().first.statusId == present })
                db.rawQuery("PRAGMA foreign_key_check", null).use { check(!it.moveToFirst()) }
                completedSection("membership-bulk-integrity")
            }
        } finally {
            context.deleteDatabase(name)
            context.deleteSharedPreferences(tag)
        }
    }
}
