package com.altamam.app.data.local

import java.util.Collections

/** A row-level review queue, not an authorization to drop, repair or activate rows.
 * Even a matching candidate requires independently verified operational provenance. */
internal object MigrationEvidenceDisposition {
    enum class Action { VERIFY_CANDIDATE, REVIEW_HISTORY_ONLY, RESOLVE_CONFLICT }
    class Rejected : IllegalStateException("Migration evidence disposition rejected")
    class Attendance internal constructor(val id: String, val action: Action,
        val audit: MigrationAuditOriginReview.Finding,
        val continuity: MigrationRolloverContinuityReview.Finding?,
        val pending: MigrationPendingOriginReview.Finding?) {
        override fun toString() = "AttendanceDisposition(action=$action,redacted)"
    }
    class Member internal constructor(val grantId: String, val employeeId: String, val action: Action) {
        override fun toString() = "MemberDisposition(action=$action,redacted)"
    }
    class Report internal constructor(val attendance: List<Attendance>, val members: List<Member>) {
        val readyForWrite: Boolean get() = false
        override fun toString() = "EvidenceDisposition(attendance=${attendance.size},members=${members.size},readyForWrite=false)"
    }
    fun inspect(approved: MigrationIntegratedReview.Approved, snapshot: MigrationSourceSnapshot.Snapshot,
                checkpoint: () -> Unit): Report = try {
        val audit = MigrationAuditOriginReview.inspect(approved,snapshot,checkpoint)
        val continuity = MigrationRolloverContinuityReview.inspect(approved,snapshot,checkpoint)
        val byId = linkedMapOf<String, MigrationRolloverContinuityReview.Finding>()
        for (r in continuity) { checkpoint(); check(byId.put(r.attendanceId,r.finding)==null) }
        val pendingById = linkedMapOf<String, MigrationPendingOriginReview.Finding>()
        for (r in MigrationPendingOriginReview.inspect(approved,snapshot,checkpoint)) {
            checkpoint(); check(pendingById.put(r.attendanceId,r.finding)==null)
        }
        val sourceIds = snapshot.tables.getValue("daily_attendance").map { checkpoint(); it.fields.getValue("id") as String }.toSet()
        check(sourceIds.size == audit.attendance.size && audit.attendance.map { it.attendanceId }.toSet() == sourceIds)
        check(byId.keys.all { it in sourceIds } && pendingById.keys.all { it in sourceIds })
        fun action(a: MigrationAuditOriginReview.Finding, c: MigrationRolloverContinuityReview.Finding?, p: MigrationPendingOriginReview.Finding? = null): Action {
            if (p == MigrationPendingOriginReview.Finding.AMBIGUOUS_OR_INCONSISTENT || a in setOf(MigrationAuditOriginReview.Finding.AMBIGUOUS,MigrationAuditOriginReview.Finding.INCONSISTENT) ||
                c in setOf(MigrationRolloverContinuityReview.Finding.CONFLICT,MigrationRolloverContinuityReview.Finding.DIFFERENT_RESULT)) return Action.RESOLVE_CONFLICT
            if (p == MigrationPendingOriginReview.Finding.MISSING_PREDECESSOR || c in setOf(MigrationRolloverContinuityReview.Finding.MISSING_CONTEXT,MigrationRolloverContinuityReview.Finding.REVISED_ROW)) return Action.REVIEW_HISTORY_ONLY
            return if (a == MigrationAuditOriginReview.Finding.CANDIDATE) Action.VERIFY_CANDIDATE else Action.REVIEW_HISTORY_ONLY
        }
        val attendance = audit.attendance.map {
            checkpoint(); val c=byId[it.attendanceId]; val p=pendingById[it.attendanceId]
            Attendance(it.attendanceId,action(it.finding,c,p),it.finding,c,p)
        }
        val members = audit.members.map { checkpoint(); Member(it.grantId,it.employeeId,action(it.finding,null)) }
        check(members.size == snapshot.tables.getValue("leave_permission_members").size)
        checkpoint()
        Report(Collections.unmodifiableList(attendance),Collections.unmodifiableList(members))
    } catch (_: Exception) { throw Rejected() }
}
