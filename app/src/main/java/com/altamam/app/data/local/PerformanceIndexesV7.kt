package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase

/**
 * Additive, idempotent SQLite indexes targeting the hottest read paths:
 * grant expiry/overlap checks, active shift listings and status lookup.
 * Existing V6 grant-member and employee-history indexes already cover their paths.
 */
internal object PerformanceIndexesV7 {
    private val indexStatements = listOf(
        "CREATE INDEX IF NOT EXISTS idx_lpg_end_start ON leave_permission_grants(end_date, start_date)",
        "CREATE INDEX IF NOT EXISTS idx_emp_shift_active ON employees(shift_id, is_active)",
        "CREATE INDEX IF NOT EXISTS idx_daily_status_date ON daily_attendance(status_id, attendance_date)"
    )

    fun install(db: SQLiteDatabase) {
        // Retire only redundant, non-unique indexes from the experimental UI-Arch build.
        db.execSQL("DROP INDEX IF EXISTS idx_lpm_emp_grant")
        db.execSQL("DROP INDEX IF EXISTS idx_lpg_dates")
        db.execSQL("DROP INDEX IF EXISTS idx_emp_history_effective")
        for (sql in indexStatements) {
            db.execSQL(sql)
        }
    }
}
