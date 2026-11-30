package com.altamam.app.security

import com.altamam.app.model.UserRole
import java.time.LocalDate
import java.util.UUID
import com.altamam.app.security.AttendanceSyncPreflight as Policy

/** Isolated contract for the future authenticated edit adapter. Never authorizes network I/O,
 * never rebases an existing queue entry, and never infers a committed receipt from a conflict.
 * The adapter must bind a verified conflict response to the exact proposal and persist the final
 * request before sending it. This object is not that durable journal or a server authorization.
 */
internal object AttendanceOverridePreflight {
    data class Proposal(val key: Policy.Key, val actorId: UUID, val sessionId: UUID,
                        val ticketId: UUID, val statusId: UUID, val baseRevision: Long) {
        init {
            require(listOf(actorId, sessionId, ticketId, statusId).none { it == UUID(0, 0) })
            require(baseRevision >= 0 && baseRevision < Long.MAX_VALUE)
        }
        override fun toString() = "OverrideProposal(redacted)"
    }

    class Review private constructor(internal val proposal: Proposal, internal val conflict: CloudEditPolicy.Conflict,
                                     internal val role: UserRole) {
        override fun toString() = "OverrideReview(redacted)"
        companion object {
            internal fun create(proposal: Proposal, conflict: CloudEditPolicy.Conflict,
                                role: UserRole, verifiedResponse: Policy.Evidence): Review? =
                if (verifiedResponse == Policy.Evidence.CONFIRMED && conflict.ticketId == proposal.ticketId &&
                    conflict.currentRevision > proposal.baseRevision && conflict.currentRevision < Long.MAX_VALUE &&
                    conflict.mayConfirm(role)) Review(proposal, conflict, role) else null
        }
    }

    fun review(proposal: Proposal, conflict: CloudEditPolicy.Conflict, role: UserRole,
               verifiedResponse: Policy.Evidence): Review? = Review.create(proposal, conflict, role, verifiedResponse)

    /** Immutable exact identity for a confirmed write and its later independent receipt lookup. */
    class FinalRequest private constructor(val proposal: Proposal, val expectedRevision: Long) {
        val content = Policy.statusDigest(proposal.statusId)
        val operationId = Policy.operationId(proposal.key, expectedRevision.toString(), content.digest)
        val resultingRevision: String = (expectedRevision + 1).toString()
        override fun toString() = "FinalOverrideRequest(redacted)"

        /** Only an authenticated receipt lookup response for the exact final operation can confirm it. */
        fun matchesReceipt(receipt: AttendanceSyncQueue.Receipt): Boolean =
            receipt.verification == Policy.Evidence.CONFIRMED && receipt.key == proposal.key &&
                receipt.actorId == proposal.actorId && receipt.operationId == operationId &&
                receipt.content == content && receipt.expectedRevision == expectedRevision.toString() &&
                receipt.revision == resultingRevision

        companion object {
            internal fun confirm(review: Review, currentProposal: Proposal, currentConflict: CloudEditPolicy.Conflict,
                                 currentRole: UserRole, context: Policy.WriteContext?, officialToday: LocalDate,
                                 explicitConfirmation: Boolean): FinalRequest? {
                if (!explicitConfirmation || currentProposal != review.proposal || currentConflict != review.conflict ||
                    currentRole != review.role || !currentConflict.mayConfirm(currentRole) ||
                    currentProposal.key.officialDate != officialToday || context?.actorId != currentProposal.actorId) return null
                val request = FinalRequest(currentProposal, currentConflict.currentRevision)
                return request.takeIf {
                    Policy.writeDecision(currentProposal.key, request.operationId, context, officialToday) == Policy.WriteDecision.ELIGIBLE
                }
            }
        }
    }

    /** Must be called only from an explicit user confirmation, with fresh authenticated evidence.
     * A changed session, status, role, ticket, date or reviewed revision requires a new review.
     */
    fun confirm(review: Review, currentProposal: Proposal, currentConflict: CloudEditPolicy.Conflict,
                currentRole: UserRole, context: Policy.WriteContext?, officialToday: LocalDate,
                explicitConfirmation: Boolean): FinalRequest? =
        FinalRequest.confirm(review, currentProposal, currentConflict, currentRole, context, officialToday, explicitConfirmation)
}
