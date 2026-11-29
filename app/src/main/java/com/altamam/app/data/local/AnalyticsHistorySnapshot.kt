package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase
import com.altamam.app.model.AttendanceStatus
import java.util.TreeMap

/** Request-local historical projection; loaded inside the repository's read transaction.
 * Same-day ties are resolved by effective_date, created_at, rowid, exactly as the point queries.
 * No current-shift fallback and no cross-request cache. */
internal class AnalyticsHistorySnapshot private constructor(
    private val shifts: Map<String, TreeMap<String, String?>>,
    private val statuses: Map<String, TreeMap<String, AttendanceStatus>>
) {
    fun shiftAt(employeeId: String, date: String): String? =
        shifts[employeeId]?.floorEntry(date)?.value

    fun statusAt(base: AttendanceStatus, date: String): AttendanceStatus =
        statuses[base.id]?.floorEntry(date)?.value ?: base

    companion object {
        fun load(db: SQLiteDatabase, start: String, end: String, currentStatuses: Map<String, AttendanceStatus>, employeeIdFilter: String? = null): AnalyticsHistorySnapshot {
            val employeeClause = if (employeeIdFilter != null) "AND h.employee_id = ?" else ""
            val shifts = mutableMapOf<String, TreeMap<String, String?>>()
            db.rawQuery("""
                SELECT h.employee_id, h.effective_date, h.shift_id
                FROM employee_history h
                WHERE h.effective_date <= ? AND EXISTS (
                    SELECT 1 FROM employee_membership_periods p
                    WHERE p.employee_id = h.employee_id AND p.start_date <= ?
                      AND (p.end_date IS NULL OR p.end_date >= ?)
                )
                $employeeClause
                ORDER BY h.employee_id, h.effective_date ASC, h.created_at ASC, h.rowid ASC
            """.trimIndent(), arrayOf(end, end, start) + listOfNotNull(employeeIdFilter)).use { c ->
                while (c.moveToNext()) {
                    val timeline = shifts.getOrPut(c.getString(0)) { TreeMap() }
                    timeline[c.getString(1)] = if (c.isNull(2)) null else c.getString(2)
                }
            }
            val definitions = mutableMapOf<String, TreeMap<String, AttendanceStatus>>()
            db.rawQuery("""
                SELECT status_id, effective_date, name, symbol, color_hex, text_color_hex
                FROM status_definition_history
                WHERE effective_date <= ?
                ORDER BY status_id, effective_date ASC, created_at ASC, rowid ASC
            """.trimIndent(), arrayOf(end)).use { c ->
                while (c.moveToNext()) {
                    val base = currentStatuses[c.getString(0)] ?: continue
                    val timeline = definitions.getOrPut(base.id) { TreeMap() }
                    timeline[c.getString(1)] = base.copy(name = c.getString(2), symbol = c.getString(3),
                        colorHex = c.getString(4), textColorHex = c.getString(5))
                }
            }
            return AnalyticsHistorySnapshot(shifts, definitions)
        }
    }
}
