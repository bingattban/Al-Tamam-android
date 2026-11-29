package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase

/** Additive v5 constraints and durable import provenance. Legacy timestamps and audit IDs are not guessed. */
internal object FoundationV5 {
    // The same conditions validate existing rows and guard new INSERT/UPDATE statements.
    private val invalidValues = listOf(
        "shifts" to """NEW.id IS NULL OR
    length(trim(NEW.id)) = 0 OR
    length(trim(NEW.name)) = 0 OR
    NEW.is_default_unassigned NOT IN (0,1)""",
        "statuses" to """NEW.id IS NULL OR
    length(trim(NEW.id)) = 0 OR
    length(trim(NEW.code_key)) = 0 OR
    length(trim(NEW.name)) = 0 OR
    length(trim(NEW.symbol)) = 0 OR
    (length(NEW.color_hex) <> 7 OR substr(NEW.color_hex,1,1) <> '#' OR substr(NEW.color_hex,2) GLOB '*[^0-9A-Fa-f]*') OR
    (length(NEW.text_color_hex) <> 7 OR substr(NEW.text_color_hex,1,1) <> '#' OR substr(NEW.text_color_hex,2) GLOB '*[^0-9A-Fa-f]*') OR
    NEW.is_system NOT IN (0,1) OR
    NEW.is_smart_pending NOT IN (0,1) OR
    NEW.is_archived NOT IN (0,1)""",
        "status_definition_history" to """NEW.id IS NULL OR
    length(trim(NEW.id)) = 0 OR
    (length(NEW.effective_date) <> 10 OR NEW.effective_date NOT GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]' OR date(NEW.effective_date, '+0 days') IS NOT NEW.effective_date) OR
    length(trim(NEW.name)) = 0 OR
    length(trim(NEW.symbol)) = 0 OR
    (length(NEW.color_hex) <> 7 OR substr(NEW.color_hex,1,1) <> '#' OR substr(NEW.color_hex,2) GLOB '*[^0-9A-Fa-f]*') OR
    (length(NEW.text_color_hex) <> 7 OR substr(NEW.text_color_hex,1,1) <> '#' OR substr(NEW.text_color_hex,2) GLOB '*[^0-9A-Fa-f]*')""",
        "employees" to """NEW.id IS NULL OR
    length(trim(NEW.id)) = 0 OR
    length(trim(NEW.employee_code)) = 0 OR
    length(trim(NEW.rank)) = 0 OR
    length(trim(NEW.full_name)) = 0 OR
    (length(NEW.joined_date) <> 10 OR NEW.joined_date NOT GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]' OR date(NEW.joined_date, '+0 days') IS NOT NEW.joined_date) OR
    NEW.is_active NOT IN (0,1) OR
    (typeof(NEW.version) <> 'integer' OR NEW.version < 1) OR
    (NEW.removed_date IS NOT NULL AND ((length(NEW.removed_date) <> 10 OR NEW.removed_date NOT GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]' OR date(NEW.removed_date, '+0 days') IS NOT NEW.removed_date) OR NEW.removed_date < NEW.joined_date)) OR
    ((NEW.is_active = 1 AND NEW.removed_date IS NOT NULL) OR (NEW.is_active = 0 AND NEW.removed_date IS NULL))""",
        "employee_history" to """NEW.id IS NULL OR
    length(trim(NEW.id)) = 0 OR
    length(trim(NEW.employee_code)) = 0 OR
    length(trim(NEW.rank)) = 0 OR
    length(trim(NEW.full_name)) = 0 OR
    (length(NEW.effective_date) <> 10 OR NEW.effective_date NOT GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]' OR date(NEW.effective_date, '+0 days') IS NOT NEW.effective_date) OR
    EXISTS (SELECT 1 FROM employees e WHERE e.id=NEW.employee_id AND NEW.effective_date < e.joined_date)""",
        "users" to """NEW.id IS NULL OR
    length(trim(NEW.id)) = 0 OR
    length(trim(NEW.username)) = 0 OR
    length(trim(NEW.internal_email)) = 0 OR
    length(trim(NEW.password_hash)) = 0 OR
    length(trim(NEW.full_name)) = 0 OR
    NEW.is_active NOT IN (0,1) OR
    NEW.is_protected_root NOT IN (0,1) OR
    (typeof(NEW.auth_version) <> 'integer' OR NEW.auth_version < 0) OR
    (NEW.is_protected_root=1 AND NEW.role <> 'super_admin')""",
        "leave_permission_grants" to """NEW.id IS NULL OR
    length(trim(NEW.id)) = 0 OR
    (length(NEW.start_date) <> 10 OR NEW.start_date NOT GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]' OR date(NEW.start_date, '+0 days') IS NOT NEW.start_date) OR
    (length(NEW.end_date) <> 10 OR NEW.end_date NOT GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]' OR date(NEW.end_date, '+0 days') IS NOT NEW.end_date) OR
    NEW.start_date > NEW.end_date OR
    NEW.grant_type NOT IN ('leave','permission') OR
    NEW.scope_type NOT IN ('individual','shift_group') OR
    NEW.is_frozen NOT IN (0,1) OR
    (NEW.source_shift_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM shifts s WHERE s.id=NEW.source_shift_id)) OR
    (NEW.scope_type='shift_group' AND (NEW.grant_type <> 'leave' OR NEW.source_shift_id IS NULL OR NEW.source_shift_name_snapshot IS NULL OR length(trim(NEW.source_shift_name_snapshot))=0))""",
        "daily_attendance" to """NEW.id IS NULL OR
    length(trim(NEW.id)) = 0 OR
    (length(NEW.attendance_date) <> 10 OR NEW.attendance_date NOT GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]' OR date(NEW.attendance_date, '+0 days') IS NOT NEW.attendance_date) OR
    (typeof(NEW.version) <> 'integer' OR NEW.version < 1) OR
    NEW.source_type NOT IN ('manual','grant_auto','auto_rollover','smart_pending','correction','exceptional_correction') OR
    (NEW.pending_origin_type IS NOT NULL AND NEW.pending_origin_type NOT IN ('leave','permission')) OR
    (NEW.grant_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM leave_permission_grants g JOIN leave_permission_members m ON m.grant_id=g.id WHERE g.id=NEW.grant_id AND m.employee_id=NEW.employee_id AND NEW.attendance_date BETWEEN g.start_date AND g.end_date AND ((g.grant_type='leave' AND NEW.status_id='status-leave') OR (g.grant_type='permission' AND NEW.status_id='status-permission')))) OR
    (NEW.source_type='grant_auto' AND NEW.grant_id IS NULL)""",
        "employee_code_registry" to """NEW.employee_code IS NULL OR length(trim(NEW.employee_code))=0 OR length(trim(NEW.employee_id))=0"""
    )

    fun validateExisting(db: SQLiteDatabase) {
        for ((table, invalid) in invalidValues) {
            val predicate = invalid.replace("NEW.", "r.")
            db.rawQuery("SELECT 1 FROM $table r WHERE $predicate LIMIT 1", null).use { c ->
                if (c.moveToFirst()) throw IllegalStateException("بيانات قديمة غير متسقة في $table؛ ألغيت الترقية أو الاستعادة دون تعديلها")
            }
        }
        db.rawQuery("PRAGMA foreign_key_check", null).use { c ->
            if (c.moveToFirst()) throw IllegalStateException("علاقات قاعدة البيانات غير سليمة؛ ألغيت العملية دون تعديلها")
        }
    }

    fun install(db: SQLiteDatabase) {
        validateExisting(db)
        val statements = listOf(
            """ALTER TABLE audit_logs ADD COLUMN transaction_id TEXT""",
            """CREATE INDEX IF NOT EXISTS idx_audit_transaction ON audit_logs(transaction_id)""",
            """CREATE TABLE IF NOT EXISTS import_runs (
    id TEXT PRIMARY KEY NOT NULL,
    actor_user_id TEXT NOT NULL,
    created_at TEXT NOT NULL,
    total_rows INTEGER NOT NULL CHECK(typeof(total_rows)='integer' AND total_rows > 0),
    imported_count INTEGER NOT NULL CHECK(typeof(imported_count)='integer' AND imported_count >= 0),
    rejected_count INTEGER NOT NULL CHECK(typeof(rejected_count)='integer' AND rejected_count >= 0),
    CHECK(imported_count + rejected_count = total_rows)
)""",
            """CREATE TABLE IF NOT EXISTS import_row_results (
    run_id TEXT NOT NULL REFERENCES import_runs(id),
    excel_row_number INTEGER NOT NULL CHECK(typeof(excel_row_number)='integer' AND excel_row_number > 0),
    outcome TEXT NOT NULL CHECK(outcome IN ('imported','rejected')),
    employee_id TEXT REFERENCES employees(id),
    details TEXT NOT NULL,
    PRIMARY KEY(run_id,excel_row_number),
    CHECK((outcome='imported' AND employee_id IS NOT NULL) OR (outcome='rejected' AND employee_id IS NULL))
)""",
            """CREATE INDEX IF NOT EXISTS idx_import_employee ON import_row_results(employee_id)""",
            """CREATE TRIGGER IF NOT EXISTS trg_v5_shift_grant_reference
BEFORE DELETE ON shifts WHEN EXISTS(SELECT 1 FROM leave_permission_grants WHERE source_shift_id=OLD.id)
BEGIN SELECT RAISE(ABORT, 'shift referenced by historical grant'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_v5_import_runs_update
BEFORE UPDATE ON import_runs WHEN (SELECT meta_value FROM system_meta WHERE meta_key='integrity_restore_mode') IS NOT '1'
BEGIN SELECT RAISE(ABORT, 'import evidence is immutable'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_v5_import_runs_delete
BEFORE DELETE ON import_runs WHEN (SELECT meta_value FROM system_meta WHERE meta_key='integrity_restore_mode') IS NOT '1'
BEGIN SELECT RAISE(ABORT, 'import evidence is immutable'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_v5_import_row_results_update
BEFORE UPDATE ON import_row_results WHEN (SELECT meta_value FROM system_meta WHERE meta_key='integrity_restore_mode') IS NOT '1'
BEGIN SELECT RAISE(ABORT, 'import evidence is immutable'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_v5_import_row_results_delete
BEFORE DELETE ON import_row_results WHEN (SELECT meta_value FROM system_meta WHERE meta_key='integrity_restore_mode') IS NOT '1'
BEGIN SELECT RAISE(ABORT, 'import evidence is immutable'); END""",
            """CREATE TRIGGER IF NOT EXISTS trg_v5_import_rows_capacity
BEFORE INSERT ON import_row_results WHEN
    (SELECT COUNT(*) FROM import_row_results WHERE run_id=NEW.run_id AND outcome=NEW.outcome) >=
    (SELECT CASE NEW.outcome WHEN 'imported' THEN imported_count ELSE rejected_count END FROM import_runs WHERE id=NEW.run_id)
BEGIN SELECT RAISE(ABORT, 'import evidence exceeds declared counts'); END"""
        )
        statements.forEach { db.execSQL(it.trimIndent()) }
        for ((table, invalid) in invalidValues) {
            for (event in listOf("INSERT", "UPDATE")) {
                db.execSQL("CREATE TRIGGER IF NOT EXISTS trg_v5_${table}_${event.lowercase()} " +
                    "BEFORE $event ON $table WHEN $invalid " +
                    "BEGIN SELECT RAISE(ABORT, 'invalid $table values'); END")
            }
        }
    }
}
