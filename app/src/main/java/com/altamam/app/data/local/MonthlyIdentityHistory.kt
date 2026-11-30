package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase
import com.altamam.app.model.Employee
import com.altamam.app.model.MembershipPeriod
import com.altamam.app.model.Shift
import com.altamam.app.util.EffectiveShiftVersion

/** Transaction-local history. Never substitute current identity for a documented version. */
internal data class MonthlyIdentityVersion(
    val date: String, val code: String, val name: String, val rank: String,
    val shiftId: String, val shiftName: String?
) {
    fun shiftVersion(shifts: Map<String, Shift>) = EffectiveShiftVersion(
        date, shiftId, shiftName ?: shifts[shiftId]?.name ?: "شفت غير موثق تاريخيا"
    )
    fun applyTo(employee: Employee, shifts: Map<String, Shift>) = employee.copy(
        employeeCode = code, fullName = name, rank = rank, shiftId = shiftId,
        shiftName = shiftName ?: shifts[shiftId]?.name ?: employee.shiftName
    )
}

internal class MonthlyIdentityHistory private constructor(
    private val versions: Map<String, List<MonthlyIdentityVersion>>,
    private val periods: Map<String, List<MembershipPeriod>>
) {
    fun shiftsFor(id: String, shifts: Map<String, Shift>) = versions[id].orEmpty().map { it.shiftVersion(shifts) }
    fun changeDates(id: String, after: String, through: String): List<String> =
        versions[id].orEmpty().asSequence().map { it.date }.filter { it > after && it <= through }.distinct().toList()
    fun periodsFor(id: String): List<MembershipPeriod> = periods[id].orEmpty()
    fun snapshot(employee: Employee, date: String, shifts: Map<String, Shift>): Employee =
        versions[employee.id]?.lastOrNull { it.date <= date }?.applyTo(employee, shifts) ?: employee

    companion object {
        fun load(db: SQLiteDatabase, ids: List<String>, start: String, end: String,
                 historyStart: String = start): MonthlyIdentityHistory {
            require(historyStart <= start && start <= end)
            val versions = mutableMapOf<String, MutableList<MonthlyIdentityVersion>>()
            val periods = mutableMapOf<String, MutableList<MembershipPeriod>>()
            // Keep all same-day anchor versions (including tie order) plus later changes.
            // Earlier history cannot affect snapshots on or after historyStart.
            // Bound parameters stay well below SQLite's legacy 999-variable limit.
            for (chunk in ids.chunked(400)) {
                val placeholders = chunk.joinToString(",") { "?" }
                db.rawQuery("""
                    SELECT h.employee_id, h.effective_date, h.employee_code, h.full_name, h.rank, h.shift_id, h.shift_name_snapshot
                    FROM employee_history h
                    WHERE h.employee_id IN ($placeholders) AND h.effective_date <= ?
                      AND h.effective_date >= COALESCE((
                          SELECT MAX(prior.effective_date) FROM employee_history prior
                          WHERE prior.employee_id = h.employee_id AND prior.effective_date <= ?
                      ), ?)
                    ORDER BY h.employee_id, h.effective_date ASC, h.created_at ASC, h.rowid ASC
                """.trimIndent(), chunk.toTypedArray() + arrayOf(end, historyStart, historyStart)).use { c ->
                    while (c.moveToNext()) versions.getOrPut(c.getString(0)) { mutableListOf() }.add(
                        MonthlyIdentityVersion(c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5), c.getString(6))
                    )
                }
                db.rawQuery("""
                    SELECT employee_id, start_date, end_date FROM employee_membership_periods
                    WHERE employee_id IN ($placeholders) AND start_date <= ? AND (end_date IS NULL OR end_date >= ?)
                    ORDER BY employee_id, start_date
                """.trimIndent(), chunk.toTypedArray() + arrayOf(end, start)).use { c ->
                    while (c.moveToNext()) periods.getOrPut(c.getString(0)) { mutableListOf() }.add(MembershipPeriod(c.getString(1), c.getString(2)))
                }
            }
            return MonthlyIdentityHistory(versions, periods)
        }
    }
}
