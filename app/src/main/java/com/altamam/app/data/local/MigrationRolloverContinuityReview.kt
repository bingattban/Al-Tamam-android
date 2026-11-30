package com.altamam.app.data.local

import com.altamam.app.util.DailyRolloverRules
import com.altamam.app.util.RolloverGrant
import com.altamam.app.util.RolloverPrevious
import com.altamam.app.util.RolloverStatusIds
import java.time.LocalDate
import java.util.Collections
import java.util.PriorityQueue

/** Re-evaluate surviving automatic rows against current sealed source facts and
 * the actual local domain rules. Later corrections may have changed predecessors;
 * therefore even a match is a candidate, not an original operation or audit receipt. */
internal object MigrationRolloverContinuityReview {
    class Rejected : IllegalStateException("Migration rollover continuity review rejected")
    enum class Finding { RULE_MATCH, MISSING_CONTEXT, CONFLICT, DIFFERENT_RESULT, REVISED_ROW }
    class Entry internal constructor(val attendanceId: String, val finding: Finding) {
        override fun toString() = "RolloverContinuityEntry(finding=$finding,redacted)"
    }
    private data class Period(val start: LocalDate, val end: LocalDate?) {
        fun contains(day: LocalDate) = day >= start && (end == null || day <= end)
    }
    private data class Grant(val start: LocalDate, val end: LocalDate, val frozen: Boolean, val value: RolloverGrant, val originalEnd: LocalDate = end)
    private class Sweep(grants: List<Grant>) {
        private val sorted = grants.sortedBy { it.start }
        private val active = PriorityQueue(compareBy<Grant> { it.end }.thenBy { it.value.id })
        private var next = 0
        fun at(day: LocalDate, checkpoint: () -> Unit): Pair<Int, Grant?> {
            while (next < sorted.size && sorted[next].start <= day) { checkpoint(); active.add(sorted[next++]) }
            while (active.isNotEmpty() && active.peek().end < day) { checkpoint(); active.remove() }
            return active.size to active.peek().takeIf { active.size == 1 }
        }
    }
    private fun MigrationSourceSnapshot.Row.str(name: String) = fields.getValue(name) as String
    private fun MigrationSourceSnapshot.Row.opt(name: String) = fields.getValue(name) as String?
    private fun MigrationSourceSnapshot.Row.day(name: String) = LocalDate.parse(str(name))
    fun inspect(approved: MigrationIntegratedReview.Approved, snapshot: MigrationSourceSnapshot.Snapshot,
                checkpoint: () -> Unit): List<Entry> = try {
        MigrationIntegratedReview.requireMatchingReadback(approved, approved.review.identity.scope, snapshot, checkpoint)
        fun rows(table: String) = snapshot.tables.getValue(table)
        fun status(code: String) = rows("statuses").filter { checkpoint(); it.opt("code_key") == code }.single().str("id")
        val ids = RolloverStatusIds(status("leave"),status("permission"),status("pending_confirm"))
        val periods = rows("employee_membership_periods").groupBy({ checkpoint(); it.str("employee_id") },
            { Period(it.day("start_date"), it.opt("end_date")?.let(LocalDate::parse)) })
            .mapValues { (_,p) -> p.sortedBy { it.start } }
        val grants = rows("leave_permission_grants").associate { r ->
            checkpoint(); val flag = r.fields.getValue("is_frozen"); check(flag == 0L || flag == 1L)
            r.str("id") to Grant(r.day("start_date"),r.day("end_date"),flag == 1L,
                RolloverGrant(r.str("id"),r.str("grant_type"),r.opt("reason")))
        }
        val periodIndex = periods.flatMap { (employee, history) -> history.map { (employee to it.start) to it } }.toMap()
        val byEmployee = HashMap<String, MutableList<Grant>>()
        for (link in rows("grant_member_periods")) {
            checkpoint(); val employee = link.str("employee_id")
            val period = periodIndex.getValue(employee to link.day("period_start"))
            val grant = grants.getValue(link.str("grant_id"))
            val start = maxOf(grant.start, period.start); val end = minOf(grant.end, period.end ?: grant.end)
            if (start <= end) byEmployee.getOrPut(employee) { mutableListOf() }.add(grant.copy(start=start,end=end))
        }
        val result = ArrayList<Entry>()
        for ((employee, records) in rows("daily_attendance").groupBy { checkpoint(); it.str("employee_id") }.toSortedMap()) {
            checkpoint(); val history = periods.getValue(employee)
            val sweep = Sweep(byEmployee[employee].orEmpty())
            var prev: MigrationSourceSnapshot.Row? = null
            for (r in records.sortedBy { it.day("attendance_date") }) {
                checkpoint(); val day = r.day("attendance_date"); val priorDay = day.minusDays(1)
                val source = r.str("source_type")
                // Evaluate both days even when no attendance survived on the previous day.
                val yesterday = sweep.at(priorDay, checkpoint); val today = sweep.at(day, checkpoint)
                val position = history.binarySearchBy(day) { it.start }.let { if (it >= 0) it else -it-2 }
                val period = history.getOrNull(position)?.takeIf { it.contains(day) }
                val samePeriod = period?.contains(priorDay) == true
                val predecessor = prev?.takeIf { samePeriod && it.day("attendance_date") == priorDay }
                if (source in setOf("auto_rollover", "smart_pending") || (source == "grant_auto" && r.opt("approved_by_user_id") == null)) {
                    val covering = today.second
                    val ended = yesterday.second?.takeIf { samePeriod && it.originalEnd == priorDay }
                    val finding = when {
                        period == null -> Finding.MISSING_CONTEXT
                        today.first > 1 || (today.first == 0 && samePeriod && yesterday.first > 1) -> Finding.CONFLICT
                        covering?.frozen == false || (covering == null && ended?.frozen == false) -> Finding.CONFLICT
                        r.fields.getValue("version") != 1L || r.opt("approved_by_user_id") != null -> Finding.REVISED_ROW
                        covering == null && ended == null && predecessor == null -> Finding.MISSING_CONTEXT
                        else -> {
                            val expected = DailyRolloverRules.decide(ids,covering?.value,ended?.value,
                                predecessor?.let { RolloverPrevious(it.str("status_id"),it.opt("pending_origin_type"),it.opt("reason"),it.str("source_type"),it.opt("grant_id")) })
                            if (expected != null && expected.statusId == r.str("status_id") && expected.sourceType == source &&
                                expected.grantId == r.opt("grant_id") && expected.pendingOriginType == r.opt("pending_origin_type") &&
                                expected.reason == r.opt("reason")) Finding.RULE_MATCH else Finding.DIFFERENT_RESULT
                        }
                    }
                    result.add(Entry(r.str("id"),finding))
                }
                prev = r
            }
        }
        checkpoint(); Collections.unmodifiableList(result)
    } catch (_: Exception) { throw Rejected() }
}
