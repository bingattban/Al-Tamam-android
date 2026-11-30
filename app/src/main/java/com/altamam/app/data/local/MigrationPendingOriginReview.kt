package com.altamam.app.data.local

import java.time.LocalDate
import java.util.Collections
import java.util.PriorityQueue

/** Candidate origin reconstruction from the sealed source only. Never a destination receipt,
 * audit assertion, or authorization. A standalone correction has no grant to reconstruct. */
internal object MigrationPendingOriginReview {
    class Rejected : IllegalStateException("Migration pending origin review rejected")
    enum class Finding { CANDIDATE, STANDALONE_CORRECTION, MISSING_PREDECESSOR, AMBIGUOUS_OR_INCONSISTENT }
    class Entry internal constructor(val attendanceId: String, val finding: Finding,
                                     val candidateGrantId: String?) {
        override fun toString() = "PendingOriginEntry(finding=$finding,redacted)"
    }
    private data class Grant(val id: String, val type: String, val start: LocalDate,
                             val end: LocalDate, val frozen: Boolean)
    private data class Day(val id: String, val date: LocalDate, val code: String, val source: String,
                           val grant: String?, val origin: String?)
    private class Sweep(grants: List<Grant>) {
        private val sorted = grants.sortedBy { it.start }
        private val active = PriorityQueue(compareBy<Grant> { it.end }.thenBy { it.id })
        private var next = 0
        fun at(day: LocalDate, checkpoint: () -> Unit): Pair<Int, Grant?> {
            while (next < sorted.size && sorted[next].start <= day) { checkpoint(); active.add(sorted[next++]) }
            while (active.isNotEmpty() && active.peek().end < day) { checkpoint(); active.remove() }
            return active.size to active.peek().takeIf { active.size == 1 }
        }
    }
    fun inspect(approved: MigrationIntegratedReview.Approved, snapshot: MigrationSourceSnapshot.Snapshot,
                checkpoint: () -> Unit): List<Entry> = try {
        MigrationIntegratedReview.requireMatchingReadback(approved, approved.review.identity.scope, snapshot, checkpoint)
        fun rows(table: String) = snapshot.tables.getValue(table)
        fun MigrationSourceSnapshot.Row.str(name: String) = fields.getValue(name) as String
        fun MigrationSourceSnapshot.Row.opt(name: String) = fields.getValue(name) as String?
        fun MigrationSourceSnapshot.Row.date(name: String) = LocalDate.parse(str(name))
        val codes = rows("statuses").associate { checkpoint(); it.str("id") to it.str("code_key") }
        val grants = rows("leave_permission_grants").associate { r ->
            checkpoint(); val type = r.str("grant_type"); check(type in setOf("leave", "permission"))
            val frozen = r.fields.getValue("is_frozen"); check(frozen == 0L || frozen == 1L)
            r.str("id") to Grant(r.str("id"),type,r.date("start_date"),r.date("end_date"),frozen == 1L)
        }
        val byEmployee = rows("leave_permission_members").groupBy({ checkpoint(); it.str("employee_id") }, { grants.getValue(it.str("grant_id")) })
        val attendance = rows("daily_attendance").groupBy({ checkpoint(); it.str("employee_id") }, { r ->
            Day(r.str("id"), r.date("attendance_date"), codes.getValue(r.str("status_id")),r.str("source_type"),r.opt("grant_id"),r.opt("pending_origin_type"))
        })
        val result = ArrayList<Entry>()
        for ((employee, records) in attendance.toSortedMap()) {
            checkpoint(); val sweep = Sweep(byEmployee[employee].orEmpty())
            var previous: Day? = null
            var previousCoverage: Pair<Int,Grant?> = 0 to null
            var priorFinding: Entry? = null
            for (day in records.sortedBy { it.date }) {
                checkpoint(); val coverage = sweep.at(day.date, checkpoint)
                val prev = previous?.takeIf { it.date.plusDays(1) == day.date }
                val candidate = previousCoverage.second
                val found = if (day.source == "smart_pending" || day.code == "pending_confirm") {
                    val origin = day.origin
                    val finding = when {
                        day.source != "smart_pending" || day.code != "pending_confirm" || day.grant != null ||
                            origin !in setOf("leave", "permission") || coverage.first != 0 -> Finding.AMBIGUOUS_OR_INCONSISTENT
                        prev == null -> Finding.MISSING_PREDECESSOR
                        previousCoverage.first > 1 -> Finding.AMBIGUOUS_OR_INCONSISTENT
                        candidate != null -> if (candidate.frozen && candidate.end == prev.date && candidate.type == origin &&
                            prev.code == origin && prev.grant == candidate.id && prev.source == "grant_auto") Finding.CANDIDATE
                            else Finding.AMBIGUOUS_OR_INCONSISTENT
                        prev.code == "pending_confirm" && prev.source == "smart_pending" && prev.origin == origin ->
                            priorFinding?.finding ?: Finding.AMBIGUOUS_OR_INCONSISTENT
                        prev.code == origin && prev.grant == null && prev.source in setOf("correction", "exceptional_correction") -> Finding.STANDALONE_CORRECTION
                        else -> Finding.AMBIGUOUS_OR_INCONSISTENT
                    }
                    val grantId = if (finding == Finding.CANDIDATE) candidate?.id ?: checkNotNull(priorFinding?.candidateGrantId) else null
                    Entry(day.id, finding, grantId).also { result.add(it) }
                } else null
                previous = day; previousCoverage = coverage; priorFinding = found
            }
        }
        checkpoint(); Collections.unmodifiableList(result)
    } catch (_: Exception) { throw Rejected() }
}
