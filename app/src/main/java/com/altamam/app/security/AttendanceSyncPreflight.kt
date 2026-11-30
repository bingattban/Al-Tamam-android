package com.altamam.app.security

import java.time.LocalDate
import java.security.MessageDigest
import java.util.UUID

/** Disconnected reconciliation preview. A plan does not authorize a write.
 * Identity mapping and canonical payload fingerprints must be established before integration.
 */
internal object AttendanceSyncPreflight {
    data class Key(val organizationId: UUID, val employeeId: UUID, val officialDate: LocalDate) {
        init {
            require(organizationId != UUID(0, 0) && employeeId != UUID(0, 0))
            require(officialDate.year in 1..9999)
        }
        override fun toString() = "AttendanceSyncKey(redacted)"
    }
    sealed interface Content {
        data object Absent : Content
        data object Unknown : Content
        class Present(val digest: String) : Content {
            init { require(digest.length == 64 && digest.all { it in '0'..'9' || it in 'a'..'f' }) }
            override fun equals(other: Any?) = other is Present && digest == other.digest
            override fun hashCode() = digest.hashCode()
            override fun toString() = "AttendanceContent(redacted)"
        }
    }
    class Observation(val key: Key, val content: Content) {
        override fun toString() = "AttendanceObservation(redacted)"
    }
    /** Opaque server compare-and-set precondition, including confirmed absence. */
    class Remote(val observation: Observation, val revision: String?) {
        init { require(revision == null || (revision.length in 1..256 && revision.all { it.code in 33..126 })) }
        override fun toString() = "AttendanceRemote(redacted)"
    }
    enum class Decision { UNCHANGED, UPLOAD_CANDIDATE, DOWNLOAD_CANDIDATE, REVIEW, WAIT }
    class Plan internal constructor(val decision: Decision, val expectedRemoteRevision: String? = null,
                                    val operationId: String? = null) {
        override fun toString() = "AttendanceSyncPlan($decision)"
    }
    /** Baseline is last acknowledged common content, not a timestamp. Null means no baseline.
     * Missing data never implies deletion. Future mutations require fresh local and remote
     * preconditions, month closure checks and server-side authorization.
     */
    fun plan(local: Observation, remote: Remote, baseline: Observation?): Plan {
        val other = remote.observation
        if (local.key != other.key || (baseline != null && local.key != baseline.key)) return Plan(Decision.REVIEW)
        val l = local.content
        val r = other.content
        val b = baseline?.content
        if (l == Content.Unknown || r == Content.Unknown || b == Content.Unknown) return Plan(Decision.WAIT)
        if (b is Content.Present && (l == Content.Absent || r == Content.Absent)) return Plan(Decision.REVIEW)
        if (l == r) return Plan(Decision.UNCHANGED)
        if (b == null && l is Content.Present && r is Content.Present) return Plan(Decision.REVIEW)
        if (l is Content.Present && (r == b || (b == null && r == Content.Absent))) {
            val revision = remote.revision ?: return Plan(Decision.WAIT)
            return Plan(Decision.UPLOAD_CANDIDATE, revision, operationId(local.key, revision, l.digest))
        }
        if (r is Content.Present && (l == b || (b == null && l == Content.Absent))) return Plan(Decision.DOWNLOAD_CANDIDATE)
        return Plan(Decision.REVIEW)
    }
    enum class Evidence { CONFIRMED, DENIED, UNKNOWN }
    enum class WriteDecision { ELIGIBLE, REVIEW, WAIT }

    /** Evidence supplied by a future authenticated adapter, never by editable profile metadata.
     * Bound to the exact organization, employee, date and operation; not proof of server authorization.
     * A closed-month exceptional correction requires a separate audited workflow, not this queue.
     */
    class WriteContext(val key: Key, val operationId: String, val officialToday: LocalDate,
                       val session: Evidence, val scope: Evidence, val historicalIdentity: Evidence,
                       val membership: Evidence, val grantClearance: Evidence, val actorId: UUID) {
        init { require(actorId != UUID(0, 0)) }
        override fun toString() = "AttendanceWriteContext(redacted)"
    }

    fun writeDecision(key: Key, operationId: String, context: WriteContext?, officialToday: LocalDate): WriteDecision {
        if (context == null) return WriteDecision.WAIT
        if (context.key != key || context.operationId != operationId) return WriteDecision.REVIEW
        // Same ten official calendar dates as the local correction planner.
        // No automatic override, even for a privileged actor.
        if (!com.altamam.app.util.DateUtils.isWithinStandardCorrectionWindow(key.officialDate, officialToday))
            return WriteDecision.REVIEW
        if (context.officialToday != officialToday) return WriteDecision.WAIT
        val evidence = listOf(context.session, context.scope, context.historicalIdentity,
            context.membership, context.grantClearance)
        if (Evidence.DENIED in evidence) return WriteDecision.REVIEW
        if (Evidence.UNKNOWN in evidence) return WriteDecision.WAIT
        return WriteDecision.ELIGIBLE
    }

    // Length framing avoids ambiguous concatenation; retries of the same proposal have the same ID.
    internal fun operationId(key: Key, revision: String, digest: String): String {
        return framedDigest(listOf("attendance-sync-v1", key.organizationId.toString(), key.employeeId.toString(),
            key.officialDate.toString(), revision, digest))
    }

    internal fun statusDigest(statusId: UUID): Content.Present {
        require(statusId != UUID(0, 0))
        return Content.Present(framedDigest(listOf("attendance-status-v1", statusId.toString())))
    }

    private fun framedDigest(fields: List<String>): String {
        val hash = MessageDigest.getInstance("SHA-256")
        fields.forEach { field ->
            val bytes = field.toByteArray(Charsets.UTF_8)
            hash.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
            hash.update(bytes)
        }
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
