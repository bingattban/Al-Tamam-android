package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase

/** Overlap guards apply to individual and group grants, including restoration. */
internal object ConsistencyV6 {
    fun install(db: SQLiteDatabase) {
        validateExisting(db)
        val statements = listOf(
            """CREATE INDEX IF NOT EXISTS idx_grant_members_employee ON leave_permission_members(employee_id, grant_id)""",
            """CREATE TRIGGER IF NOT EXISTS trg_v6_member_overlap_insert
                BEFORE INSERT ON leave_permission_members
                WHEN EXISTS (SELECT 1 FROM leave_permission_members m
                    JOIN leave_permission_grants g ON g.id=m.grant_id
                    JOIN leave_permission_grants incoming ON incoming.id=NEW.grant_id
                    WHERE m.employee_id=NEW.employee_id AND m.grant_id<>NEW.grant_id
                    AND g.start_date<=incoming.end_date AND g.end_date>=incoming.start_date)
                BEGIN SELECT RAISE(ABORT,'overlapping approved grant'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_v6_member_overlap_update
                BEFORE UPDATE ON leave_permission_members
                WHEN EXISTS (SELECT 1 FROM leave_permission_members m
                    JOIN leave_permission_grants g ON g.id=m.grant_id
                    JOIN leave_permission_grants incoming ON incoming.id=NEW.grant_id
                    WHERE m.employee_id=NEW.employee_id AND m.grant_id<>NEW.grant_id
                    AND NOT(m.grant_id=OLD.grant_id AND m.employee_id=OLD.employee_id)
                    AND g.start_date<=incoming.end_date AND g.end_date>=incoming.start_date)
                BEGIN SELECT RAISE(ABORT,'overlapping approved grant'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_v6_grant_overlap_update
                BEFORE UPDATE OF start_date,end_date ON leave_permission_grants
                WHEN EXISTS (SELECT 1 FROM leave_permission_members a
                    JOIN leave_permission_members b ON a.employee_id=b.employee_id AND b.grant_id<>a.grant_id
                    JOIN leave_permission_grants g ON g.id=b.grant_id
                    WHERE a.grant_id=OLD.id AND g.start_date<=NEW.end_date AND g.end_date>=NEW.start_date)
                BEGIN SELECT RAISE(ABORT,'overlapping approved grant'); END"""
        )
        statements.forEach { db.execSQL(it) }
    }

    fun validateExisting(db: SQLiteDatabase) {
        val conflict = db.rawQuery("""SELECT 1 FROM leave_permission_members a
            JOIN leave_permission_members b ON a.employee_id=b.employee_id AND a.grant_id<b.grant_id
            JOIN leave_permission_grants g ON g.id=a.grant_id
            JOIN leave_permission_grants h ON h.id=b.grant_id
            WHERE g.start_date<=h.end_date AND g.end_date>=h.start_date LIMIT 1""", null).use { it.moveToFirst() }
        if (conflict) throw IllegalStateException("توجد فترات إجازة أو إذن متداخلة؛ ألغيت الترقية أو الاستعادة دون تغيير البيانات")
    }
}
