package com.altamam.app.data.local

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.util.Collections

/** Internal, offline V8 extraction only. No UI, file, network or restore entry point.
 * Caller must supply an administrative session checkpoint and an open trusted database.
 * The resulting in-memory data remains sensitive (including user-entered free text).
 */
internal object MigrationSourceSnapshot {
    private const val MAX_ROWS = 250_000
    private const val MAX_BUDGET = 64L * 1024 * 1024
    private data class Projection(val table: String, val fields: String, val order: String, val filter: String = "")
    private val projections = listOf(
        Projection("shifts", "id,name,is_default_unassigned,created_at,updated_at", "id"),
        Projection("statuses", "id,code_key,name,symbol,color_hex,text_color_hex,is_system,is_smart_pending,is_archived,sort_order,created_at,updated_at", "id"),
        Projection("status_definition_history", "id,status_id,effective_date,name,symbol,color_hex,text_color_hex,created_at,rowid AS source_rowid", "rowid"),
        Projection("employees", "id,employee_code,rank,full_name,shift_id,joined_date,is_active,removed_date,imported_unknown_shift_name,version,created_at,updated_at", "id"),
        Projection("employee_membership_periods", "employee_id,start_date,end_date", "employee_id,start_date"),
        Projection("employee_code_registry", "employee_code,employee_id,registered_at", "employee_code"),
        Projection("employee_history", "id,employee_id,effective_date,employee_code,full_name,rank,shift_id,shift_name_snapshot,changed_by_user_id,changed_by_name,created_at,rowid AS source_rowid", "rowid"),
        Projection("users", "id,username,full_name,role,linked_employee_id,is_active,is_protected_root,created_at,updated_at", "id"),
        Projection("leave_permission_grants", "id,grant_type,scope_type,source_shift_id,source_shift_name_snapshot,start_date,end_date,reason,created_by_user_id,created_at,is_frozen", "id"),
        Projection("leave_permission_members", "grant_id,employee_id", "grant_id,employee_id"),
        Projection("grant_member_periods", "grant_id,employee_id,period_start", "grant_id,employee_id"),
        Projection("excluded_attendance", "id,employee_id,attendance_date,status_id,source_type,grant_id,pending_origin_type,reason,approved_by_user_id,approved_by_name,approved_at,version", "id"),
        Projection("daily_attendance", "id,employee_id,attendance_date,status_id,source_type,grant_id,pending_origin_type,reason,approved_by_user_id,approved_by_name,approved_at,version", "id"),
        Projection("audit_logs", "id,action_name,actor_user_id,actor_name,target_display,created_at,before_details,after_details,transaction_id", "id"),
        Projection("import_runs", "id,actor_user_id,created_at,total_rows,imported_count,rejected_count", "id"),
        Projection("import_row_results", "run_id,excel_row_number,outcome,employee_id,details", "run_id,excel_row_number"),
        Projection("reminder_notes", "id,title,message,author,created_at,reminder_date,reminder_time,repeat_count,interval_minutes,stopped,deleted,legacy_single,rowid AS source_rowid", "rowid"),
        Projection("reminder_deliveries", "note_id,user_id,shown_count,next_at", "note_id,user_id"),
        Projection("system_meta", "meta_key,meta_value", "meta_key", " WHERE meta_key IN ('dataset_kind','last_rollover_date') OR (meta_key >= ? AND meta_key < ?)" )
    )

    // One canonical projection contract for extraction and reconciliation, even for empty tables.
    internal fun projectionColumns(): Map<String, List<String>> = projections.associate { p ->
        p.table to p.fields.split(',').map { it.substringAfter(" AS ") }
    }

    internal class Row(values: Map<String, Any?>) {
        val fields: Map<String, Any?> = Collections.unmodifiableMap(LinkedHashMap(values))
        override fun toString() = "MigrationRow(redacted)"
    }
    internal class Snapshot(tables: Map<String, List<Row>>) {
        val tables: Map<String, List<Row>> = Collections.unmodifiableMap(tables.mapValuesTo(LinkedHashMap()) { (_, rows) ->
            Collections.unmodifiableList(ArrayList(rows))
        })
        val counts: Map<String, Int> get() = tables.mapValues { it.value.size }
        override fun toString() = "MigrationSnapshot(counts=$counts)"
    }
    internal class ExtractionRejected : IllegalStateException("Migration source extraction rejected")

    /** Owns one transaction, never joins another operation or changes source data.
     * Limits are conservative accounting budgets, not a JVM heap guarantee. */
    fun capture(db: SQLiteDatabase, checkpoint: () -> Unit): Snapshot {
        try {
            checkpoint()
            check(!db.inTransaction())
            db.beginTransaction()
            val snapshot = try {
                checkpoint()
                db.rawQuery("PRAGMA user_version", null).use { c ->
                    check(c.moveToNext() && c.getLong(0) == 8L && !c.moveToNext())
                }
                db.rawQuery("SELECT 1 FROM system_meta WHERE meta_key='integrity_restore_mode' LIMIT 1", null).use { c ->
                    check(!c.moveToNext())
                }
                db.rawQuery("PRAGMA foreign_key_check", null).use { c -> check(!c.moveToNext()) }
                var count = 0
                var budget = 0L
                val tables = linkedMapOf<String, List<Row>>()
                for (p in projections) {
                    checkpoint()
                    val rows = mutableListOf<Row>()
                    val columns = p.fields.split(',').map { it.substringAfter(" AS ") }
                    val args = if (p.table == "system_meta") arrayOf("audit_deleted_sha256:", "audit_deleted_sha256;") else null
                    db.rawQuery("SELECT ${p.fields} FROM ${p.table}${p.filter} ORDER BY ${p.order}", args).use { c ->
                        check(c.columnNames.toList() == columns)
                        while (c.moveToNext()) {
                            checkpoint()
                            check(++count <= MAX_ROWS)
                            val fields = linkedMapOf<String, Any?>()
                            budget += 128L + columns.size * 96L
                            check(budget <= MAX_BUDGET)
                            for (i in columns.indices) {
                                val value = when (c.getType(i)) {
                                    Cursor.FIELD_TYPE_NULL -> null
                                    Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                                    Cursor.FIELD_TYPE_STRING -> c.getString(i).also {
                                        budget += 4L * it.length
                                        check(budget <= MAX_BUDGET)
                                    }
                                    else -> error("Unsupported storage type")
                                }
                                fields[columns[i]] = value
                            }
                            if (p.table == "system_meta") {
                                val key = fields["meta_key"] as String
                                val value = fields["meta_value"] as String
                                if (key != "dataset_kind" && key != "last_rollover_date") {
                                    check(key.matches(Regex("audit_deleted_sha256:[0-9a-f]{64}")))
                                    check((value.toIntOrNull() ?: 0) > 0)
                                }
                            }
                            rows.add(Row(fields))
                        }
                    }
                    tables[p.table] = Collections.unmodifiableList(rows)
                }
                checkpoint()
                Snapshot(tables).also { db.setTransactionSuccessful() }
            } finally {
                db.endTransaction()
            }
            checkpoint()
            return snapshot
        } catch (_: Exception) {
            // Do not propagate SQL, user text, identifiers or provider diagnostics.
            throw ExtractionRejected()
        }
    }
}
