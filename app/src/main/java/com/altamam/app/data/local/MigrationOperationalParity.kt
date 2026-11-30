package com.altamam.app.data.local

/** Offline gap inventory, not a conversion, simulated destination or approval.
 * Historical evidence is NOT trusted operational provenance. Never fabricate
 * grant receipts, rollover audit links or reminder read timestamps. */
internal object MigrationOperationalParity {
    class Rejected : IllegalStateException("Migration operational parity review rejected")
    enum class Gap {
        GRANT_MEMBER_RECEIPT, GRANT_ATTENDANCE_PROVENANCE, ROLLOVER_PROVENANCE,
        PENDING_ORIGIN, CORRECTION_PROVENANCE, ACTIVE_REMINDER_POLICY, REMINDER_READ_TIMESTAMP
    }
    class Report internal constructor(val counts: Map<Gap, Int>) {
        // Even an empty inventory cannot prove destination behavior or authorize writes.
        val readyForWrite: Boolean get() = false
        override fun toString() = "MigrationParityReport(counts=$counts,readyForWrite=false)"
    }
    fun inspect(approved: MigrationIntegratedReview.Approved,
                snapshot: MigrationSourceSnapshot.Snapshot, checkpoint: () -> Unit): Report = try {
        MigrationIntegratedReview.requireMatchingReadback(approved, approved.review.identity.scope, snapshot, checkpoint)
        val counts = Gap.values().associateWith { 0 }.toMutableMap()
        fun add(gap: Gap) { counts[gap] = Math.addExact(counts.getValue(gap), 1) }
        fun rows(table: String) = snapshot.tables.getValue(table)
        fun flag(value: Any?): Boolean = when (value) { 0L -> false; 1L -> true; else -> error("Invalid flag") }
        for (row in rows("leave_permission_members")) { checkpoint(); add(Gap.GRANT_MEMBER_RECEIPT) }
        for (row in rows("daily_attendance")) {
            checkpoint(); val f = row.fields
            val kind = f.getValue("source_type") as String
            check(kind in setOf("manual", "grant_auto", "auto_rollover", "smart_pending", "correction", "exceptional_correction"))
            val grant = f.getValue("grant_id")
            val origin = f.getValue("pending_origin_type")
            check(origin == null || origin in setOf("leave", "permission"))
            if (kind == "grant_auto") check(grant != null)
            if (grant != null) add(Gap.GRANT_ATTENDANCE_PROVENANCE)
            when (kind) {
                "auto_rollover" -> add(Gap.ROLLOVER_PROVENANCE)
                "smart_pending" -> { add(Gap.ROLLOVER_PROVENANCE); add(Gap.PENDING_ORIGIN) }
                "correction", "exceptional_correction" -> add(Gap.CORRECTION_PROVENANCE)
            }
        }
        for (row in rows("reminder_notes")) {
            checkpoint(); val stopped = flag(row.fields.getValue("stopped")); val deleted = flag(row.fields.getValue("deleted"))
            check(!deleted || stopped)
            if (!stopped && !deleted) add(Gap.ACTIVE_REMINDER_POLICY)
        }
        for (row in rows("reminder_deliveries")) { checkpoint(); add(Gap.REMINDER_READ_TIMESTAMP) }
        checkpoint()
        Report(java.util.Collections.unmodifiableMap(counts))
    } catch (_: Exception) { throw Rejected() }
}
