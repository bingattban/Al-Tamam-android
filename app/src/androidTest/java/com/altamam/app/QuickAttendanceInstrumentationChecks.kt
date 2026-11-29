package com.altamam.app

import android.content.Context
import com.altamam.app.data.AlTamamRepository
import com.altamam.app.data.local.AlTamamDbHelper
import com.altamam.app.model.*
import com.altamam.app.security.SessionManager
import com.altamam.app.util.DateUtils
import java.util.UUID

object QuickAttendanceInstrumentationChecks {
    fun run(context: Context) {
        val tag = "DEMO-quick-${UUID.randomUUID()}"
        val name = "$tag.db"
        val password = "Demo-${UUID.randomUUID()}"
        val today = DateUtils.todayStr()
        try {
            AlTamamDbHelper(context,name).use { helper ->
                val repo = AlTamamRepository(context,helper,SessionManager(context,tag))
                repo.completeLocalRootSetup(password,password)
                repo.login("superadmin",password)
                val shift = repo.addShift("DEMO quick")
                val a = repo.addEmployee("DEMO-Q-A","جندي","إياد مرزوق سالم التجريبي",shift.id,today,false)
                val b = repo.addEmployee("DEMO-Q-B","جندي","إياد أحمد عوض التجريبي",shift.id,today,false)
                val c = repo.addEmployee("DEMO-Q-C","جندي","خالد محمد سالم الاختباري",shift.id,today,false)
                val raw = "التاريخ: $today\nغياب 1\n1-اياد التجريبي\nموجود 1\n1-خالد الاختباري"
                val initial = repo.previewQuickAttendance(QuickAttendanceInput(raw))
                check(initial.rows.first().candidates.map { it.id }.toSet() == setOf(a.id,b.id))
                check(!initial.canCommit)
                val selected = QuickAttendanceInput(raw, mapOf(initial.rows.first().entry.line to a.id))
                val preview = repo.previewQuickAttendance(selected)
                check(preview.canCommit && preview.ready.size == 2)
                // Force a failure on the second write, then verify the earlier write was rolled back.
                val db = helper.writableDatabase
                db.execSQL("CREATE TRIGGER demo_quick_abort BEFORE INSERT ON daily_attendance WHEN NEW.employee_id='${c.id}' BEGIN SELECT RAISE(ABORT,'DEMO rollback'); END")
                check(runCatching { repo.commitQuickAttendance(preview) }.isFailure)
                db.execSQL("DROP TRIGGER demo_quick_abort")
                check(repo.getEmployeeAttendanceInRange(a.id,today,today).isEmpty())
                check(repo.getEmployeeAttendanceInRange(c.id,today,today).isEmpty())
                check(repo.commitQuickAttendance(preview) == 2)
                check(repo.getEmployeeAttendanceInRange(a.id,today,today).single().second.id == AlTamamDbHelper.STATUS_ABSENT_ID)
                check(repo.getEmployeeAttendanceInRange(c.id,today,today).single().second.id == AlTamamDbHelper.STATUS_PRESENT_ID)
                check(repo.getEmployeeAttendanceInRange(b.id,today,today).isEmpty())
                check(runCatching { repo.commitQuickAttendance(preview) }.isFailure)
                val duplicates = repo.previewQuickAttendance(QuickAttendanceInput("التاريخ: $today\nغياب 1\n1-خالد الاختباري\nموجود 1\n1-خالد الاختباري"))
                check(!duplicates.canCommit && duplicates.rows.all { it.issue != null })
                val grantText = "التاريخ: $today\nالإذن: 1\n1-اياد أحمد التجريبي"
                val incomplete = repo.previewQuickAttendance(QuickAttendanceInput(grantText))
                check(!incomplete.canCommit && incomplete.rows.single().grantRequired)
                val full = repo.previewQuickAttendance(QuickAttendanceInput(grantText, grants=mapOf(incomplete.rows.single().entry.line to QuickGrantInput(today,"DEMO explicit full day"))))
                check(full.canCommit && repo.commitQuickAttendance(full) == 1)
                val again = repo.previewQuickAttendance(QuickAttendanceInput(grantText))
                check(again.rows.single().alreadyApproved && !again.canCommit)
                val old = repo.previewQuickAttendance(QuickAttendanceInput("التاريخ: ${DateUtils.today().minusDays(10)}\nغياب 1\n1-خالد الاختباري"))
                check(!old.canCommit)
                repo.logout()
                check(runCatching { repo.previewQuickAttendance(selected) }.isFailure)
            }
        } finally { context.deleteDatabase(name); context.deleteSharedPreferences(tag) }
    }
}
