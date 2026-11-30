package com.altamam.app.data.local

import java.time.LocalDate

/** Offline integration gate. This validates selected V7/V8 membership invariants on
 * the same immutable projections that are sealed. It is NOT an authorization,
 * complete schema validator, destination adapter or migration executor. */
internal object MigrationIntegratedReview {
    class Rejected : IllegalStateException("Migration integrated review rejected")
    class Approved private constructor(internal val review: MigrationReconciliation.Review) {
        override fun toString() = "IntegratedMigrationReview(redacted)"
        companion object {
            internal fun build(scope: MigrationIdentityMap.Scope, snapshot: MigrationSourceSnapshot.Snapshot,
                               checkpoint: () -> Unit): Approved = guarded {
                val review = MigrationReconciliation.review(scope, snapshot, checkpoint)
                validate(snapshot, checkpoint)
                checkpoint()
                Approved(review)
            }
        }
    }
    private inline fun <T> guarded(block: () -> T): T = try { block() } catch (_: Exception) { throw Rejected() }
    fun approve(scope: MigrationIdentityMap.Scope, snapshot: MigrationSourceSnapshot.Snapshot,
                checkpoint: () -> Unit): Approved = Approved.build(scope, snapshot, checkpoint)
    fun requireMatchingReadback(approved: Approved, scope: MigrationIdentityMap.Scope,
                                readback: MigrationSourceSnapshot.Snapshot, checkpoint: () -> Unit) = guarded {
        val candidate = approve(scope, readback, checkpoint)
        MigrationReconciliation.requireSameSource(approved.review, candidate.review)
        checkpoint()
    }
    private data class Period(val start: LocalDate, val end: LocalDate?) {
        fun contains(day: LocalDate) = day >= start && (end == null || day <= end)
    }
    private fun validate(s: MigrationSourceSnapshot.Snapshot, checkpoint: () -> Unit) {
        fun rows(table: String) = s.tables.getValue(table)
        fun MigrationSourceSnapshot.Row.id(name: String): String = (fields.getValue(name) as String).also { check(it.isNotBlank() && '\u0000' !in it) }
        fun MigrationSourceSnapshot.Row.optionalId(name: String): String? = fields.getValue(name)?.let { id(name) }
        fun date(value: String): LocalDate = LocalDate.parse(value).also { check(it.year in 1..9999 && it.toString() == value) }
        fun MigrationSourceSnapshot.Row.day(name: String) = date(id(name))
        fun index(table: String): Map<String, MigrationSourceSnapshot.Row> = linkedMapOf<String, MigrationSourceSnapshot.Row>().also { map ->
            for (r in rows(table)) { checkpoint(); check(map.put(r.id("id"), r) == null) }
        }
        val employees = index("employees")
        val shifts = index("shifts")
        val statuses = index("statuses")
        val grants = index("leave_permission_grants").mapValues { (_, r) ->
            checkpoint(); Period(r.day("start_date"), r.day("end_date")).also { check(it.end!! >= it.start) }
        }
        val periods = hashMapOf<String, MutableList<Period>>()
        val periodIndex = hashMapOf<Pair<String, LocalDate>, Period>()
        for (r in rows("employee_membership_periods")) {
            checkpoint()
            val e = r.id("employee_id"); check(e in employees)
            val p = Period(r.day("start_date"), r.optionalId("end_date")?.let(::date))
            check(p.end == null || p.end >= p.start)
            check(periodIndex.put(e to p.start, p) == null)
            periods.getOrPut(e) { mutableListOf() }.add(p)
        }
        for ((id, r) in employees) {
            checkpoint(); check(r.id("shift_id") in shifts)
            val history = periods.getValue(id)
            history.sortBy { it.start }
            check(history.first().start == r.day("joined_date"))
            for (i in 1 until history.size) {
                checkpoint(); val previous = history[i-1].end; check(previous != null && previous < history[i].start)
            }
            val active = r.fields.getValue("is_active") as Long
            val removed = r.optionalId("removed_date")?.let(::date)
            check(active == 0L || active == 1L)
            check(if (active == 1L) history.last().end == null else history.last().end != null && history.last().end == removed)
        }
        val members = hashSetOf<Pair<String, String>>()
        for (r in rows("leave_permission_members")) {
            checkpoint(); val key = r.id("grant_id") to r.id("employee_id")
            check(key.first in grants && key.second in employees && members.add(key))
        }
        val links = hashMapOf<Pair<String, String>, Period>()
        for (r in rows("grant_member_periods")) {
            checkpoint(); val key = r.id("grant_id") to r.id("employee_id")
            check(key in members)
            val p = periodIndex.getValue(key.second to r.day("period_start"))
            check(links.put(key, p) == null)
        }
        check(links.keys == members)
        val attendanceIds = hashSetOf<String>()
        val dailyKeys = hashSetOf<Pair<String, LocalDate>>()
        for (table in listOf("daily_attendance", "excluded_attendance")) {
            for (r in rows(table)) {
                checkpoint(); val id = r.id("id"); val employee = r.id("employee_id"); val day = r.day("attendance_date")
                check(attendanceIds.add(id) && employee in employees && r.id("status_id") in statuses)
                check((r.fields.getValue("version") as Long) >= 1L)
                val history = periods.getValue(employee)
                val grant = r.optionalId("grant_id")
                if (grant != null) check((grant to employee) in members && grants.getValue(grant).contains(day))
                if (table == "daily_attendance") {
                    check(dailyKeys.add(employee to day))
                    val position = history.binarySearchBy(day) { it.start }
                    val prior = if (position >= 0) position else -position - 2
                    val covered = prior >= 0 && history[prior].contains(day)
                    // Match MembershipV7.validate: inactive legacy rows outside a period may exist.
                    check(covered || employees.getValue(employee).fields.getValue("is_active") == 0L)
                    if (covered && grant != null) check(links.getValue(grant to employee).contains(day))
                } else {
                    // Archived future rows can coexist with active rows on the same day, but not ID.
                    check(history.first().end?.let { it < day } == true)
                }
            }
        }
    }
}
