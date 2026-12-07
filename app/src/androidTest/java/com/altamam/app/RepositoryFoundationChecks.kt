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

/** Exercises real repository calls using independent DEMO-only files and sessions.
 * Cleanup never targets the application database or default preferences.
 */
object RepositoryFoundationChecks {
    private fun denied(action: () -> Unit) {
        try { action() } catch (_: DomainException) { return }
        error("Expected repository rejection")
    }

    fun run(context: Context) {
        val tag = "DEMO-h-${UUID.randomUUID()}"
        val database = "$tag.db"
        val rootPrefs = "$tag-root"
        val supervisorPrefs = "$tag-supervisor"
        val adminPrefs = "$tag-admin"
        val password = "Demo-${UUID.randomUUID()}"
        val today = DateUtils.today()
        val lastMonth = YearMonth.from(today).minusMonths(1)
        val joined = lastMonth.atDay(1).toString()
        var retainedId = ""
        try {
            AlTamamDbHelper(context, database).use { helper ->
                val rootSession = SessionManager(context, rootPrefs)
                val root = AlTamamRepository(context, helper, rootSession)
                val admin = AlTamamRepository(context, helper, SessionManager(context, adminPrefs))
                val supervisor = AlTamamRepository(context, helper, SessionManager(context, supervisorPrefs))
                denied { root.listActiveEmployees() }
                denied { root.listUsers() }
                check(root.isLocalRootSetupPending())
                root.completeLocalRootSetup(password, password)
                denied { root.completeLocalRootSetup(password, password) }
                val firstSession = root.login("superadmin", password)
                root.logout()
                denied { root.requireActiveSession() }
                val secondSession = root.login("superadmin", password)
                check(firstSession.sessionId != secondSession.sessionId)
                denied { rootSession.withOwner(firstSession.sessionOwnerId to firstSession.authVersion) { root.logout() } }
                check(root.requireActiveSession() == secondSession)
                // UUID-bound sessions must not fall back to one clock after a partial record.
                val preferences = context.getSharedPreferences(rootPrefs, Context.MODE_PRIVATE)
                check(preferences.edit().remove("last_interaction_elapsed_ms").commit())
                denied { root.requireActiveSession() }
                denied { root.listUsers() }
                val thirdSession = root.login("superadmin", password)
                val reopened = AlTamamRepository(context, helper, SessionManager(context, rootPrefs))
                check(reopened.requireActiveSession() == thirdSession)
                val rootAccount = root.listUsers().single { it.role == UserRole.SUPER_ADMIN }
                denied { root.deleteUser(rootAccount.id, rootAccount) }
                val first = root.addShift("DEMO أول")
                val second = root.addShift("DEMO ثان")
                val employee = root.addEmployee("DEMO-H100", "جندي", "تجريبي اسم رباعي أول", first.id, joined, false)
                retainedId = employee.id
                denied { root.addEmployee("DEMO-H101", "جندي", employee.fullName, first.id, joined, false) }
                root.addEmployee("DEMO-H101", "جندي", employee.fullName, first.id, joined, true)
                val moved = root.updateEmployee(employee.id, employee.version, "DEMO-H102", "رقيب", "تجريبي اسم رباعي معدل", second.id, today.toString(), false)
                denied { root.updateEmployee(employee.id, employee.version, employee.employeeCode, employee.rank, employee.fullName, first.id, today.toString(), false) }
                denied { root.addEmployee("DEMO-H100", "جندي", "تجريبي اسم رباعي آخر", first.id, joined, false) }
                root.renameShift(second.id, "DEMO ثان معدل", second.name)
                val current = root.listActiveEmployees().single { it.id == moved.id }
                check(current.version > moved.version && current.shiftName == "DEMO ثان معدل")
                val historical = root.getMonthlyRoster(lastMonth, first.id).single { it.employeeId == employee.id }
                check(historical.employeeCode == employee.employeeCode && historical.rank == employee.rank && historical.shiftId == first.id && historical.shiftName == first.name)
                val fixed = root.listStatuses().first { it.isSystem }
                denied { root.updateCustomStatus(fixed.id, "DEMO", "X", "#123456", fixed) }
                val custom = root.addCustomStatus("DEMO حالة", "X", "#123456")
                root.updateCustomStatus(custom.id, "DEMO حالة معدلة", "Y", "#654321", custom)
                check(root.getStatusDefinitionHistory(custom.id).map { it.symbol }.containsAll(listOf("X", "Y")))
                val adminEmployee = root.addEmployee("DEMO-H-ADMIN", "جندي", "تجريبي فرد إدارة مستقل", first.id, joined, false)
                denied { root.createUser("demounlinked", UserRole.ADMIN, "DEMO unlinked", null, password, password) }
                val adminUser = root.createUser("demoadminh", UserRole.ADMIN, "DEMO admin", adminEmployee.id, password, password)
                val otherAdmin = root.createUser("demoadminother", UserRole.ADMIN, "DEMO other", adminEmployee.id, password, password)
                val sup = root.createUser("demosuph", UserRole.SUPERVISOR, "DEMO supervisor", employee.id, password, password)
                admin.login(adminUser.username, password)
                val createdByAdmin = admin.createUser("demoadminnew", UserRole.ADMIN, "DEMO created admin", adminEmployee.id, password, password)
                check(createdByAdmin.role == UserRole.ADMIN)
                denied { admin.deleteUser(otherAdmin.id, otherAdmin) }
                denied { admin.resetUserPassword(otherAdmin.id, password, password, otherAdmin) }
                denied { admin.createUser("demoroot", UserRole.SUPER_ADMIN, "DEMO forbidden", null, password, password) }
                supervisor.login(sup.username, password)
                denied { supervisor.updateUser(otherAdmin.id, "DEMO forbidden", null, otherAdmin) }
                denied { supervisor.setUserActive(otherAdmin.id, false, otherAdmin) }
                denied { supervisor.resetUserPassword(otherAdmin.id, password, password, otherAdmin) }
                denied { supervisor.deleteUser(otherAdmin.id, otherAdmin) }
                check(root.listUsers().single { it.id == otherAdmin.id } == otherAdmin)
                denied { supervisor.listUsers() }
                denied { supervisor.createUser("demoextra", UserRole.ADMIN, "DEMO forbidden", null, password, password) }
                check(root.removeEmployeesFromForce(listOf(current.id), mapOf(current.id to current.version)) == (1 to 1))
                denied { supervisor.requireActiveSession() }
                denied { supervisor.listActiveEmployees() }
                denied { supervisor.login(sup.username, password) }
                denied { supervisor.listUsers() }
                denied { supervisor.updateUser(otherAdmin.id, "DEMO forbidden", null, otherAdmin) }
                denied { supervisor.setUserActive(otherAdmin.id, false, otherAdmin) }
                denied { supervisor.resetUserPassword(otherAdmin.id, password, password, otherAdmin) }
                denied { supervisor.deleteUser(otherAdmin.id, otherAdmin) }
                check(root.getEmployeeProfile(current.id).history.any { it.employeeCode == employee.employeeCode })
                check(root.listUsers().single { it.id == sup.id }.isActive.not())
                val rotated = "Demo-${UUID.randomUUID()}"
                admin.changeOwnPassword(password, rotated, rotated)
                denied { admin.requireActiveSession() }
                denied { admin.login(adminUser.username, password) }
                check(admin.login(adminUser.username, rotated).id == adminUser.id)
            }
            AlTamamDbHelper(context, database).use { helper ->
                val root = AlTamamRepository(context, helper, SessionManager(context, rootPrefs))
                root.login("superadmin", password)
                val profile = root.getEmployeeProfile(retainedId)
                check(!profile.employee.isActive && profile.history.any { it.employeeCode == "DEMO-H100" })
                helper.readableDatabase.rawQuery("PRAGMA foreign_key_check", null).use { check(!it.moveToFirst()) }
            }
        } finally {
            context.deleteDatabase(database)
            for (name in listOf(rootPrefs, supervisorPrefs, adminPrefs)) context.deleteSharedPreferences(name)
        }
    }
}
