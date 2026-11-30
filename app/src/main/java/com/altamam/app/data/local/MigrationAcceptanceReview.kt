package com.altamam.app.data.local

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.LocalDate
import java.util.Collections
import java.util.UUID

/** Offline review queue and decision commitment. Acknowledging a finding cannot resolve
 * it, prove provenance, activate a reminder or grant permission to write. */
internal object MigrationAcceptanceReview {
    class Rejected : IllegalStateException("Migration acceptance review rejected")
    enum class Kind { ATTENDANCE, GRANT_MEMBER, NOTE, DELIVERY, EXCLUDED_ATTENDANCE }
    enum class Action { VERIFY_CANDIDATE, REVIEW_HISTORY_ONLY, HOLD_CONFLICT, KEEP_STOPPED, PRESERVE_DELIVERY }
    data class Key(val kind: Kind, val first: String, val second: String? = null) {
        override fun toString() = "ReviewKey(kind=$kind,redacted)"
    }
    data class Item(val key: Key, val action: Action, val finding: String) {
        override fun toString() = "ReviewItem(kind=${key.kind},action=$action,redacted)"
    }
    /** reasonDigest identifies external review documentation; not proof of its contents. */
    data class Decision(val key: Key, val action: Action, val reasonDigest: String) {
        override fun toString() = "ReviewDecision(kind=${key.kind},action=$action,redacted)"
    }
    /** Exact document bytes supplied by a separate reviewer. No file paths or implicit
     * normalization. The digest confirms bytes, not truth or legal authority. */
    class Document(val key: Key, val bytes: ByteArray) {
        override fun toString() = "ReviewDocument(redacted)"
    }
    class DocumentedPlan private constructor(internal val plan: MigrationCalendarPreview.Plan) {
        override fun toString() = "DocumentedMigrationPlan(redacted)"
        companion object {
            internal fun build(report: Report, snapshot: MigrationSourceSnapshot.Snapshot,
                bindings: List<MigrationFieldProjection.AccountBinding>, authors: Map<String, String>,
                day: LocalDate, decisions: List<Decision>, documents: List<Document>, checkpoint: () -> Unit): DocumentedPlan = guarded {
                val stableDecisions = decisions.toList()
                val stableBindings = bindings.map { it.copy(scope = it.scope?.toList()) }
                val stableAuthors = LinkedHashMap(authors)
                check(stableDecisions.size == report.items.size && documents.size == stableDecisions.size)
                val expected = stableDecisions.associateBy { it.key }
                check(expected.size == stableDecisions.size)
                // Snapshot before any callback; cap memory consumption and reject missing or duplicate evidence.
                var total = 0L
                val seen = hashSetOf<Key>()
                val stable = mutableListOf<Document>()
                try {
                    for (doc in documents) {
                        check(doc.key in expected && seen.add(doc.key) && doc.bytes.size in 1..65536)
                        total += doc.bytes.size; check(total <= 16L * 1024 * 1024)
                        stable += Document(doc.key, doc.bytes.copyOf())
                    }
                    check(stable.size == expected.size)
                    for (doc in stable) {
                        checkpoint()
                        val actual = MessageDigest.getInstance("SHA-256").digest(doc.bytes)
                            .joinToString("") { "%02x".format(it.toInt() and 255) }
                        check(actual == expected.getValue(doc.key).reasonDigest)
                    }
                    val base = report.bind(snapshot, stableBindings, stableAuthors, day, stableDecisions, checkpoint)
                    // Distinguish a document-checked plan from a digest-only acknowledgement.
                    val seal = MessageDigest.getInstance("SHA-256").digest(
                        "AlTamam/migration-review-documents/v1".toByteArray(Charsets.US_ASCII))
                    checkpoint(); DocumentedPlan(base.withDispositionSeal(seal))
                } finally { stable.forEach { it.bytes.fill(0) } }
            }
        }
    }
    class Report private constructor(
        private val source: MigrationIntegratedReview.Approved,
        private val snapshotId: UUID,
        private val archive: Set<String>,
        val items: List<Item>, val gaps: Map<MigrationOperationalParity.Gap, Int>
    ) {
        val readyForWrite: Boolean get() = false
        val conflictCount: Int get() = items.count { it.action == Action.HOLD_CONFLICT }
        override fun toString() = "AcceptanceReview(items=${items.size},conflicts=$conflictCount,readyForWrite=false)"

        /** All findings must be acknowledged exactly once; conflict acknowledgements
         * remain HOLD_CONFLICT. The result is a new plan commitment, not an upgrade
         * or an authorization. Existing write-once approval slots cannot be replaced. */
        fun bind(snapshot: MigrationSourceSnapshot.Snapshot,
                 bindings: List<MigrationFieldProjection.AccountBinding>, authors: Map<String, String>,
                 day: LocalDate, decisions: List<Decision>, checkpoint: () -> Unit): MigrationCalendarPreview.Plan = guarded {
            val stable = decisions.toList()
            val stableBindings = bindings.map { it.copy(scope = it.scope?.toList()) }
            val stableAuthors = LinkedHashMap(authors)
            check(stable.size == items.size)
            val byKey = stable.associateBy { it.key }
            check(byKey.size == stable.size && byKey.keys == items.mapTo(hashSetOf()) { it.key })
            val d = MessageDigest.getInstance("SHA-256")
            fun number(n: Int) = d.update(ByteBuffer.allocate(4).putInt(n).array())
            fun text(s: String) {
                val bytes = s.toByteArray(Charsets.UTF_8)
                check(bytes.toString(Charsets.UTF_8) == s)
                number(bytes.size); d.update(bytes)
            }
            text("AlTamam/migration-review-decisions/v1")
            number(items.size)
            for (item in items) {
                checkpoint()
                val decision = byKey.getValue(item.key)
                check(decision.action == item.action)
                check(decision.reasonDigest.matches(Regex("[0-9a-f]{64}")) && decision.reasonDigest.any { it != '0' })
                text(item.key.kind.name); text(item.key.first)
                number(if (item.key.second == null) 0 else 1); item.key.second?.let(::text)
                text(item.action.name); text(item.finding); text(decision.reasonDigest)
            }
            number(gaps.size)
            for ((gap, count) in gaps.entries.sortedBy { it.key.name }) { checkpoint(); text(gap.name); number(count) }
            val base = MigrationCalendarPreview.reviewPlan(source, snapshot, snapshotId, stableBindings,
                stableAuthors, archive, day, checkpoint)
            checkpoint()
            base.withDispositionSeal(d.digest())
        }
        fun bindDocuments(snapshot: MigrationSourceSnapshot.Snapshot,
            bindings: List<MigrationFieldProjection.AccountBinding>, authors: Map<String, String>,
            day: LocalDate, decisions: List<Decision>, documents: List<Document>, checkpoint: () -> Unit): DocumentedPlan =
            DocumentedPlan.build(this, snapshot, bindings, authors, day, decisions, documents, checkpoint)

        companion object {
            internal fun inspect(source: MigrationIntegratedReview.Approved, snapshot: MigrationSourceSnapshot.Snapshot,
                                 snapshotId: UUID, archivedNotes: Set<String>, checkpoint: () -> Unit): Report = guarded {
                val archive = HashSet(archivedNotes)
                val evidence = MigrationEvidenceDisposition.inspect(source, snapshot, checkpoint)
                val reminders = MigrationReminderDisposition.inspect(source, snapshot, snapshotId, checkpoint)
                reminders.requireArchiveChoices(archive)
                val gaps = MigrationOperationalParity.inspect(source, snapshot, checkpoint).counts
                fun action(a: MigrationEvidenceDisposition.Action) = when (a) {
                    MigrationEvidenceDisposition.Action.VERIFY_CANDIDATE -> Action.VERIFY_CANDIDATE
                    MigrationEvidenceDisposition.Action.REVIEW_HISTORY_ONLY -> Action.REVIEW_HISTORY_ONLY
                    MigrationEvidenceDisposition.Action.RESOLVE_CONFLICT -> Action.HOLD_CONFLICT
                }
                val items = mutableListOf<Item>()
                for (r in evidence.attendance) { checkpoint(); items += Item(Key(Kind.ATTENDANCE,r.id),action(r.action),"${r.audit.name}/${r.continuity?.name ?: "NONE"}" + (r.pending?.let { "/${it.name}" } ?: "")) }
                // Excluded attendance is immutable historical evidence, never a live row.
                // Bind a separate review decision for every archived source ID.
                for (r in snapshot.tables.getValue("excluded_attendance")) {
                    checkpoint()
                    items += Item(Key(Kind.EXCLUDED_ATTENDANCE, r.fields.getValue("id") as String),
                        Action.REVIEW_HISTORY_ONLY, "EXCLUDED_IMMUTABLE_HISTORY")
                }
                for (r in evidence.members) { checkpoint(); items += Item(Key(Kind.GRANT_MEMBER,r.grantId,r.employeeId),action(r.action),r.action.name) }
                for (r in reminders.notes) { checkpoint(); items += Item(Key(Kind.NOTE,r.id),if (r.id in archive) Action.REVIEW_HISTORY_ONLY else Action.KEEP_STOPPED,r.reason.name) }
                for (r in reminders.deliveries) { checkpoint(); items += Item(Key(Kind.DELIVERY,r.noteId,r.userId),Action.PRESERVE_DELIVERY,"${r.account.name}/${r.completed}") }
                check(items.map { it.key }.toSet().size == items.size)
                check(items.size.toLong() == listOf("daily_attendance","excluded_attendance","leave_permission_members","reminder_notes","reminder_deliveries").sumOf { snapshot.tables.getValue(it).size.toLong() })
                val sorted = items.sortedWith(compareBy({ it.key.kind.name }, { it.key.first }, { it.key.second }))
                checkpoint()
                Report(source,snapshotId,Collections.unmodifiableSet(archive),Collections.unmodifiableList(sorted),gaps)
            }
        }
    }
    fun inspect(source: MigrationIntegratedReview.Approved, snapshot: MigrationSourceSnapshot.Snapshot,
                snapshotId: UUID, archivedNotes: Set<String>, checkpoint: () -> Unit): Report =
        Report.inspect(source,snapshot,snapshotId,archivedNotes,checkpoint)

    private inline fun <T> guarded(block: () -> T): T = try { block() } catch (_: Exception) { throw Rejected() }
}
