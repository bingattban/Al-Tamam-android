package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase
import com.altamam.app.model.UserAccount
import com.altamam.app.util.DateUtils

/** Internal account reads; the caller owns session checks, transactions and password verification. */
internal fun isSupervisorOnLeave(db: SQLiteDatabase, employeeId: String, date: String): Boolean = db.rawQuery(
    """SELECT 1 FROM effective_grant_members m JOIN leave_permission_grants g ON g.id=m.grant_id
       WHERE m.employee_id=? AND g.grant_type='leave' AND g.is_frozen=1
         AND g.start_date<=? AND g.end_date>=? AND m.period_start<=?
         AND (m.period_end IS NULL OR m.period_end>=?) LIMIT 1""".trimIndent(),
    arrayOf(employeeId, date, date, date, date)
).use { it.moveToFirst() }

internal fun isTransactionActorAuthorized(db: SQLiteDatabase, actor: UserAccount): Boolean {
    if (!actor.isActive || !actor.hasValidRoleShape()) return false
    if (actor.role != com.altamam.app.model.UserRole.SUPER_ADMIN &&
        (actor.linkedEmployeeId.isNullOrBlank() || isSupervisorOnLeave(db, actor.linkedEmployeeId.orEmpty(), DateUtils.todayStr()))) return false
    return db.rawQuery(
        """SELECT 1 FROM users u LEFT JOIN employees e ON e.id=u.linked_employee_id
           WHERE u.id=? AND u.is_active=1 AND u.auth_version=? AND u.role=? AND
           (u.role='super_admin' OR e.is_active=1) AND
           ((u.role='super_admin' AND u.is_protected_root=1 AND u.linked_employee_id IS NULL) OR
            (u.role IN ('admin','supervisor') AND u.is_protected_root=0))""".trimIndent(),
        arrayOf(actor.id, actor.authVersion.toString(), actor.role.dbValue)
    ).use { it.moveToFirst() }
}

internal fun readAccountsInRoleOrder(db: SQLiteDatabase): List<UserAccount> {
    val list = mutableListOf<UserAccount>()
    db.rawQuery("SELECT * FROM users ORDER BY CASE role WHEN 'super_admin' THEN 1 WHEN 'admin' THEN 2 ELSE 3 END, username ASC", null).use { c ->
        while (c.moveToNext()) list.add(cursorToUser(c))
    }
    return list
}
