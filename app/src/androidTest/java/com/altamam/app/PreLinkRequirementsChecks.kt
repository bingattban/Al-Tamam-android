package com.altamam.app

import android.content.Context
import com.altamam.app.data.AlTamamRepository
import com.altamam.app.data.local.AlTamamDbHelper
import com.altamam.app.model.DomainException
import com.altamam.app.model.UserRole
import com.altamam.app.security.SessionManager
import com.altamam.app.util.DateUtils
import java.util.UUID

/** Disposable real Android SQLite test for leave/session and reminder RBAC. */
object PreLinkRequirementsChecks {
    private fun denied(action: () -> Unit) {
        try { action() } catch (_: DomainException) { return }
        error("Expected rejection")
    }
    fun run(context: Context) {
        val tag = "DEMO-prelink-${UUID.randomUUID()}"
        val name = "$tag.db"
        val password = "Demo-${UUID.randomUUID()}"
        val day = DateUtils.todayStr()
        try {
            AlTamamDbHelper(context, name).use { helper ->
                val root = AlTamamRepository(context, helper, SessionManager(context, "$tag-root"))
                val admin = AlTamamRepository(context, helper, SessionManager(context, "$tag-admin"))
                val supervisor = AlTamamRepository(context, helper, SessionManager(context, "$tag-supervisor"))
                root.completeLocalRootSetup(password,password)
                root.login("superadmin",password)
                val shift = root.addShift("DEMO prelink")
                val linked = root.addEmployee("DEMO-PL1","جندي","تجريبي اسم رباعي أول",shift.id,day,false)
                val other = root.addEmployee("DEMO-PL2","جندي","تجريبي اسم رباعي ثان",shift.id,day,false)
                val adminEmployee = root.addEmployee("DEMO-PL3","جندي","تجريبي اسم رباعي ثالث",shift.id,day,false)
                val a = root.createUser("demoprelinkadmin",UserRole.ADMIN,"DEMO admin",adminEmployee.id,password,password)
                check(a.linkedEmployeeId == adminEmployee.id)
                val s = root.createUser("demoprelinksup",UserRole.SUPERVISOR,"DEMO supervisor",linked.id,password,password)
                admin.login(a.username,password)
                supervisor.login(s.username,password)
                root.addReminderNote("DEMO root note","DEMO root message", intervalMinutes = 15)
                admin.addReminderNote("DEMO admin note","DEMO admin message")
                denied { supervisor.addReminderNote("DEMO forbidden","DEMO forbidden") }
                denied { supervisor.listReminderNotes() }
                check(supervisor.getSmartNotifications().none { it.isReminderNote })
                val popup = supervisor.nextReminderPopup() ?: error("Missing popup")
                denied { supervisor.changeReminderNoteState(popup.id, false) }
                check(supervisor.acknowledgeReminderPopup(popup.id, popup.reminderShownCount))
                check(!supervisor.acknowledgeReminderPopup(popup.id, popup.reminderShownCount))
                check(admin.nextReminderPopup() != null)
                val secondPopup = supervisor.nextReminderPopup() ?: error("Missing second popup")
                root.changeReminderNoteState(secondPopup.id, false)
                check(supervisor.nextReminderPopup() == null)
                check(!supervisor.acknowledgeReminderPopup(secondPopup.id, secondPopup.reminderShownCount))
                root.changeReminderNoteState(secondPopup.id, true)
                check(root.listReminderNotes().size == 1)
                check(root.listReminderNotes().single().reminderIntervalMinutes in setOf(5, 15))
                val tomorrow = DateUtils.today().plusDays(1).toString()
                denied { admin.addReminderNote("DEMO invalid interval", "DEMO invalid", intervalMinutes = 10) }
                admin.addReminderNote("DEMO scheduled", "DEMO scheduled message", tomorrow, "14:30", 3, 45)
                val future = root.listReminderNotes().single { it.title == "DEMO scheduled" }
                check(future.reminderIntervalMinutes == 45 && future.reminderRepeatCount == 3 && future.reminderTime == "14:30")
                check(supervisor.nextReminderPopup() == null)
                root.changeReminderNoteState(future.id, false)
                check(admin.listReminderNotes().single { it.id == future.id }.reminderStopped)
                admin.changeReminderNoteState(future.id, true)
                check(root.listReminderNotes().none { it.id == future.id })
                val leave = AlTamamDbHelper.STATUS_LEAVE_ID
                val present = AlTamamDbHelper.STATUS_PRESENT_ID
                val first = admin.previewDailyApproval(listOf(other.id),leave,day,day,"DEMO approved")
                admin.approveDailyStatus(listOf(other.id),leave,day,day,"DEMO approved",expectedPreviewSignature=first.signature)
                denied { supervisor.previewPastCorrectionImpact(other.id,day,day,present,"DEMO forbidden") }
                val second = root.previewDailyApproval(listOf(linked.id),leave,day,day,"DEMO supervisor leave")
                root.approveDailyStatus(listOf(linked.id),leave,day,day,"DEMO supervisor leave",expectedPreviewSignature=second.signature)
                denied { supervisor.requireActiveSession() }
                denied { supervisor.login(s.username,password) }
                check(admin.requireActiveSession().id == a.id)
                val adminLeave = root.previewDailyApproval(listOf(adminEmployee.id),leave,day,day,"DEMO admin leave")
                root.approveDailyStatus(listOf(adminEmployee.id),leave,day,day,"DEMO admin leave",expectedPreviewSignature=adminLeave.signature)
                denied { admin.requireActiveSession() }
                denied { admin.login(a.username,password) }
                check(root.requireActiveSession().role == UserRole.SUPER_ADMIN)
            }
        } finally {
            context.deleteDatabase(name)
            listOf("root","admin","supervisor").forEach { context.deleteSharedPreferences("$tag-$it") }
        }
    }
}
