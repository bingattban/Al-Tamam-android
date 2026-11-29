package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase

/** Inclusive, non-overlapping service periods. Original frozen grants never acquire new beneficiaries. */
internal object MembershipV7 {
    private val schema = listOf(
        """CREATE TABLE employee_membership_periods (
            employee_id TEXT NOT NULL REFERENCES employees(id), start_date TEXT NOT NULL,
            end_date TEXT, PRIMARY KEY(employee_id,start_date),
            CHECK(date(start_date,'+0 days') IS start_date AND length(start_date)=10),
            CHECK(end_date IS NULL OR (date(end_date,'+0 days') IS end_date AND length(end_date)=10 AND end_date>=start_date)))""",
        """CREATE UNIQUE INDEX idx_membership_open ON employee_membership_periods(employee_id) WHERE end_date IS NULL""",
        """CREATE TABLE grant_member_periods (
            grant_id TEXT NOT NULL, employee_id TEXT NOT NULL, period_start TEXT NOT NULL,
            PRIMARY KEY(grant_id,employee_id),
            FOREIGN KEY(grant_id,employee_id) REFERENCES leave_permission_members(grant_id,employee_id),
            FOREIGN KEY(employee_id,period_start) REFERENCES employee_membership_periods(employee_id,start_date))""",
        """CREATE TABLE excluded_attendance (
            id TEXT PRIMARY KEY NOT NULL, employee_id TEXT NOT NULL REFERENCES employees(id),
            attendance_date TEXT NOT NULL, status_id TEXT NOT NULL REFERENCES statuses(id), source_type TEXT NOT NULL,
            grant_id TEXT REFERENCES leave_permission_grants(id), pending_origin_type TEXT, reason TEXT,
            approved_by_user_id TEXT, approved_by_name TEXT, approved_at TEXT NOT NULL, version INTEGER NOT NULL,
            CHECK(date(attendance_date,'+0 days') IS attendance_date AND length(attendance_date)=10), CHECK(version>=1))""",
        """CREATE VIEW effective_grant_members AS SELECT m.grant_id,m.employee_id,p.start_date AS period_start,p.end_date AS period_end
            FROM grant_member_periods m JOIN employee_membership_periods p
            ON p.employee_id=m.employee_id AND p.start_date=m.period_start"""
    )
    private val legacy = listOf(
        """INSERT INTO employee_membership_periods(employee_id,start_date,end_date) SELECT id,joined_date,removed_date FROM employees""",
        """INSERT INTO grant_member_periods(grant_id,employee_id,period_start) SELECT m.grant_id,m.employee_id,e.joined_date
            FROM leave_permission_members m JOIN employees e ON e.id=m.employee_id"""
    )
    private val guards = listOf(
        """CREATE TRIGGER trg_v7_period_overlap BEFORE INSERT ON employee_membership_periods
            WHEN EXISTS(SELECT 1 FROM employee_membership_periods p WHERE p.employee_id=NEW.employee_id
            AND p.start_date<=coalesce(NEW.end_date,'9999-12-31') AND coalesce(p.end_date,'9999-12-31')>=NEW.start_date)
            BEGIN SELECT RAISE(ABORT,'overlapping membership periods'); END""",
        """CREATE TRIGGER trg_v7_period_immutable BEFORE UPDATE ON employee_membership_periods
            WHEN (SELECT meta_value FROM system_meta WHERE meta_key='integrity_restore_mode') IS NOT '1'
            AND (OLD.employee_id<>NEW.employee_id OR OLD.start_date<>NEW.start_date OR OLD.end_date IS NOT NULL OR NEW.end_date IS NULL)
            BEGIN SELECT RAISE(ABORT,'membership history immutable'); END""",
        """CREATE TRIGGER trg_v7_period_delete BEFORE DELETE ON employee_membership_periods
            WHEN (SELECT meta_value FROM system_meta WHERE meta_key='integrity_restore_mode') IS NOT '1'
            BEGIN SELECT RAISE(ABORT,'membership history immutable'); END""",
        """CREATE TRIGGER trg_v7_employee_insert AFTER INSERT ON employees
            WHEN (SELECT meta_value FROM system_meta WHERE meta_key='integrity_restore_mode') IS NOT '1'
            BEGIN INSERT INTO employee_membership_periods VALUES(NEW.id,NEW.joined_date,NEW.removed_date); END""",
        """CREATE TRIGGER trg_v7_employee_close AFTER UPDATE OF is_active ON employees
            WHEN OLD.is_active=1 AND NEW.is_active=0 AND (SELECT meta_value FROM system_meta WHERE meta_key='integrity_restore_mode') IS NOT '1'
            BEGIN UPDATE employee_membership_periods SET end_date=NEW.removed_date WHERE employee_id=NEW.id AND end_date IS NULL;
            SELECT CASE WHEN changes()<>1 THEN RAISE(ABORT,'missing open membership') END; END""",
        """CREATE TRIGGER trg_v7_employee_dates BEFORE UPDATE OF joined_date,removed_date ON employees
            WHEN (SELECT meta_value FROM system_meta WHERE meta_key='integrity_restore_mode') IS NOT '1'
            AND (OLD.joined_date<>NEW.joined_date OR (OLD.is_active=NEW.is_active AND OLD.removed_date IS NOT NEW.removed_date))
            BEGIN SELECT RAISE(ABORT,'membership dates immutable'); END""",
        """CREATE TRIGGER trg_v7_employee_rejoin BEFORE UPDATE OF is_active ON employees
            WHEN OLD.is_active=0 AND NEW.is_active=1 AND (SELECT meta_value FROM system_meta WHERE meta_key='integrity_restore_mode') IS NOT '1'
            AND NOT EXISTS(SELECT 1 FROM employee_membership_periods p WHERE p.employee_id=NEW.id AND p.end_date IS NULL AND p.start_date>OLD.removed_date)
            BEGIN SELECT RAISE(ABORT,'missing new membership period'); END""",
        """CREATE TRIGGER trg_v7_member_link AFTER INSERT ON leave_permission_members
            WHEN (SELECT meta_value FROM system_meta WHERE meta_key='integrity_restore_mode') IS NOT '1'
            BEGIN INSERT INTO grant_member_periods SELECT NEW.grant_id,NEW.employee_id,p.start_date FROM employee_membership_periods p
            WHERE p.employee_id=NEW.employee_id AND p.end_date IS NULL AND p.start_date<=(SELECT start_date FROM leave_permission_grants WHERE id=NEW.grant_id);
            SELECT CASE WHEN changes()<>1 THEN RAISE(ABORT,'missing active membership for grant') END; END""",
        """CREATE TRIGGER trg_v7_grant_overlap BEFORE INSERT ON grant_member_periods
            WHEN EXISTS(SELECT 1 FROM grant_member_periods m JOIN leave_permission_grants g ON g.id=m.grant_id
            JOIN leave_permission_grants n ON n.id=NEW.grant_id WHERE m.employee_id=NEW.employee_id AND m.period_start=NEW.period_start
            AND m.grant_id<>NEW.grant_id AND g.start_date<=n.end_date AND g.end_date>=n.start_date)
            BEGIN SELECT RAISE(ABORT,'overlapping approved grant'); END""",
        """CREATE TRIGGER trg_v7_grant_dates BEFORE UPDATE OF start_date,end_date ON leave_permission_grants
            WHEN (SELECT meta_value FROM system_meta WHERE meta_key='integrity_restore_mode') IS NOT '1'
            AND EXISTS(SELECT 1 FROM grant_member_periods WHERE grant_id=OLD.id)
            AND (OLD.start_date<>NEW.start_date OR OLD.end_date<>NEW.end_date)
            BEGIN SELECT RAISE(ABORT,'linked grant dates immutable'); END""",
        """CREATE TRIGGER trg_v7_grant_link_update BEFORE UPDATE ON grant_member_periods
            WHEN (SELECT meta_value FROM system_meta WHERE meta_key='integrity_restore_mode') IS NOT '1'
            BEGIN SELECT RAISE(ABORT,'grant membership immutable'); END""",
        """CREATE TRIGGER trg_v7_grant_link_delete BEFORE DELETE ON grant_member_periods
            WHEN (SELECT meta_value FROM system_meta WHERE meta_key='integrity_restore_mode') IS NOT '1'
            BEGIN SELECT RAISE(ABORT,'grant membership immutable'); END""",
        """CREATE TRIGGER trg_v7_daily_insert BEFORE INSERT ON daily_attendance
            WHEN (SELECT meta_value FROM system_meta WHERE meta_key='integrity_restore_mode') IS NOT '1'
            AND (NOT EXISTS(SELECT 1 FROM employee_membership_periods p WHERE p.employee_id=NEW.employee_id AND p.start_date<=NEW.attendance_date AND (p.end_date IS NULL OR p.end_date>=NEW.attendance_date))
            OR (NEW.grant_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM effective_grant_members m WHERE m.grant_id=NEW.grant_id AND m.employee_id=NEW.employee_id AND m.period_start<=NEW.attendance_date AND (m.period_end IS NULL OR m.period_end>=NEW.attendance_date))))
            BEGIN SELECT RAISE(ABORT,'attendance outside membership'); END""",
        """CREATE TRIGGER trg_v7_daily_update BEFORE UPDATE ON daily_attendance
            WHEN (SELECT meta_value FROM system_meta WHERE meta_key='integrity_restore_mode') IS NOT '1'
            AND (NOT EXISTS(SELECT 1 FROM employee_membership_periods p WHERE p.employee_id=NEW.employee_id AND p.start_date<=NEW.attendance_date AND (p.end_date IS NULL OR p.end_date>=NEW.attendance_date))
            OR (NEW.grant_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM effective_grant_members m WHERE m.grant_id=NEW.grant_id AND m.employee_id=NEW.employee_id AND m.period_start<=NEW.attendance_date AND (m.period_end IS NULL OR m.period_end>=NEW.attendance_date))))
            BEGIN SELECT RAISE(ABORT,'attendance outside membership'); END""",
        """CREATE TRIGGER trg_v7_archive_update BEFORE UPDATE ON excluded_attendance
            WHEN (SELECT meta_value FROM system_meta WHERE meta_key='integrity_restore_mode') IS NOT '1'
            BEGIN SELECT RAISE(ABORT,'excluded evidence immutable'); END""",
        """CREATE TRIGGER trg_v7_archive_delete BEFORE DELETE ON excluded_attendance
            WHEN (SELECT meta_value FROM system_meta WHERE meta_key='integrity_restore_mode') IS NOT '1'
            BEGIN SELECT RAISE(ABORT,'excluded evidence immutable'); END"""
    )
    fun install(db: SQLiteDatabase) {
        schema.forEach { db.execSQL(it) }
        migrateLegacy(db)
        for (name in listOf("trg_attendance_eligible_insert", "trg_attendance_eligible_update", "trg_v6_member_overlap_insert", "trg_v6_member_overlap_update", "trg_v6_grant_overlap_update")) db.execSQL("DROP TRIGGER IF EXISTS $name")
        guards.forEach { db.execSQL(it) }
        validate(db)
    }
    fun migrateLegacy(db: SQLiteDatabase) { legacy.forEach { db.execSQL(it) } }
    fun validate(db: SQLiteDatabase) {
        val checks = listOf(
            // A restored history must start at the immutable original joining date.
            """SELECT 1 FROM employee_membership_periods p JOIN employees e ON e.id=p.employee_id
            WHERE p.start_date<e.joined_date""",
            // Validate persisted intervals as well as guarding their insertion. A privileged
            // update or an older damaged database must not bypass the inclusive boundary.
            """SELECT 1 FROM employee_membership_periods a JOIN employee_membership_periods b
            ON a.employee_id=b.employee_id AND a.start_date<b.start_date
            WHERE a.end_date IS NULL OR a.end_date>=b.start_date""",
            """SELECT 1 FROM employees e WHERE NOT EXISTS(SELECT 1 FROM employee_membership_periods p WHERE p.employee_id=e.id AND p.start_date=e.joined_date)
            OR (e.is_active=1 AND NOT EXISTS(SELECT 1 FROM employee_membership_periods p WHERE p.employee_id=e.id AND p.end_date IS NULL))
            OR (e.is_active=0 AND (EXISTS(SELECT 1 FROM employee_membership_periods p WHERE p.employee_id=e.id AND p.end_date IS NULL)
            OR e.removed_date IS NOT (SELECT max(end_date) FROM employee_membership_periods p WHERE p.employee_id=e.id)))""",
            """SELECT 1 FROM leave_permission_members m WHERE NOT EXISTS(SELECT 1 FROM grant_member_periods p WHERE p.grant_id=m.grant_id AND p.employee_id=m.employee_id)""",
            """SELECT 1 FROM daily_attendance d JOIN employees e ON e.id=d.employee_id WHERE e.is_active=1 AND NOT EXISTS(
            SELECT 1 FROM employee_membership_periods p WHERE p.employee_id=d.employee_id AND p.start_date<=d.attendance_date AND (p.end_date IS NULL OR p.end_date>=d.attendance_date))""",
            """SELECT 1 FROM daily_attendance d WHERE d.grant_id IS NOT NULL
            AND EXISTS(SELECT 1 FROM employee_membership_periods p WHERE p.employee_id=d.employee_id AND p.start_date<=d.attendance_date AND (p.end_date IS NULL OR p.end_date>=d.attendance_date))
            AND NOT EXISTS(SELECT 1 FROM effective_grant_members m WHERE m.employee_id=d.employee_id AND m.grant_id=d.grant_id AND m.period_start<=d.attendance_date AND (m.period_end IS NULL OR m.period_end>=d.attendance_date))""",
            """SELECT 1 FROM excluded_attendance a WHERE EXISTS(SELECT 1 FROM daily_attendance d WHERE d.id=a.id)
            OR NOT EXISTS(SELECT 1 FROM employee_membership_periods p WHERE p.employee_id=a.employee_id AND p.end_date IS NOT NULL AND p.end_date<a.attendance_date)
            OR (a.grant_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM leave_permission_members m JOIN leave_permission_grants g ON g.id=m.grant_id WHERE m.employee_id=a.employee_id AND m.grant_id=a.grant_id AND a.attendance_date BETWEEN g.start_date AND g.end_date))"""
        )
        for (check in checks) if (db.rawQuery(check,null).use { it.moveToFirst() }) throw IllegalStateException("فترات العضوية أو روابط الإجازة غير متسقة؛ ألغيت العملية")
    }
}
