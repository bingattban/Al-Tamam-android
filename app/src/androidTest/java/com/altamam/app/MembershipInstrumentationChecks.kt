package com.altamam.app

import android.content.Context
import com.altamam.app.data.AlTamamRepository
import com.altamam.app.data.local.AlTamamDbHelper
import com.altamam.app.model.DomainException
import com.altamam.app.model.UserRole
import com.altamam.app.security.SessionManager
import com.altamam.app.util.DateUtils
import java.time.YearMonth
import java.util.UUID

/** J07: disposable, isolated repository and backup round trip on the real Android SQLite engine. */
object MembershipInstrumentationChecks {
    private fun denied(action: () -> Unit) {
        try { action() } catch (_: DomainException) { return }
        error("Expected J07 rejection")
    }
    fun run(context: Context) {
        val tag = "DEMO-J07-${UUID.randomUUID()}"
        val name = "$tag.db"
        val password = "Demo-${UUID.randomUUID()}"
        val today = DateUtils.today()
        fun day(ago: Long) = today.minusDays(ago).toString()
        val leave = AlTamamDbHelper.STATUS_LEAVE_ID
        val present = AlTamamDbHelper.STATUS_PRESENT_ID
        try {
            AlTamamDbHelper(context,name).use { helper ->
                val repo = AlTamamRepository(context,helper,SessionManager(context,tag))
                repo.completeLocalRootSetup(password,password)
                repo.login("superadmin",password)
                val shift = repo.addShift("DEMO J07")
                val employee = repo.addEmployee("DEMO-J07-A","جندي","تجريبي اسم رباعي ألف",shift.id,day(8),false)
                val supervisor = repo.createUser("demojseven",UserRole.SUPERVISOR,"DEMO linked supervisor",employee.id,password,password)
                val grant = repo.previewDailyApproval(listOf(employee.id),leave,day(6),day(-2),"DEMO prior period",shift.id)
                check(repo.approveDailyStatus(listOf(employee.id),leave,day(6),day(-2),"DEMO prior period",shift.id,listOf(employee.id),grant.signature)==9)
                val oldGrant = repo.getEmployeeAttendanceInRange(employee.id,day(6),day(-2)).first().first.grantId!!
                // Simulate a historical removal on an isolated fixture, with the production SQLite triggers enabled.
                val db=helper.writableDatabase
                // The actual restore validator must reject a disjoint period before joining.
                // The fixture transaction is never committed, even if a regression is found.
                db.beginTransaction()
                try {
                    helper.preparePrivilegedRestore(db)
                    db.execSQL("INSERT INTO employee_membership_periods(employee_id,start_date,end_date) VALUES(?,?,?)",
                        arrayOf(employee.id,day(9),day(9)))
                    val failure = runCatching { helper.finishPrivilegedRestore(db) }.exceptionOrNull()
                    check(failure is IllegalStateException && failure.message?.contains("فترات العضوية") == true)
                } finally { db.endTransaction() }
                check(db.rawQuery("SELECT count(*) FROM employee_membership_periods WHERE employee_id=?",arrayOf(employee.id)).use {
                    check(it.moveToFirst()); it.getInt(0) == 1
                })
                check(db.rawQuery("SELECT 1 FROM system_meta WHERE meta_key='integrity_restore_mode'",null).use { !it.moveToFirst() })
                db.execSQL("UPDATE employees SET is_active=0,removed_date=?,version=version+1 WHERE id=?",arrayOf(day(4),employee.id))
                val removed=repo.listRemovedEmployees().single { it.id==employee.id }
                check(!repo.listUsers().single { it.id==supervisor.id }.isActive)
                denied { repo.rejoinEmployee(employee.id,employee.version) }
                val returned=repo.rejoinEmployee(employee.id,removed.version)
                check(returned.id==employee.id && returned.employeeCode==employee.employeeCode && returned.isActive)
                check(!repo.listUsers().single { it.id==supervisor.id }.isActive)
                check(repo.getEmployeeProfile(employee.id).membershipPeriods.map { it.startDate to it.endDate }==listOf(day(8) to day(4),day(0) to null))
                check(repo.getEmployeeProfile(employee.id).currentStatus==null)
                repo.runAutoRolloverIfNeeded()
                check(repo.getEmployeeProfile(employee.id).currentStatus==null)
                val report=repo.generateReports(listOf(employee.id),day(6),day(0)).single()
                check(report.recordedDays==3 && report.outOfForceDays==3 && report.missingEligibleDays==1)
                check(report.buckets.single { it.status.id==leave }.groupLeaveDaysCount==3)
                val analytics=repo.getAnalytics(day(6),day(0),null,employee.id)
                check(analytics.totalRecordedDays==3 && analytics.missingEligibleDays==1)
                val month=repo.getMonthlyRoster(YearMonth.from(today),employeeIdFilter=employee.id).single()
                check(month.dayStatuses[today.dayOfMonth]==null && today.dayOfMonth in month.missingEligibleDays)
                fun count(sql:String,args:Array<String>):Int=db.rawQuery(sql,args).use { c->check(c.moveToFirst());c.getInt(0) }
                check(count("SELECT count(*) FROM excluded_attendance WHERE employee_id=? AND grant_id=?",arrayOf(employee.id,oldGrant))==6)
                check(count("SELECT count(*) FROM leave_permission_members WHERE employee_id=? AND grant_id=?",arrayOf(employee.id,oldGrant))==1)
                val next=repo.previewDailyApproval(listOf(employee.id),present,day(0),day(0),"DEMO return")
                check(next.conflicts.isEmpty())
                check(repo.approveDailyStatus(listOf(employee.id),present,day(0),day(0),"DEMO return",expectedPreviewSignature=next.signature)==1)
                check(repo.getEmployeeProfile(employee.id).currentStreak?.daysCount==1)
                val passphrase="DEMO-J07-backup-${UUID.randomUUID()}"
                BackupApprovalIsolationChecks.run(context,passphrase,
                    create = { repo.createEncryptedBackup(passphrase) },
                    verify = { backup -> check(repo.verifyBackup(backup,passphrase).contains("لم تُستعد بعد")) },
                    restore = { backup -> repo.restoreEncryptedBackup(backup,passphrase,password) })
                repo.login("superadmin",password)
                check(repo.getEmployeeProfile(employee.id).membershipPeriods.size==2)
                check(count("SELECT count(*) FROM excluded_attendance WHERE employee_id=?",arrayOf(employee.id))==6)
                check(!repo.listUsers().single { it.id==supervisor.id }.isActive)
                repo.removeEmployeesFromForce(listOf(employee.id),mapOf(employee.id to repo.listActiveEmployees().single { it.id==employee.id }.version))
                val again=repo.listRemovedEmployees().single { it.id==employee.id }
                denied { repo.rejoinEmployee(employee.id,again.version) }
                check(repo.getEmployeeProfile(employee.id).membershipPeriods.last().endDate==day(0))
            }
        } finally { context.deleteDatabase(name); context.deleteSharedPreferences(tag) }
    }
}
