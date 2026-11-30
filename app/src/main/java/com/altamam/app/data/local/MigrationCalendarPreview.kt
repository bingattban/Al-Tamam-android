package com.altamam.app.data.local

import com.altamam.app.util.DateUtils
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID
import java.nio.ByteBuffer
import java.security.MessageDigest

/** Offline preview of the explicit destination month inventory. The local app computes
 * states dynamically; the server must re-evaluate them against its trusted official day
 * before applying any future transaction. Never copy a rollover marker into live state. */
internal object MigrationCalendarPreview {
    class Rejected : IllegalStateException("Migration calendar preview rejected")
    private const val MAX_MONTHS = 12000
    private val dateFields = mapOf(
        "employees" to listOf("joined_date", "removed_date"),
        "employee_membership_periods" to listOf("start_date", "end_date"),
        "employee_history" to listOf("effective_date"),
        "status_definition_history" to listOf("effective_date"),
        "leave_permission_grants" to listOf("start_date", "end_date"),
        "daily_attendance" to listOf("attendance_date"),
        "excluded_attendance" to listOf("attendance_date")
    )
    /** Combined acceptance inventory, including the generated destination-only month table.
     * The day must be supplied explicitly; it is not durable authorization or a server clock. */
    fun reviewAllWithCalendar(approved: MigrationIntegratedReview.Approved,
                              snapshot: MigrationSourceSnapshot.Snapshot, sourceSnapshotId: java.util.UUID,
                              bindings: List<MigrationFieldProjection.AccountBinding>, noteAuthors: Map<String, String>,
                              archivedNoteIds: Set<String>, referenceToday: LocalDate,
                              checkpoint: () -> Unit): Map<String, Int> = try {
        val counts = LinkedHashMap(MigrationFieldProjection.reviewAllProjections(approved, snapshot,
            sourceSnapshotId, bindings, noteAuthors, archivedNoteIds, checkpoint))
        val calendar = preview(approved, snapshot, referenceToday, checkpoint)
        val rows = calendar.tables.getValue("at_months")
        check(!calendar.readyForWrite && calendar.tables.size == 1 && calendar.projectedCount == rows.size)
        check(counts.put("at_months", rows.size) == null)
        checkpoint()
        java.util.Collections.unmodifiableMap(counts)
    } catch (_: Exception) { throw Rejected() }

    /** Exact expected identity inventory, derived only from the reviewed source and bindings.
     * In-memory only; not an independently observed Auth account or membership. */
    internal data class AccountExpectation(val authId: UUID, val username: String, val role: String,
        val active: Boolean, val linkedEmployee: UUID?, val employeeScope: Set<UUID>) {
        override fun toString() = "MigrationExpectedAccount(redacted)"
    }

    /** Validated commitment to offline choices, not an authorization or Auth proof. */
    class Plan private constructor(internal val source: MigrationIntegratedReview.Approved,
                                   private val seal: ByteArray,
                                   internal val accounts: List<AccountExpectation>) {
        internal fun appendTo(digest: MessageDigest) { digest.update(seal) }
        /** Domain-separated plan for explicit review decisions; existing approval and
         * reference protocols commit to the new seal without changing their formats. */
        internal fun withDispositionSeal(reviewSeal: ByteArray): Plan {
            check(reviewSeal.size == 32)
            val d = MessageDigest.getInstance("SHA-256")
            d.update("AlTamam/offline-migration-plan/disposition/v1".toByteArray(Charsets.US_ASCII))
            d.update(seal); d.update(reviewSeal)
            return Plan(source, d.digest(), accounts)
        }

        override fun toString() = "MigrationCalendarPlan(redacted)"
        companion object {
            internal fun build(approved: MigrationIntegratedReview.Approved,
                               snapshot: MigrationSourceSnapshot.Snapshot, sourceSnapshotId: UUID,
                               bindings: List<MigrationFieldProjection.AccountBinding>, noteAuthors: Map<String, String>,
                               archivedNoteIds: Set<String>, referenceToday: LocalDate,
                               checkpoint: () -> Unit): Plan = try {
                // Capture caller-controlled collections before the first callback.
                check(bindings.size == snapshot.tables.getValue("users").size)
                val stable = bindings.map { it.copy(scope = it.scope?.toList()) }
                val authors = LinkedHashMap(noteAuthors)
                val archive = HashSet(archivedNoteIds)
                val counts = reviewAllWithCalendar(approved, snapshot, sourceSnapshotId, stable,
                    authors, archive, referenceToday, checkpoint)
                val d = MessageDigest.getInstance("SHA-256")
                fun number(n: Int) { d.update(ByteBuffer.allocate(4).putInt(n).array()) }
                fun text(value: String) {
                    val bytes = value.toByteArray(Charsets.UTF_8)
                    check(bytes.toString(Charsets.UTF_8) == value)
                    number(bytes.size); d.update(bytes)
                }
                fun optional(value: String?) { number(if (value == null) 0 else 1); if (value != null) text(value) }
                text("AlTamam/offline-migration-plan/v1")
                text(sourceSnapshotId.toString()); text(referenceToday.toString())
                number(stable.size)
                for (b in stable.sortedBy { it.localId }) {
                    checkpoint(); text(b.localId); text(b.authId.toString()); text(b.role)
                    number(if (b.active) 1 else 0); optional(b.linkedEmployeeId)
                    val scope = b.scope
                    number(scope?.size ?: -1)
                    for (id in scope.orEmpty().sorted()) { checkpoint(); text(id) }
                }
                number(authors.size)
                for ((note, author) in authors.toSortedMap()) { checkpoint(); text(note); text(author) }
                number(archive.size)
                for (note in archive.sorted()) { checkpoint(); text(note) }
                number(counts.size)
                for ((table, count) in counts.toSortedMap()) { checkpoint(); text(table); number(count) }
                checkpoint()
                val identity = approved.review.identity
                val usernames = snapshot.tables.getValue("users").associate {
                    (it.fields.getValue("id") as String) to (it.fields.getValue("username") as String)
                }
                fun employee(id: String) = identity.resolve(MigrationIdentityMap.Kind.EMPLOYEE, id)
                val accounts = stable.map { b ->
                    checkpoint()
                    AccountExpectation(b.authId, usernames.getValue(b.localId), b.role, b.active,
                        b.linkedEmployeeId?.let(::employee), java.util.Collections.unmodifiableSet(
                            b.scope.orEmpty().mapTo(linkedSetOf(), ::employee)))
                }
                checkpoint()
                Plan(approved, d.digest(), java.util.Collections.unmodifiableList(accounts))
            } catch (_: Exception) { throw Rejected() }
        }
    }

    fun reviewPlan(approved: MigrationIntegratedReview.Approved,
                   snapshot: MigrationSourceSnapshot.Snapshot, sourceSnapshotId: UUID,
                   bindings: List<MigrationFieldProjection.AccountBinding>, noteAuthors: Map<String, String>,
                   archivedNoteIds: Set<String>, referenceToday: LocalDate,
                   checkpoint: () -> Unit): Plan = Plan.build(approved, snapshot, sourceSnapshotId,
        bindings, noteAuthors, archivedNoteIds, referenceToday, checkpoint)

    fun preview(approved: MigrationIntegratedReview.Approved,
                snapshot: MigrationSourceSnapshot.Snapshot, referenceToday: LocalDate,
                checkpoint: () -> Unit): MigrationFieldProjection.Preview = try {
        check(referenceToday.year in 1..9999)
        val scope = approved.review.identity.scope
        MigrationIntegratedReview.requireMatchingReadback(approved, scope, snapshot, checkpoint)
        val current = YearMonth.from(referenceToday)
        var first = YearMonth.from(referenceToday.minusDays(9)).also { check(it.year >= 1) }
        var last = current
        fun date(value: Any?): LocalDate {
            val raw = value as String
            return LocalDate.parse(raw).also { check(it.year in 1..9999 && it.toString() == raw) }
        }
        fun include(day: LocalDate) {
            val month = YearMonth.from(day)
            if (month < first) first = month
            if (month > last) last = month
        }
        for ((table, fields) in dateFields) {
            for (row in snapshot.tables.getValue(table)) {
                checkpoint()
                for (field in fields) {
                    val value = row.fields.getValue(field)
                    if (value == null) check(field in setOf("removed_date", "end_date") && table != "leave_permission_grants")
                    else include(date(value))
                }
            }
        }
        for (row in snapshot.tables.getValue("system_meta")) {
            checkpoint()
            if (row.fields.getValue("meta_key") == "last_rollover_date") {
                val day = date(row.fields.getValue("meta_value"))
                check(day <= referenceToday)
                // Evidence only, not a basis for advancing or skipping daily processing.
            }
        }
        val count = java.time.temporal.ChronoUnit.MONTHS.between(first, last) + 1
        check(count in 1L..MAX_MONTHS.toLong())
        val rows = (0 until count.toInt()).map { offset ->
            checkpoint()
            val month = first.plusMonths(offset.toLong())
            MigrationSourceSnapshot.Row(linkedMapOf("organization_id" to scope.organization.toString(),
                "month_start" to month.atDay(1).toString(),
                "state" to DateUtils.getMonthArchiveState(month, referenceToday).name))
        }
        checkpoint()
        MigrationFieldProjection.Preview(mapOf("at_months" to rows), rows.size)
    } catch (_: Exception) { throw Rejected() }
}
