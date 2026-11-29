package com.altamam.app

import android.content.Context
import com.altamam.app.data.AlTamamRepository
import com.altamam.app.data.local.AlTamamDbHelper
import com.altamam.app.model.DomainException
import com.altamam.app.security.SessionManager
import com.altamam.app.util.DateUtils
import java.time.YearMonth
import java.util.UUID

/** T03/T04/T08/T09/T10/T11/T12/T13/T14/T15. All fixtures are synthetic and isolated. */
object MandatoryAttendanceChecks {
    fun run(context: Context) {
        val tag = "DEMO-I-${UUID.randomUUID()}"
        val name = "$tag.db"
        val password = "Demo-${UUID.randomUUID()}"
        val today = DateUtils.today()
        fun day(ago: Long) = today.minusDays(ago).toString()
        val present = AlTamamDbHelper.STATUS_PRESENT_ID
        val absent = AlTamamDbHelper.STATUS_ABSENT_ID
        val permission = AlTamamDbHelper.STATUS_PERMISSION_ID
        val pending = AlTamamDbHelper.STATUS_PENDING_ID
        var persistentId = ""
        try {
            AlTamamDbHelper(context, name).use { helper ->
                val repo = AlTamamRepository(context, helper, SessionManager(context, tag))
                repo.completeLocalRootSetup(password, password)
                repo.login("superadmin", password)
                val db = helper.writableDatabase
                val shift = repo.addShift("DEMO I")
                fun emp(code: String, suffix: String, joined: String = day(8)) =
                    repo.addEmployee("DEMO-I-$code", "جندي", "تجريبي اسم رباعي $suffix", shift.id, joined, false)
                fun fixture(id: String, date: String, status: String) {
                    db.execSQL("INSERT INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,approved_at) VALUES(?,?,?,?,?,?)",
                        arrayOf(UUID.randomUUID().toString(), id, date, status, "manual", DateUtils.nowEventTimestamp()))
                }
                fun mark(date: String) = db.execSQL("UPDATE system_meta SET meta_value=? WHERE meta_key='last_rollover_date'", arrayOf(date))
                fun scalar(sql: String): String = db.rawQuery(sql, null).use { c -> check(c.moveToFirst()); c.getString(0) }
                fun approve(id: String, status: String, first: String, last: String) {
                    val p = repo.previewDailyApproval(listOf(id), status, first, last, "DEMO I")
                    check(repo.approveDailyStatus(listOf(id), status, first, last, "DEMO I", expectedPreviewSignature = p.signature) > 0)
                }
                fun reject(action: () -> Unit) {
                    try { action() } catch (_: DomainException) { return }; error("Expected denial")
                }
                val streak = emp("STREAK", "متصل")
                persistentId = streak.id
                val ordinaryAbsent = emp("ABSENT", "غائب")
                val customMember = emp("CUSTOM", "خاص")
                val permissionMember = emp("PERMISSION", "مأذون")
                val correctionMember = emp("CORRECT", "استدراك")
                emp("NEW", "جديد", day(0))
                val custom = repo.addCustomStatus("DEMO I حالة", "I", "#224466")
                // Explicit historical fixture: old definition and record predate today's edit.
                db.execSQL("INSERT INTO status_definition_history(id,status_id,effective_date,name,symbol,color_hex,text_color_hex,created_at) VALUES(?,?,?,?,?,?,?,?)",
                    arrayOf(UUID.randomUUID().toString(), custom.id, day(8), custom.name, custom.symbol, custom.colorHex, custom.textColorHex, DateUtils.nowEventTimestamp()))
                fixture(customMember.id, day(5), custom.id)
                repo.updateCustomStatus(custom.id, "DEMO I حالة جديدة", "J", "#446688", custom)
                val changed = repo.listStatuses().single { it.id == custom.id }
                repo.archiveOrDeleteCustomStatus(custom.id, changed)
                check(repo.getEmployeeAttendanceInRange(customMember.id, day(5), day(5)).single().second.symbol == "I") // T08
                check(repo.listStatuses(includeArchived = true).single { it.id == custom.id }.isArchived)
                fixture(streak.id, day(5), present)
                fixture(streak.id, day(1), absent)
                fixture(streak.id, day(0), present)
                fixture(ordinaryAbsent.id, day(5), absent)
                approve(permissionMember.id, permission, day(5), day(3))
                approve(correctionMember.id, permission, day(5), day(3))
                mark(day(5))
                val auditBefore = scalar("SELECT count(*) FROM audit_logs")
                val rowCountBefore = scalar("SELECT count(*) FROM daily_attendance")
                // Inject a failed insert after some earlier work inside the rollover transaction.
                // RAISE(IGNORE) specifically exercises the previously silent failed-insert path.
                db.execSQL("CREATE TRIGGER demo_i_interrupt BEFORE INSERT ON daily_attendance WHEN NEW.employee_id='${streak.id}' AND NEW.attendance_date='${day(2)}' BEGIN SELECT RAISE(IGNORE); END")
                try { reject { repo.runAutoRolloverIfNeeded() } } finally { db.execSQL("DROP TRIGGER demo_i_interrupt") }
                check(scalar("SELECT count(*) FROM daily_attendance") == rowCountBefore)
                check(scalar("SELECT count(*) FROM audit_logs") == auditBefore)
                check(scalar("SELECT meta_value FROM system_meta WHERE meta_key='last_rollover_date'") == day(5))
            }
            // Real SQLiteOpenHelper close/reopen, then catch-up. Not an Android force-stop.
            AlTamamDbHelper(context, name).use { helper ->
                val repo = AlTamamRepository(context, helper, SessionManager(context, tag))
                repo.login("superadmin", password)
                check(repo.runAutoRolloverIfNeeded() > 0)
                check(repo.runAutoRolloverIfNeeded() == 0)
                fun employee(code: String) = repo.listActiveEmployees("DEMO-I-$code").single { it.employeeCode == "DEMO-I-$code" }
                fun logs(id: String) = repo.getEmployeeAttendanceInRange(id, day(8), day(0))
                fun home(id: String, date: String) = repo.getHomeData(date).second.single { it.employee.id == id }
                val streak = employee("STREAK")
                check(streak.id == persistentId)
                check(home(streak.id, day(2)).streak?.daysCount == 4)
                check(home(streak.id, day(0)).streak?.daysCount == 1) // T10
                check(logs(streak.id).size == 6)
                check(logs(employee("ABSENT").id).size == 6 && logs(employee("ABSENT").id).all { it.first.statusId == absent })
                check(logs(employee("CUSTOM").id).size == 6 && logs(employee("CUSTOM").id).map { it.first.statusId }.distinct().size == 1) // T14
                val newMember = employee("NEW")
                check(repo.generateReports(listOf(newMember.id), day(5), day(0)).single().let { it.recordedDays == 0 && it.outOfForceDays == 5 && it.missingEligibleDays == 1 }) // T03
                val member = employee("PERMISSION")
                val permissionLogs = logs(member.id)
                check(permissionLogs.size == 6 && permissionLogs.take(3).all { it.first.statusId == permission })
                check(permissionLogs.drop(3).all { it.first.statusId == pending && it.first.pendingOriginType == "permission" }) // T11
                check(home(member.id, day(0)).status?.id == pending && home(member.id, day(0)).streak?.daysCount == 3)
                for ((record, _) in permissionLogs.drop(3)) {
                    val date = DateUtils.parseDate(record.attendanceDate)
                    val monthly = repo.getMonthlyRoster(YearMonth.from(date)).single { it.employeeId == member.id }
                    check(monthly.dayStatuses[date.dayOfMonth]?.id == pending)
                }
                check(repo.getAnalytics(day(5), day(0), null, member.id).pendingDays == 3)
                check(repo.generateReports(listOf(member.id), day(5), day(0)).single().buckets.single { it.status.id == pending }.totalDays == 3) // T12
                val corrected = employee("CORRECT")
                val proposal = repo.previewDailyApproval(listOf(corrected.id), absent, day(0), day(0), "DEMO later")
                repo.approveDailyStatus(listOf(corrected.id), absent, day(0), day(0), "DEMO later", expectedPreviewSignature = proposal.signature)
                val later = logs(corrected.id).last().first
                val fix = repo.previewPastCorrectionImpact(corrected.id, day(2), day(2), present, "DEMO fix")
                check(fix.protectedNextDate == day(0))
                repo.applyPastCorrection(corrected.id, day(2), day(2), present, "DEMO fix", false, fix.signature)
                val result = logs(corrected.id).map { it.first }
                check(result.takeLast(3).map { it.statusId } == listOf(present, present, absent))
                check(result.last() == later) // T13 explicit later approval untouched
                val before = logs(streak.id)
                val oldMonth = YearMonth.from(today.minusDays(5))
                val oldSheet = repo.getMonthlyRoster(oldMonth).single { it.employeeId == streak.id }.dayRecords
                repo.removeEmployeesFromForce(listOf(streak.id), mapOf(streak.id to streak.version))
                check(logs(streak.id) == before)
                check(repo.getMonthlyRoster(oldMonth).single { it.employeeId == streak.id }.dayRecords == oldSheet) // T04
                helper.readableDatabase.rawQuery("PRAGMA foreign_key_check", null).use { check(!it.moveToFirst()) }
            }
        } finally {
            context.deleteDatabase(name)
            context.deleteSharedPreferences(tag)
        }
    }
}
