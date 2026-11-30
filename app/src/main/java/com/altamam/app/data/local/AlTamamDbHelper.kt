package com.altamam.app.data.local

import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteOpenHelper
import com.altamam.app.security.SecurityUtils
import com.altamam.app.util.DateUtils
import java.util.UUID

class AlTamamDbHelper(private val context: Context, databaseName: String = DB_NAME) : SQLiteOpenHelper(context, databaseName, null, DB_VERSION, PreserveCorruptDatabase) {

    init {
        // Configure WAL through the helper before opening the connection pool.
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.execSQL("PRAGMA recursive_triggers = ON")
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (!db.isReadOnly) {
            db.beginTransaction()
            try {
                PerformanceIndexesV7.install(db)
                ReminderStorageV8.installDeliveryLimitGuard(db)
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        createSchema(db)
        FoundationV5.install(db)
        seedInitialData(db)
        db.execSQL("UPDATE leave_permission_grants SET is_frozen = 1")
        installDomainIntegrity(db)
        installAuthenticationIntegrity(db)
        reconcileAdministrativeNumbers(db)
        FoundationV5.validateExisting(db)
        ConsistencyV6.install(db)
        MembershipV7.install(db)
        ReminderStorageV8.install(db)
        PerformanceIndexesV7.install(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Non-destructive migration. Existing identities, attendance and grants are kept.
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE employee_history ADD COLUMN shift_name_snapshot TEXT")
            db.execSQL("""UPDATE employee_history SET shift_name_snapshot =
                (SELECT name FROM shifts WHERE shifts.id = employee_history.shift_id)
                WHERE shift_name_snapshot IS NULL""")
            db.execSQL("ALTER TABLE status_definition_history ADD COLUMN text_color_hex TEXT NOT NULL DEFAULT '#FFFFFF'")
            db.execSQL("ALTER TABLE leave_permission_grants ADD COLUMN is_frozen INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE leave_permission_grants SET is_frozen = 1")
            db.execSQL("UPDATE statuses SET color_hex = '#000000' WHERE id = 'status-pending-confirm' AND color_hex = '#111111'")
            seedMissingSystemStatusHistory(db)
            installDomainIntegrity(db)
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE users ADD COLUMN auth_version INTEGER NOT NULL DEFAULT 0")
            // Authentication data survives the migration; old cached sessions do not.
            // Previous demo installations may have known test passwords: rotate them locally.
            db.execSQL("INSERT OR REPLACE INTO system_meta(meta_key,meta_value) VALUES ('legacy_credentials_review','1')")
            installAuthenticationIntegrity(db)
        }
        if (oldVersion < 4) {
            reconcileAdministrativeNumbers(db)
            installDomainIntegrity(db)
            db.execSQL("INSERT OR IGNORE INTO system_meta VALUES ('dataset_kind','legacy_local_test_review')")
        }
        if (oldVersion < 5) FoundationV5.install(db)
        if (oldVersion < 6) ConsistencyV6.install(db)
        if (oldVersion < 7) MembershipV7.install(db)
        if (oldVersion < 8) {
            ReminderStorageV8.install(db)
            ReminderStorageV8.migrateLegacy(db)
        }
    }

    fun createSchema(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS system_meta (
                meta_key TEXT PRIMARY KEY,
                meta_value TEXT NOT NULL
            )
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS shifts (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL UNIQUE,
                is_default_unassigned INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS statuses (
                id TEXT PRIMARY KEY,
                code_key TEXT NOT NULL UNIQUE,
                name TEXT NOT NULL UNIQUE,
                symbol TEXT NOT NULL UNIQUE,
                color_hex TEXT NOT NULL,
                text_color_hex TEXT NOT NULL DEFAULT '#FFFFFF',
                is_system INTEGER NOT NULL DEFAULT 0,
                is_smart_pending INTEGER NOT NULL DEFAULT 0,
                is_archived INTEGER NOT NULL DEFAULT 0,
                sort_order INTEGER NOT NULL DEFAULT 100,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS status_definition_history (
                id TEXT PRIMARY KEY,
                status_id TEXT NOT NULL,
                effective_date TEXT NOT NULL,
                name TEXT NOT NULL,
                symbol TEXT NOT NULL,
                color_hex TEXT NOT NULL,
                text_color_hex TEXT NOT NULL DEFAULT '#FFFFFF',
                created_at TEXT NOT NULL,
                FOREIGN KEY (status_id) REFERENCES statuses(id)
            )
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS employees (
                id TEXT PRIMARY KEY,
                employee_code TEXT NOT NULL UNIQUE,
                rank TEXT NOT NULL,
                full_name TEXT NOT NULL,
                shift_id TEXT NOT NULL,
                joined_date TEXT NOT NULL,
                is_active INTEGER NOT NULL DEFAULT 1,
                removed_date TEXT,
                imported_unknown_shift_name TEXT,
                version INTEGER NOT NULL DEFAULT 1,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                FOREIGN KEY (shift_id) REFERENCES shifts(id)
            )
        """.trimIndent())

        // Guarantees الرقم (ع) can never be reused even if an employee changed it or was removed
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS employee_code_registry (
                employee_code TEXT PRIMARY KEY,
                employee_id TEXT NOT NULL,
                registered_at TEXT NOT NULL,
                FOREIGN KEY (employee_id) REFERENCES employees(id)
            )
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS employee_history (
                id TEXT PRIMARY KEY,
                employee_id TEXT NOT NULL,
                effective_date TEXT NOT NULL,
                employee_code TEXT NOT NULL,
                full_name TEXT NOT NULL,
                rank TEXT NOT NULL,
                shift_id TEXT NOT NULL,
                shift_name_snapshot TEXT,
                changed_by_user_id TEXT,
                changed_by_name TEXT NOT NULL,
                created_at TEXT NOT NULL,
                FOREIGN KEY (employee_id) REFERENCES employees(id),
                FOREIGN KEY (shift_id) REFERENCES shifts(id)
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_emp_history_emp_date ON employee_history(employee_id, effective_date)")

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS users (
                id TEXT PRIMARY KEY,
                username TEXT NOT NULL UNIQUE COLLATE NOCASE,
                internal_email TEXT NOT NULL UNIQUE COLLATE NOCASE,
                password_hash TEXT NOT NULL,
                full_name TEXT NOT NULL,
                role TEXT NOT NULL,
                linked_employee_id TEXT,
                is_active INTEGER NOT NULL DEFAULT 1,
                is_protected_root INTEGER NOT NULL DEFAULT 0,
                auth_version INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                FOREIGN KEY (linked_employee_id) REFERENCES employees(id)
            )
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS leave_permission_grants (
                id TEXT PRIMARY KEY,
                grant_type TEXT NOT NULL,
                scope_type TEXT NOT NULL,
                source_shift_id TEXT,
                source_shift_name_snapshot TEXT,
                start_date TEXT NOT NULL,
                end_date TEXT NOT NULL,
                reason TEXT NOT NULL DEFAULT '',
                created_by_user_id TEXT,
                created_at TEXT NOT NULL,
                is_frozen INTEGER NOT NULL DEFAULT 0
            )
        """.trimIndent())

        // Exact frozen roster of internal employee IDs at group-leave approval time (Section 18)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS leave_permission_members (
                grant_id TEXT NOT NULL,
                employee_id TEXT NOT NULL,
                PRIMARY KEY (grant_id, employee_id),
                FOREIGN KEY (grant_id) REFERENCES leave_permission_grants(id) ON DELETE CASCADE,
                FOREIGN KEY (employee_id) REFERENCES employees(id)
            )
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS daily_attendance (
                id TEXT PRIMARY KEY,
                employee_id TEXT NOT NULL,
                attendance_date TEXT NOT NULL,
                status_id TEXT NOT NULL,
                source_type TEXT NOT NULL,
                grant_id TEXT,
                pending_origin_type TEXT,
                reason TEXT,
                approved_by_user_id TEXT,
                approved_by_name TEXT,
                approved_at TEXT NOT NULL,
                version INTEGER NOT NULL DEFAULT 1,
                UNIQUE(employee_id, attendance_date),
                FOREIGN KEY (employee_id) REFERENCES employees(id),
                FOREIGN KEY (status_id) REFERENCES statuses(id),
                FOREIGN KEY (grant_id) REFERENCES leave_permission_grants(id)
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_daily_date ON daily_attendance(attendance_date)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_daily_emp_date ON daily_attendance(employee_id, attendance_date)")

        db.execSQL("""
            CREATE TABLE IF NOT EXISTS audit_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                action_name TEXT NOT NULL,
                actor_user_id TEXT,
                actor_name TEXT NOT NULL,
                target_display TEXT NOT NULL,
                created_at TEXT NOT NULL,
                before_details TEXT NOT NULL DEFAULT '',
                after_details TEXT NOT NULL DEFAULT ''
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_audit_created ON audit_logs(created_at)")
    }

    private fun seedInitialData(db: SQLiteDatabase) {
        val now = DateUtils.nowEventTimestamp()
        val today = DateUtils.today()
        val joinDate = DateUtils.formatDate(today.minusDays(20))

        // 1. Core Statuses (immutable per Section 6.2 & 9)
        insertStatus(db, STATUS_PRESENT_ID, "present", "موجود", "م", "#1565C0", "#FFFFFF", 1, 0, 1, now)
        insertStatus(db, STATUS_ABSENT_ID, "absent", "غياب", "غ", "#C62828", "#FFFFFF", 1, 0, 2, now)
        insertStatus(db, STATUS_LEAVE_ID, "leave", "إجازة", "ج", "#E69900", "#FFFFFF", 1, 0, 3, now)
        insertStatus(db, STATUS_PERMISSION_ID, "permission", "إذن", "ن", "#2E7D32", "#FFFFFF", 1, 0, 4, now)
        insertStatus(db, STATUS_PENDING_ID, "pending_confirm", "بانتظار التأكيد", "؟", "#000000", "#FFFFFF", 1, 1, 99, now)

        val debugDemo = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        db.execSQL(if (debugDemo) "INSERT INTO system_meta VALUES ('dataset_kind','DEMO_LOCAL_ONLY')"
            else "INSERT INTO system_meta VALUES ('dataset_kind','UNPROVISIONED_LOCAL')")
        // 2. Shifts (including hidden default 'غير محدد')
        insertShift(db, SHIFT_UNASSIGNED_ID, "غير محدد", 1, now)
        if (!debugDemo) {
            seedMissingSystemStatusHistory(db)
            return // production provisioning is not part of the local phase
        }
        insertShift(db, SHIFT_1_ID, "الشفت الأول", 0, now)
        insertShift(db, SHIFT_2_ID, "الشفت الثاني", 0, now)
        insertShift(db, SHIFT_3_ID, "الشفت الثالث", 0, now)

        // 3. Local-only test accounts, never production credentials.
        // Root is given an unguessable random secret until physical-device setup completes.
        db.insertOrThrow("system_meta", null, ContentValues().apply {
            put("meta_key", "local_root_setup_pending")
            put("meta_value", "1")
        })
        // 3. Seed Users: Protected Root Super Admin + Demo Admin
        val superAdminId = "user-super-admin-root"
        insertUser(
            db, superAdminId, "superadmin", SecurityUtils.toSupabaseInternalEmail("superadmin"),
            SecurityUtils.hashPassword(UUID.randomUUID().toString() + UUID.randomUUID().toString()), "الإدارة العامة (DEMO محلي)", "super_admin",
            null, isActive = 1, isProtected = 1, now = now
        )
        val adminId = "user-admin-demo"
        insertUser(
            db, adminId, "admin", SecurityUtils.toSupabaseInternalEmail("admin"),
            SecurityUtils.hashPassword(UUID.randomUUID().toString() + UUID.randomUUID().toString()), "مدير النظام التجريبي", "admin",
            null, isActive = 0, isProtected = 0, now = now
        )

        // 4. Seed 15 realistic Arabic employees across 3 shifts for immediate local testing
        val sampleEmployees = listOf(
            Triple("1001", "نقيب", "أحمد محمد علي السالم") to SHIFT_1_ID,
            Triple("1002", "ملازم أول", "خالد عبدالله حسن باوزير") to SHIFT_1_ID,
            Triple("1003", "رقيب أول", "سعيد سالم عمر الكندي") to SHIFT_1_ID,
            Triple("1004", "رقيب", "طارق ناصر صالح الحضرمي") to SHIFT_1_ID,
            Triple("1005", "عريف", "فهد عوض مبروك التميمي") to SHIFT_1_ID,
            Triple("2001", "ملازم", "عمر حسين أحمد اليافعي") to SHIFT_2_ID,
            Triple("2002", "رقيب أول", "يوسف علي سالم الكثيري") to SHIFT_2_ID,
            Triple("2003", "رقيب", "ماجد محسن عبدالله الصيعري") to SHIFT_2_ID,
            Triple("2004", "عريف", "وليد صالح محمد النهدي") to SHIFT_2_ID,
            Triple("2005", "جندي أول", "بندر سعيد ناصر العولقي") to SHIFT_2_ID,
            Triple("3001", "رقيب أول", "سلطان عبدالله علي الجابري") to SHIFT_3_ID,
            Triple("3002", "رقيب", "راشد سالم محمد المنهالي") to SHIFT_3_ID,
            Triple("3003", "عريف", "عادل أحمد حسن العمودي") to SHIFT_3_ID,
            Triple("3004", "جندي أول", "زياد ناصر سعيد الشبيبي") to SHIFT_3_ID,
            Triple("3005", "جندي", "مروان علي عوض الزبيدي") to SHIFT_3_ID
        )

        val empIds = mutableListOf<String>()
        sampleEmployees.forEachIndexed { idx, (info, shiftId) ->
            val empId = "emp-seed-${idx + 1}"
            empIds.add(empId)
            val cv = ContentValues().apply {
                put("id", empId)
                put("employee_code", "DEMO-${info.first}")
                put("rank", info.second)
                put("full_name", "تجريبي ${info.third.substringAfter(' ')}")
                put("shift_id", shiftId)
                put("joined_date", joinDate)
                put("is_active", 1)
                put("version", 1)
                put("created_at", now)
                put("updated_at", now)
            }
            db.insertOrThrow("employees", null, cv)

            val regCv = ContentValues().apply {
                put("employee_code", "DEMO-${info.first}")
                put("employee_id", empId)
                put("registered_at", now)
            }
            db.insertOrThrow("employee_code_registry", null, regCv)

            val histCv = ContentValues().apply {
                put("id", UUID.randomUUID().toString())
                put("employee_id", empId)
                put("effective_date", joinDate)
                put("employee_code", "DEMO-${info.first}")
                put("full_name", "تجريبي ${info.third.substringAfter(' ')}")
                put("rank", info.second)
                put("shift_id", shiftId)
                put("shift_name_snapshot", when (shiftId) {
                    SHIFT_1_ID -> "الشفت الأول"
                    SHIFT_2_ID -> "الشفت الثاني"
                    else -> "الشفت الثالث"
                })
                put("changed_by_user_id", superAdminId)
                put("changed_by_name", "الإدارة العامة (الأساسي)")
                put("created_at", now)
            }
            db.insertOrThrow("employee_history", null, histCv)
        }

        // Link demo supervisor to first active employee
        insertUser(
            db, "user-supervisor-demo", "supervisor", SecurityUtils.toSupabaseInternalEmail("supervisor"),
            SecurityUtils.hashPassword(UUID.randomUUID().toString() + UUID.randomUUID().toString()), "مشرف تجريبي DEMO", "supervisor",
            empIds.first(), isActive = 0, isProtected = 0, now = now
        )

        // 5. Seed realistic grants & daily logs over the last 10 days up to yesterday
        val groupGrantId = "grant-seed-group-1"
        val grpStart = DateUtils.formatDate(today.minusDays(9))
        val grpEnd = DateUtils.formatDate(today.minusDays(7))
        insertGrant(db, groupGrantId, "leave", "shift_group", SHIFT_1_ID, "الشفت الأول", grpStart, grpEnd, "إجازة دورية للشفت الأول", adminId, now)
        for (i in 0..4) {
            db.insertOrThrow("leave_permission_members", null, ContentValues().apply {
                put("grant_id", groupGrantId)
                put("employee_id", empIds[i])
            })
        }

        // Individual leave for emp #6 that ended 2 days ago (so yesterday & today become Smart Pending ?)
        val expiredLeaveGrantId = "grant-seed-expired-leave"
        val expStart = DateUtils.formatDate(today.minusDays(5))
        val expEnd = DateUtils.formatDate(today.minusDays(2))
        insertGrant(db, expiredLeaveGrantId, "leave", "individual", null, null, expStart, expEnd, "إجازة سنوية", adminId, now)
        db.insertOrThrow("leave_permission_members", null, ContentValues().apply {
            put("grant_id", expiredLeaveGrantId)
            put("employee_id", empIds[5])
        })

        // Active permission for emp #11 covering yesterday, today, and tomorrow (triggers expiring-tomorrow alert)
        val activePermGrantId = "grant-seed-active-perm"
        val permStart = DateUtils.formatDate(today.minusDays(1))
        val permEnd = DateUtils.formatDate(today.plusDays(1))
        insertGrant(db, activePermGrantId, "permission", "individual", null, null, permStart, permEnd, "إذن ظرف عائلي", adminId, now)
        db.insertOrThrow("leave_permission_members", null, ContentValues().apply {
            put("grant_id", activePermGrantId)
            put("employee_id", empIds[10])
        })

        // Populate daily attendance from today-10 to today-2 (leaving today-1 & today for rollover demonstration!)
        val seedDates = DateUtils.datesBetweenInclusive(today.minusDays(10), today.minusDays(2))
        for (d in seedDates) {
            val dStr = DateUtils.formatDate(d)
            empIds.forEachIndexed { idx, empId ->
                val (stId, src, gId) = when {
                    idx in 0..4 && !d.isBefore(today.minusDays(9)) && !d.isAfter(today.minusDays(7)) ->
                        Triple(STATUS_LEAVE_ID, "grant_auto", groupGrantId)
                    idx == 5 && !d.isBefore(today.minusDays(5)) && !d.isAfter(today.minusDays(2)) ->
                        Triple(STATUS_LEAVE_ID, "grant_auto", expiredLeaveGrantId)
                    idx == 7 && !d.isBefore(today.minusDays(4)) ->
                        Triple(STATUS_ABSENT_ID, "manual", null)
                    else -> Triple(STATUS_PRESENT_ID, "auto_rollover", null)
                }
                db.insertOrThrow("daily_attendance", null, ContentValues().apply {
                    put("id", UUID.randomUUID().toString())
                    put("employee_id", empId)
                    put("attendance_date", dStr)
                    put("status_id", stId)
                    put("source_type", src)
                    if (gId != null) put("grant_id", gId)
                    put("approved_by_user_id", adminId)
                    put("approved_by_name", "مدير النظام التجريبي")
                    put("approved_at", now)
                    put("version", 1)
                })
            }
        }

        // Seed yesterday's permission for emp #11 so rollover carries it cleanly
        db.insertOrThrow("daily_attendance", null, ContentValues().apply {
            put("id", UUID.randomUUID().toString())
            put("employee_id", empIds[10])
            put("attendance_date", DateUtils.formatDate(today.minusDays(1)))
            put("status_id", STATUS_PERMISSION_ID)
            put("source_type", "grant_auto")
            put("grant_id", activePermGrantId)
            put("reason", "إذن ظرف عائلي")
            put("approved_by_user_id", adminId)
            put("approved_by_name", "مدير النظام التجريبي")
            put("approved_at", now)
            put("version", 1)
        })

        // Initial audit log entry
        db.insertOrThrow("audit_logs", null, ContentValues().apply {
            put("action_name", "تهيئة قاعدة البيانات المحلية")
            put("transaction_id", UUID.randomUUID().toString())
            put("actor_user_id", superAdminId)
            put("actor_name", "النظام")
            put("target_display", "قاعدة بيانات التمام المحلية")
            put("created_at", now)
            put("before_details", "-")
            put("after_details", "تم إنشاء الجداول والبيانات التجريبية الأولية (15 فرداً، 3 شفتات، 3 حسابات)")
        })

        seedMissingSystemStatusHistory(db)

        db.insertOrThrow("system_meta", null, ContentValues().apply {
            put("meta_key", "last_rollover_date")
            put("meta_value", DateUtils.formatDate(today.minusDays(2)))
        })
    }

    /** Run only inside the existing privileged backup-restore transaction. */
    fun preparePrivilegedRestore(db: SQLiteDatabase) {
        db.insertWithOnConflict("system_meta", null, ContentValues().apply {
            put("meta_key", "integrity_restore_mode")
            put("meta_value", "1")
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Reapply invariants and seal legacy grants before the restore transaction commits. */
    fun finishPrivilegedRestore(db: SQLiteDatabase, legacyMembership: Boolean = false) {
        // Restoring a damaged backup must never permanently remove the fundamental account.
        val protectedRoots = db.rawQuery(
            "SELECT COUNT(*) FROM users WHERE role='super_admin' AND is_protected_root=1 AND is_active=1", null
        ).use { it.moveToFirst(); it.getInt(0) }
        if (protectedRoots != 1) {
            throw IllegalStateException("النسخة لا تحتوي على حساب إدارة عامة أساسي صالح؛ تم إلغاء الاستعادة")
        }
        db.execSQL("""UPDATE employee_history SET shift_name_snapshot =
            (SELECT name FROM shifts WHERE shifts.id = employee_history.shift_id)
            WHERE shift_name_snapshot IS NULL""".trimIndent())
        seedMissingSystemStatusHistory(db)
        reconcileAdministrativeNumbers(db)
        db.execSQL("UPDATE leave_permission_grants SET is_frozen = 1 WHERE is_frozen = 0")
        FoundationV5.validateExisting(db)
        if (legacyMembership) MembershipV7.migrateLegacy(db)
        MembershipV7.validate(db)
        db.delete("system_meta", "meta_key = ?", arrayOf("integrity_restore_mode"))
    }

    /** v4: repair missing reservations only when every recorded owner agrees.
     * SQLiteOpenHelper runs upgrades in a transaction; conflicts abort the whole upgrade.
     */
    private fun reconcileAdministrativeNumbers(db: SQLiteDatabase) {
        val conflicts = db.rawQuery("""
            SELECT employee_code FROM (
                SELECT employee_code, id AS employee_id FROM employees
                UNION ALL SELECT employee_code, employee_id FROM employee_history
                UNION ALL SELECT employee_code, employee_id FROM employee_code_registry
            ) GROUP BY employee_code HAVING COUNT(DISTINCT employee_id) > 1
                OR employee_code IS NULL OR TRIM(employee_code) = ''
        """.trimIndent(), null).use { it.moveToFirst() }
        if (conflicts) throw IllegalStateException("تعارض ملكية الأرقام الإدارية التاريخية؛ ألغيت الترقية أو الاستعادة دون تغيير البيانات")
        db.execSQL("""INSERT OR IGNORE INTO employee_code_registry(employee_code, employee_id, registered_at)
            SELECT employee_code, id, created_at FROM employees""".trimIndent())
        db.execSQL("""INSERT OR IGNORE INTO employee_code_registry(employee_code, employee_id, registered_at)
            SELECT employee_code, employee_id, MIN(created_at) FROM employee_history GROUP BY employee_code, employee_id""".trimIndent())
    }

    /** System statuses must also have a timeless definition for historic lookups. */
    private fun seedMissingSystemStatusHistory(db: SQLiteDatabase) {
        db.execSQL("""
            INSERT INTO status_definition_history
                (id, status_id, effective_date, name, symbol, color_hex, text_color_hex, created_at)
            SELECT 'initial-' || s.id, s.id, '0001-01-01', s.name, s.symbol,
                   s.color_hex, s.text_color_hex, s.created_at
            FROM statuses s
            WHERE s.is_system = 1
              AND NOT EXISTS (SELECT 1 FROM status_definition_history h WHERE h.status_id = s.id)
        """.trimIndent())
    }

    /**
     * SQLite constraints protect invariants even when a caller skips the UI or repository.
     * Keep creation idempotent for brand-new databases and upgrades from version 1.
     */
    private fun installDomainIntegrity(db: SQLiteDatabase) {
        val statements = listOf(
            """CREATE TRIGGER IF NOT EXISTS trg_employee_insert_code_owner
               BEFORE INSERT ON employees
               WHEN (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               AND (EXISTS (SELECT 1 FROM employee_code_registry WHERE employee_code=NEW.employee_code AND employee_id != NEW.id)
                    OR EXISTS (SELECT 1 FROM employees WHERE id=NEW.id))
               BEGIN SELECT RAISE(ABORT, 'employee identity or administrative number already reserved'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_employee_insert_reserve_code
               AFTER INSERT ON employees
               WHEN (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN INSERT INTO employee_code_registry(employee_code,employee_id,registered_at)
                    VALUES (NEW.employee_code,NEW.id,NEW.created_at); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_employee_registry_no_replace
               BEFORE INSERT ON employee_code_registry
               WHEN (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               AND EXISTS (SELECT 1 FROM employee_code_registry WHERE employee_code=NEW.employee_code AND employee_id != NEW.employee_id)
               BEGIN SELECT RAISE(ABORT, 'administrative number belongs to another employee'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_employee_history_code_owner
               BEFORE INSERT ON employee_history
               WHEN (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               AND NOT EXISTS (SELECT 1 FROM employee_code_registry WHERE employee_code=NEW.employee_code AND employee_id=NEW.employee_id)
               BEGIN SELECT RAISE(ABORT, 'historical administrative number not reserved for employee'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_employee_id_immutable
               BEFORE UPDATE OF id ON employees WHEN NEW.id != OLD.id
               BEGIN SELECT RAISE(ABORT, 'employee_id is immutable'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_employee_soft_delete_only
               BEFORE DELETE ON employees
               WHEN (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN SELECT RAISE(ABORT, 'employee must be soft deleted'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_employee_code_must_be_reserved
               BEFORE UPDATE OF employee_code ON employees
               WHEN NEW.employee_code != OLD.employee_code
               AND NOT EXISTS (SELECT 1 FROM employee_code_registry r
                   WHERE r.employee_id = OLD.id AND r.employee_code = NEW.employee_code)
               AND (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN SELECT RAISE(ABORT, 'new administrative number is not reserved for employee'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_shift_id_immutable
               BEFORE UPDATE OF id ON shifts WHEN NEW.id != OLD.id
               BEGIN SELECT RAISE(ABORT, 'shift_id is immutable'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_status_id_immutable
               BEFORE UPDATE OF id ON statuses WHEN NEW.id != OLD.id
               BEGIN SELECT RAISE(ABORT, 'status_id is immutable'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_status_system_no_update
               BEFORE UPDATE ON statuses WHEN (OLD.is_system = 1 OR OLD.is_smart_pending = 1)
               AND (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN SELECT RAISE(ABORT, 'system status is immutable'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_status_system_no_delete
               BEFORE DELETE ON statuses WHEN (OLD.is_system = 1 OR OLD.is_smart_pending = 1)
               AND (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN SELECT RAISE(ABORT, 'system status cannot be deleted'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_employee_code_registry_no_update
               BEFORE UPDATE ON employee_code_registry
               WHEN (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN SELECT RAISE(ABORT, 'administrative number ownership is immutable'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_employee_code_registry_no_delete
               BEFORE DELETE ON employee_code_registry
               WHEN (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN SELECT RAISE(ABORT, 'administrative number cannot be released'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_employee_history_no_update
               BEFORE UPDATE ON employee_history
               WHEN (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN SELECT RAISE(ABORT, 'employee history is immutable'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_employee_history_no_delete
               BEFORE DELETE ON employee_history
               WHEN (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN SELECT RAISE(ABORT, 'employee history is immutable'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_status_history_no_update
               BEFORE UPDATE ON status_definition_history
               WHEN (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN SELECT RAISE(ABORT, 'status history is immutable'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_status_history_no_delete
               BEFORE DELETE ON status_definition_history
               WHEN EXISTS (SELECT 1 FROM daily_attendance WHERE status_id = OLD.status_id)
               AND (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN SELECT RAISE(ABORT, 'used status history is immutable'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_grant_frozen_no_update
               BEFORE UPDATE ON leave_permission_grants WHEN OLD.is_frozen = 1
               AND (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN SELECT RAISE(ABORT, 'approved grant is immutable'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_grant_frozen_no_delete
               BEFORE DELETE ON leave_permission_grants WHEN OLD.is_frozen = 1
               AND (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN SELECT RAISE(ABORT, 'approved grant is immutable'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_grant_member_no_insert
               BEFORE INSERT ON leave_permission_members
               WHEN (SELECT is_frozen FROM leave_permission_grants WHERE id = NEW.grant_id) = 1
               AND (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN SELECT RAISE(ABORT, 'approved beneficiary snapshot is immutable'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_grant_member_no_update
               BEFORE UPDATE ON leave_permission_members
               WHEN (SELECT is_frozen FROM leave_permission_grants WHERE id = OLD.grant_id) = 1
               AND (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN SELECT RAISE(ABORT, 'approved beneficiary snapshot is immutable'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_grant_member_no_delete
               BEFORE DELETE ON leave_permission_members
               WHEN (SELECT is_frozen FROM leave_permission_grants WHERE id = OLD.grant_id) = 1
               AND (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN SELECT RAISE(ABORT, 'approved beneficiary snapshot is immutable'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_audit_no_update
               BEFORE UPDATE ON audit_logs
               WHEN (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN SELECT RAISE(ABORT, 'audit log is append only'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_audit_no_delete
               BEFORE DELETE ON audit_logs
               WHEN (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN SELECT RAISE(ABORT, 'audit log is append only'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_attendance_eligible_insert
               BEFORE INSERT ON daily_attendance
               WHEN NOT EXISTS (SELECT 1 FROM employees e
                   WHERE e.id = NEW.employee_id AND e.joined_date <= NEW.attendance_date
                   AND (e.removed_date IS NULL OR e.removed_date >= NEW.attendance_date))
               BEGIN SELECT RAISE(ABORT, 'attendance date outside force membership'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_attendance_eligible_update
               BEFORE UPDATE OF employee_id, attendance_date ON daily_attendance
               WHEN NOT EXISTS (SELECT 1 FROM employees e
                   WHERE e.id = NEW.employee_id AND e.joined_date <= NEW.attendance_date
                   AND (e.removed_date IS NULL OR e.removed_date >= NEW.attendance_date))
               BEGIN SELECT RAISE(ABORT, 'attendance date outside force membership'); END"""
        )
        statements.forEach { db.execSQL(it.trimIndent()) }
    }

    /** Security guards apply to all local SQLite writers, not just activity buttons. */
    private fun installAuthenticationIntegrity(db: SQLiteDatabase) {
        val statements = listOf(
            """CREATE UNIQUE INDEX IF NOT EXISTS idx_one_super_admin
               ON users(role) WHERE role = 'super_admin'""",
            """CREATE TRIGGER IF NOT EXISTS trg_users_role_link_insert
               BEFORE INSERT ON users WHEN
               NEW.role NOT IN ('super_admin','admin','supervisor') OR
               (NEW.role = 'super_admin' AND (NEW.is_protected_root <> 1 OR NEW.linked_employee_id IS NOT NULL)) OR
               (NEW.role = 'supervisor' AND NEW.is_active = 1 AND
                 (NEW.linked_employee_id IS NULL OR NOT EXISTS
                   (SELECT 1 FROM employees WHERE id = NEW.linked_employee_id AND is_active = 1)))
               BEGIN SELECT RAISE(ABORT, 'invalid user role or employee link'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_users_role_link_update
               BEFORE UPDATE ON users WHEN
               NEW.role NOT IN ('super_admin','admin','supervisor') OR
               (NEW.role = 'super_admin' AND (NEW.is_protected_root <> 1 OR NEW.linked_employee_id IS NOT NULL)) OR
               (NEW.role = 'supervisor' AND NEW.is_active = 1 AND
                 (NEW.linked_employee_id IS NULL OR NOT EXISTS
                   (SELECT 1 FROM employees WHERE id = NEW.linked_employee_id AND is_active = 1)))
               BEGIN SELECT RAISE(ABORT, 'invalid user role or employee link'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_root_user_no_delete
               BEFORE DELETE ON users WHEN (OLD.role = 'super_admin' OR OLD.is_protected_root = 1)
               AND (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN SELECT RAISE(ABORT, 'protected account cannot be deleted'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_root_user_no_demote
               BEFORE UPDATE ON users WHEN (OLD.role = 'super_admin' OR OLD.is_protected_root = 1)
               AND (NEW.role <> 'super_admin' OR NEW.is_protected_root <> 1 OR NEW.is_active <> 1)
               AND (SELECT meta_value FROM system_meta WHERE meta_key = 'integrity_restore_mode') IS NOT '1'
               BEGIN SELECT RAISE(ABORT, 'protected account cannot be modified'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_users_revoke_sessions
               AFTER UPDATE OF password_hash, is_active, linked_employee_id, role ON users WHEN
               OLD.password_hash <> NEW.password_hash OR OLD.is_active <> NEW.is_active OR
               OLD.linked_employee_id IS NOT NEW.linked_employee_id OR OLD.role <> NEW.role
               BEGIN UPDATE users SET auth_version = OLD.auth_version + 1 WHERE id = NEW.id; END""",
            """CREATE TRIGGER IF NOT EXISTS trg_employee_removed_disable_supervisors
               AFTER UPDATE OF is_active ON employees WHEN OLD.is_active = 1 AND NEW.is_active = 0
               BEGIN UPDATE users SET is_active = 0
                 WHERE role = 'supervisor' AND linked_employee_id = NEW.id AND is_active = 1; END"""
        )
        statements.forEach { db.execSQL(it.trimIndent()) }
    }

    private fun insertStatus(
        db: SQLiteDatabase, id: String, codeKey: String, name: String, symbol: String,
        colorHex: String, textColorHex: String, isSystem: Int, isSmartPending: Int, sortOrder: Int, now: String
    ) {
        db.insertOrThrow("statuses", null, ContentValues().apply {
            put("id", id)
            put("code_key", codeKey)
            put("name", name)
            put("symbol", symbol)
            put("color_hex", colorHex)
            put("text_color_hex", textColorHex)
            put("is_system", isSystem)
            put("is_smart_pending", isSmartPending)
            put("is_archived", 0)
            put("sort_order", sortOrder)
            put("created_at", now)
            put("updated_at", now)
        })
    }

    private fun insertShift(db: SQLiteDatabase, id: String, name: String, isDefaultUnassigned: Int, now: String) {
        db.insertOrThrow("shifts", null, ContentValues().apply {
            put("id", id)
            put("name", name)
            put("is_default_unassigned", isDefaultUnassigned)
            put("created_at", now)
            put("updated_at", now)
        })
    }

    private fun insertUser(
        db: SQLiteDatabase, id: String, username: String, internalEmail: String, passwordHash: String,
        fullName: String, role: String, linkedEmployeeId: String?, isActive: Int, isProtected: Int, now: String
    ) {
        db.insertOrThrow("users", null, ContentValues().apply {
            put("id", id)
            put("username", username)
            put("internal_email", internalEmail)
            put("password_hash", passwordHash)
            put("full_name", fullName)
            put("role", role)
            if (linkedEmployeeId != null) put("linked_employee_id", linkedEmployeeId)
            put("is_active", isActive)
            put("is_protected_root", isProtected)
            put("created_at", now)
            put("updated_at", now)
        })
    }

    private fun insertGrant(
        db: SQLiteDatabase, id: String, grantType: String, scopeType: String,
        sourceShiftId: String?, sourceShiftName: String?, startDate: String, endDate: String,
        reason: String, createdBy: String, now: String
    ) {
        db.insertOrThrow("leave_permission_grants", null, ContentValues().apply {
            put("id", id)
            put("grant_type", grantType)
            put("scope_type", scopeType)
            if (sourceShiftId != null) put("source_shift_id", sourceShiftId)
            if (sourceShiftName != null) put("source_shift_name_snapshot", sourceShiftName)
            put("start_date", startDate)
            put("end_date", endDate)
            put("reason", reason)
            put("created_by_user_id", createdBy)
            put("created_at", now)
        })
    }

    companion object {
        const val DB_NAME = "altamam_local.db"
        const val DB_VERSION = 8

        const val STATUS_PRESENT_ID = "status-present"
        const val STATUS_ABSENT_ID = "status-absent"
        const val STATUS_LEAVE_ID = "status-leave"
        const val STATUS_PERMISSION_ID = "status-permission"
        const val STATUS_PENDING_ID = "status-pending-confirm"

        const val SHIFT_UNASSIGNED_ID = "shift-unassigned"
        const val SHIFT_1_ID = "shift-1"
        const val SHIFT_2_ID = "shift-2"
        const val SHIFT_3_ID = "shift-3"
    }
}

/** Never let the platform delete and silently recreate an attendance database on corruption.
 * Do not close, rename, checkpoint, or copy an open database in this callback.
 * Abort the operation; recovery requires a verified backup and an explicit procedure.
 */
internal object PreserveCorruptDatabase : DatabaseErrorHandler {
    override fun onCorruption(dbObj: SQLiteDatabase) {
        throw SQLiteDatabaseCorruptException("Local database corruption; recovery required")
    }
}
