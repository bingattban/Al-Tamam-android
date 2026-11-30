package com.altamam.app.data.local

import java.util.Collections
import java.util.UUID

/** No original read_at exists. Preserve every delivery only as source evidence.
 * Active notes and undated notes require an explicit historical-only choice. */
internal object MigrationReminderDisposition {
    enum class Reason { ACTIVE_REPLAY_RISK, UNDATED, INACTIVE }
    enum class Account { ACTIVE, DISABLED, MISSING }
    class Rejected : IllegalStateException("Migration reminder disposition rejected")
    class Note internal constructor(val id: String, val reason: Reason) {
        override fun toString() = "ReminderDisposition(reason=$reason,redacted)"
    }
    class Delivery internal constructor(val noteId: String, val userId: String, val account: Account, val completed: Boolean) {
        override fun toString() = "ReminderDeliveryDisposition(account=$account,completed=$completed,redacted)"
    }
    class Report internal constructor(val notes: List<Note>,val deliveries: List<Delivery>) {
        val readyForWrite: Boolean get() = false
        fun requireArchiveChoices(archive: Set<String>) {
            val ids = notes.mapTo(hashSetOf()) { it.id }
            if (!archive.all { it in ids } || notes.any { it.reason != Reason.INACTIVE && it.id !in archive }) throw Rejected()
        }
        override fun toString() = "ReminderDispositionReport(notes=${notes.size},deliveries=${deliveries.size},readyForWrite=false)"
    }
    fun inspect(approved: MigrationIntegratedReview.Approved, snapshot: MigrationSourceSnapshot.Snapshot,
                sourceSnapshotId: UUID, checkpoint: () -> Unit): Report = try {
        val evidence = MigrationFieldProjection.reminderEvidencePreview(approved,snapshot,sourceSnapshotId,checkpoint)
        val accounts = linkedMapOf<String,Account>()
        for (r in snapshot.tables.getValue("users")) {
            checkpoint(); val f=r.fields
            val a=when(f.getValue("is_active")) { 0L -> Account.DISABLED; 1L -> Account.ACTIVE; else -> error("Invalid account") }
            check(accounts.put(f.getValue("id") as String,a)==null)
        }
        val limits = linkedMapOf<String,Long>()
        val notes = evidence.tables.getValue("at_imported_reminder_notes").map { r ->
            checkpoint(); val f=r.fields; val id=f.getValue("source_id") as String
            check(limits.put(id,f.getValue("repeat_count") as Long)==null)
            Note(id,when { f.getValue("reminder_date")==null -> Reason.UNDATED
                f.getValue("stopped")==false -> Reason.ACTIVE_REPLAY_RISK
                else -> Reason.INACTIVE })
        }
        val deliveries = evidence.tables.getValue("at_imported_reminder_deliveries").map { r ->
            checkpoint(); val f=r.fields; val id=f.getValue("source_note_id") as String; val user=f.getValue("source_user_id") as String
            Delivery(id,user,accounts[user] ?: Account.MISSING,(f.getValue("shown_count") as Long)==limits.getValue(id))
        }
        checkpoint(); Report(Collections.unmodifiableList(notes),Collections.unmodifiableList(deliveries))
    } catch (_: Exception) { throw Rejected() }
}
