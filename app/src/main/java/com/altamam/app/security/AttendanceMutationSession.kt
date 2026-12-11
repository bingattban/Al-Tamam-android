package com.altamam.app.security

import android.content.Context
import java.io.File
import java.time.LocalDate
import java.util.UUID
import com.altamam.app.security.AttendanceSyncQueue as Q
import com.altamam.app.security.AttendanceSyncPreflight as P
import com.altamam.app.security.AttendanceOverridePreflight as O

/** Experimental owner of both mutation stores. A trusted future session adapter must own exactly
 * one coordinator and invalidate it on logout/revocation. Evidence is not authentication.
 * No transport, automatic retry, or cancellation of already returned sendable requests. */
internal class AttendanceMutationSession private constructor(
    private val queues: SyncQueueKeyStore,
    private val overrides: OverrideJournalKeyStore
) : AutoCloseable {
    constructor(context: Context) : this(SyncQueueKeyStore(context), OverrideJournalKeyStore(context))

    private var active: Session? = null
    private var activeBaseline: AttendanceBaselineStore? = null

    /** Independent explicit creation flags allow recovery after partial provisioning.
     * Never delete either file/key or silently recreate missing data on an unsuccessful open. */
    @Synchronized
    fun open(account: Q.AccountScope, sessionId: UUID, evidence: P.Evidence,
             createQueue: Boolean, createJournal: Boolean, nowMs: Long,
             createBaseline: Boolean? = null): Session {
        close()
        require(sessionId != UUID(0, 0) && evidence == P.Evidence.CONFIRMED && nowMs >= 0)
        try {
            val queue = queues.openAccount(account, createQueue, nowMs)
            val journal = overrides.openSession(account, sessionId, evidence, createJournal)
            // Legacy collisions must not resume automatically even after the override is reconciled.
            journal.pendingRequests().forEach { queue.quarantineOverlap(it.key) }
            // null keeps the historical disconnected two-store fixture intact.
            // true provisions explicitly; false requires an existing file/key pair.
            val baseline = createBaseline?.let { queues.openBaseline(account, it) }
            activeBaseline = baseline
            return Session(this, queue, journal, sessionId, baseline).also { active = it }
        } catch (failure: Throwable) {
            try { close() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    /** Always attempt all closures, even when one fails. Invalidate before releasing resources. */
    @Synchronized
    override fun close() {
        active = null
        val baseline = activeBaseline
        activeBaseline = null
        var first: Throwable? = null
        try { queues.closeAccount() } catch (failure: Throwable) { first = failure }
        try { overrides.closeSession() } catch (failure: Throwable) {
            if (first == null) first = failure else if (first !== failure) first.addSuppressed(failure)
        }
        try { baseline?.close() } catch (failure: Throwable) {
            if (first == null) first = failure else if (first !== failure) first.addSuppressed(failure)
        }
        first?.let { throw it }
    }

    /** Ownership is scoped to this account and natural attendance key. A collision from an older
     * version is exposed for review, never automatically discarded or retried. */
    enum class WriteBlocker { QUEUE_ENTRY, PENDING_OVERRIDE }

    /** Neither raw handle escapes. Calls and session replacement share the same monitor.
     * Returned claims/lookups remain inert data; an adapter must bind actual I/O to this session. */
    class Session internal constructor(private val owner: AttendanceMutationSession,
        private val queue: Q, private val journal: OverrideJournalKeyStore.Session, private val sessionId: UUID,
        private val baseline: AttendanceBaselineStore?) : AutoCloseable {
        private fun <T> access(block: () -> T): T = synchronized(owner) {
            check(owner.active === this) { "Mutation session unavailable" }
            try { block() } catch (failure: Throwable) {
                try { owner.close() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
                throw failure
            }
        }
        private fun hasPendingOverride(key: P.Key) = journal.pendingRequests().any { it.key == key }
        fun writeBlockers(key: P.Key): Set<WriteBlocker> = access {
            buildSet {
                if (queue.snapshot(key) != null) add(WriteBlocker.QUEUE_ENTRY)
                if (hasPendingOverride(key)) add(WriteBlocker.PENDING_OVERRIDE)
            }
        }
        // Check and persist under the owner's same monitor, with both durable stores locked.
        fun enqueue(local: P.Observation, remote: P.Remote, baseline: P.Observation?) = access {
            if (hasPendingOverride(local.key)) Q.Enqueue.CONFLICT
            else if (P.plan(local, remote, baseline).operationId?.let { journal.isFenced(it) } == true) Q.Enqueue.FENCED
            else queue.enqueue(local, remote, baseline)
        }
        /** Reserve only an exact, reviewed ordinary operation in the existing encrypted
         * queue. No transport, claim, retry, or automatic settlement is returned.
         * An outstanding override or previous fence must block the reservation.
         */
        fun reserveOrdinaryReview(key: P.Key, baseRevision: Long, statusId: UUID,
            context: P.WriteContext?, today: LocalDate): Boolean = access {
            if (baseRevision !in 0 until Long.MAX_VALUE || statusId == UUID(0, 0)) false
            else {
                val operation = P.operationId(key, baseRevision.toString(), P.statusDigest(statusId).digest)
                if (hasPendingOverride(key) || journal.isFenced(operation)) false
                else queue.reserveOrdinaryReview(key, baseRevision, statusId, context, today)
            }
        }
        /** Bind the guarded synthetic adapter's exact opened ticket to this
         * account/session before durable reservation. Evidence remains supplied
         * by the trusted composition; never manufacture it from a gateway reply.
         */
        fun reserveBoundOrdinaryReview(reservation: OrdinaryEditReservation,
            context: P.WriteContext?, today: LocalDate): Boolean = access {
            if (reservation.sessionId != sessionId || reservation.ticketId == UUID(0, 0) ||
                context?.actorId != reservation.actorId) false
            else reserveOrdinaryReview(P.Key(reservation.organizationId, reservation.employeeId, reservation.day),
                reservation.baseRevision, reservation.statusId, context, today)
        }
        fun snapshot(key: P.Key) = access { queue.snapshot(key) }
        fun keys() = access { queue.keys() }
        fun recoveryRequests() = access { queue.recoveryRequests() }
        fun fenceCount() = access { queue.fenceCount() }
        fun claim(local: P.Observation, remote: P.Remote, baseline: P.Observation?, context: P.WriteContext?, nowMs: Long, today: LocalDate) =
            access {
                require(nowMs >= 0)
                if (hasPendingOverride(local.key) || P.plan(local, remote, baseline).operationId?.let { journal.isFenced(it) } == true) null else queue.claim(local, remote, baseline, context, nowMs, today)
            }
        fun recordFailure(claim: Q.Claim, nowMs: Long, failure: Q.Failure, sqlState: String? = null) =
            access { queue.recordFailure(claim, nowMs, failure, sqlState) }
        fun hold(claim: Q.Claim) = access { queue.hold(claim) }
        fun acknowledge(claim: Q.Claim, receipt: Q.Receipt) = access { queue.acknowledge(claim, receipt) }
        fun beginLookup(key: P.Key, entryId: UUID, context: Q.ReadContext?) = access { queue.beginLookup(key, entryId, context) }
        fun reconcile(lookup: Q.Lookup, context: Q.ReadContext?, receipt: Q.Receipt?) = access { queue.reconcile(lookup, context, receipt) }
        /** Read-only, session-bound recovery. Never transmit or infer a rollback. */
        fun beginReceiptLookup(key: P.Key, entryId: UUID, context: Q.ReadContext?) = access {
            if (hasPendingOverride(key)) null
            else queue.beginLookup(key, entryId, context)?.let { AttendanceFenceWire.ReceiptAttempt(it, sessionId) }
        }
        fun reconcileReceiptReply(attempt: AttendanceFenceWire.ReceiptAttempt, context: Q.ReadContext?,
            channel: AttendanceFenceWire.VerifiedChannel?, status: Int, contentType: String?, body: ByteArray): Boolean = access {
            if (attempt.sessionId != sessionId) false
            else queue.reconcile(attempt.lookup, context,
                if (hasPendingOverride(attempt.lookup.key)) null
                else AttendanceFenceWire.decodeReceipt(attempt, channel, status, contentType, body))
        }

        /** Isolated composition of one explicit recovery attempt with a trusted
         * transport and independent channel-evidence provider. External callbacks
         * run outside the store monitor. Neither HTTP success nor echoed fields
         * establishes authenticated/post-commit evidence by itself.
         */
        fun recoverReceipt(key: P.Key, entryId: UUID,
            readContext: () -> Q.ReadContext?,
            exchange: (ByteArray, () -> Boolean) -> ByteArray?,
            verifyChannel: (AttendanceFenceWire.ReceiptAttempt, ByteArray) -> AttendanceFenceWire.VerifiedChannel?
        ): Boolean {
            fun current(): Boolean = synchronized(owner) { owner.active === this }
            fun context(): Q.ReadContext? = try { readContext() } catch (_: Exception) { null }
            if (!current()) return false
            val before = context() ?: return false
            val attempt = synchronized(owner) {
                if (owner.active !== this) null else beginReceiptLookup(key, entryId, before)
            } ?: return false
            val request = AttendanceFenceWire.receiptRequest(attempt)
            var response: ByteArray? = null
            var channel: AttendanceFenceWire.VerifiedChannel? = null
            try {
                if (current()) {
                    val received = exchange(request, ::current)
                    if (received != null && received.size in 1..AttendanceFenceWire.MAX_BYTES && current()) {
                        response = received.copyOf()
                        // The verifier sees a copy, not the snapshot later reconciled.
                        channel = verifyChannel(attempt, response.copyOf())
                    }
                }
            } catch (_: Exception) {
                channel = null
            } finally { request.fill(0) }
            try {
                val after = if (current()) context() else null
                return synchronized(owner) {
                    if (owner.active !== this) false
                    else reconcileReceiptReply(attempt, after, channel, 200, "application/json",
                        response ?: ByteArray(0))
                }
            } finally { response?.fill(0) }
        }

        /** Signed-only recovery composition. The trusted caller supplies a
         * separately reviewed approval and fresh read scope, and must use the
         * Auth-bound signed transport. No externally manufactured channel
         * evidence is accepted by this entry point. A valid receipt advances
         * REVIEW to ACKNOWLEDGED only; independent baseline verification remains.
         */
        fun recoverSignedReceipt(key: P.Key, entryId: UUID,
            approval: AttendanceFenceWire.ReceiptApproval?,
            readContext: () -> Q.ReadContext?,
            exchange: (ByteArray, () -> Boolean) -> AttendanceReceiptClient.Result
        ): Boolean {
            if (approval == null) return false
            var signature: ByteArray? = null
            return try {
                recoverReceipt(key, entryId, readContext, { request, current ->
                    val reply = exchange(request, current) as? AttendanceReceiptClient.Result.Correlated
                    val proof = reply?.signatureBytes()
                    if (reply == null || proof == null || proof.size != 384) {
                        proof?.fill(0)
                        null
                    } else {
                        signature = proof
                        reply.responseBytes()
                    }
                }, { attempt, bytes ->
                    signature?.let { AttendanceFenceWire.verifyReceiptAttestation(attempt, approval, bytes, it) }
                })
            } finally { signature?.fill(0) }
        }
        fun beginFence(key: P.Key, entryId: UUID, context: Q.FenceContext) = access {
            // A legacy overlapping override might share the server fence identity.
            // Resolve it through its own receipt path before permitting cancellation.
            if (hasPendingOverride(key)) null else queue.beginFence(key, entryId, context, sessionId)
        }
        fun reconcileFenceCommitted(attempt: Q.FenceAttempt, context: Q.FenceContext, receipt: Q.Receipt?) = access {
            queue.reconcileFenceCommitted(attempt, context, sessionId, receipt)
        }
        fun reconcileFenced(attempt: Q.FenceAttempt, context: Q.FenceContext, proof: Q.FenceProof?,
            local: P.Observation, baseline: P.Observation, remote: P.Remote, baselineVerification: P.Evidence) = access {
            queue.reconcileFenced(attempt, context, sessionId, proof, local, baseline, remote, baselineVerification)
        }
        /** Single gateway reply entry point. Even an invalid response consumes its matching
         * attempt; a stale response cannot consume a replacement attempt. No I/O under this lock. */
        fun reconcileFenceReply(attempt: Q.FenceAttempt, context: Q.FenceContext,
            channel: AttendanceFenceWire.VerifiedChannel?, status: Int, contentType: String?, body: ByteArray,
            local: P.Observation, baseline: P.Observation, remote: P.Remote, baselineVerification: P.Evidence): Boolean = access {
            when (val reply = AttendanceFenceWire.decode(attempt, channel, status, contentType, body)) {
                is AttendanceFenceWire.Outcome.Committed -> queue.reconcileFenceCommitted(attempt, context, sessionId, reply.receipt)
                is AttendanceFenceWire.Outcome.Fenced -> queue.reconcileFenced(attempt, context, sessionId,
                    reply.proof, local, baseline, remote, baselineVerification)
                null -> queue.reconcileFenceCommitted(attempt, context, sessionId, null)
            }
        }

        private val baselineInFlight = mutableSetOf<UUID>()

        /** Complete an acknowledged ordinary operation only after independent
         * local/remote reads and a durable common-baseline write/readback.
         * The trusted adapter must bind all observations to the current account,
         * persist atomically and honor the current callback before committing.
         * No attendance overwrite, superseded revision settlement or retry.
         */
        fun completeAcknowledgedBaseline(key: P.Key, entryId: UUID,
            readContext: () -> Q.ReadContext?,
            readLocal: () -> P.Observation?,
            readRemote: () -> P.Remote?,
            persistBaseline: (P.Remote, () -> Boolean) -> Boolean,
            readBaseline: () -> P.Remote?,
            finalCheck: () -> Boolean = { true }
        ): Boolean {
            val candidate = synchronized(owner) {
                if (owner.active !== this || entryId in baselineInFlight) null
                else access {
                    if (hasPendingOverride(key)) null
                    else queue.recoveryRequests().singleOrNull {
                        it.key == key && it.entryId == entryId &&
                            it.action == Q.RecoveryAction.VERIFY_BASELINE
                    }?.also { baselineInFlight.add(entryId) }
                }
            } ?: return false
            fun current(): Boolean = synchronized(owner) {
                if (owner.active !== this) false
                else access {
                    val snapshot = queue.snapshot(key)
                    snapshot?.entryId == entryId && snapshot.state == Q.State.ACKNOWLEDGED &&
                        snapshot.acknowledgedRevision == candidate.acknowledgedRevision && !hasPendingOverride(key)
                }
            }
            try {
                val revision = candidate.acknowledgedRevision ?: return false
                val old = candidate.expectedRevision.toLongOrNull() ?: return false
                if (old !in 0 until Long.MAX_VALUE || old.toString() != candidate.expectedRevision ||
                    revision != (old + 1).toString()) return false
                val content = P.Content.Present(candidate.digest)
                fun validContext(c: Q.ReadContext?): Boolean = c != null &&
                    c.key == key && c.operationId == candidate.operationId &&
                    c.actorId == candidate.actorId && c.session == P.Evidence.CONFIRMED &&
                    c.scope == P.Evidence.CONFIRMED
                fun matches(o: P.Observation?): Boolean = o != null && o.key == key && o.content == content
                fun matchesRemote(r: P.Remote?): Boolean =
                    r != null && r.revision == revision && matches(r.observation)
                val remote: P.Remote
                val baseline: P.Remote
                val after: Q.ReadContext?
                try {
                    if (!current() || !validContext(readContext()) || !current() ||
                        !matches(readLocal()) || !current()) return false
                    val observed = readRemote() ?: return false
                    if (!matchesRemote(observed) || !current() ||
                        !validContext(readContext()) || !current()) return false
                    if (!persistBaseline(observed, ::current) || !current()) return false
                    baseline = readBaseline() ?: return false
                    if (!matchesRemote(baseline) || !current() ||
                        !matches(readLocal()) || !current()) return false
                    remote = readRemote() ?: return false
                    if (!matchesRemote(remote) || !current()) return false
                    after = readContext()
                    if (!validContext(after)) return false
                } catch (_: Exception) { return false }
                return synchronized(owner) {
                    if (owner.active !== this || !(try { finalCheck() } catch (_: Exception) { false })) false
                    else access {
                        if (hasPendingOverride(key)) false
                        else queue.removeAcknowledged(key, entryId, baseline.observation, remote, after)
                    }
                }
            } finally {
                synchronized(owner) { baselineInFlight.remove(entryId) }
            }
        }


        /** Explicit durable baseline adapter. The caller owns its lifecycle
         * and supplies independent current local/remote observations.
         * Store account must agree with the verified read context.
         */
        fun completeWithBaselineStore(key: P.Key, entryId: UUID,
            store: AttendanceBaselineStore,
            readContext: () -> Q.ReadContext?,
            readLocal: () -> P.Observation?,
            readRemote: () -> P.Remote?
        ): Boolean {
            if (store.account.organizationId != key.organizationId) return false
            return completeAcknowledgedBaseline(key,entryId,
                { readContext()?.takeIf { it.actorId == store.account.actorId } },
                readLocal,readRemote,store::persist,{ store.read(key) })
        }

        /** Session-owned baseline. The handle never escapes. Store I/O acquires
         * the owner monitor first, then the store monitor, just like close().
         * Network and local observation callbacks remain outside both monitors.
         * This ordering prevents close/persist lock inversion and prevents an
         * old session from committing after its replacement has opened.
         */
        fun completeOwnedBaseline(key: P.Key, entryId: UUID,
            readContext: () -> Q.ReadContext?,
            readLocal: () -> P.Observation?,
            readRemote: () -> P.Remote?,
            finalCheck: () -> Boolean = { true }
        ): Boolean {
            val store = synchronized(owner) {
                if (owner.active === this) baseline else null
            } ?: return false
            if (store.account.organizationId != key.organizationId) return false
            return completeAcknowledgedBaseline(key,entryId,
                { readContext()?.takeIf { it.actorId == store.account.actorId } },
                readLocal, readRemote,
                { value, current -> synchronized(owner) {
                    if (owner.active !== this || !current()) false
                    else store.persist(value,current)
                } },
                { synchronized(owner) {
                    if (owner.active !== this) null else store.read(key)
                } }, finalCheck)
        }


        /** Compose actual typed local and authenticated remote observations with
         * the session-owned store. Readers must be supplied by the trusted
         * isolated composition; this is not a production authentication boundary.
         * Local versions and remote revisions are distinct counters.
         */
        fun completeMappedBaseline(key: P.Key, entryId: UUID, sourceLineage: UUID,
            readContext: () -> Q.ReadContext?,
            readLocal: (() -> Boolean) -> com.altamam.app.data.local.MappedLocalAttendance?,
            readRemote: (() -> Boolean) -> BaselineAttendanceObserved?,
            finalCheck: () -> Boolean = { true }
        ): Boolean {
            if (sourceLineage == UUID(0,0)) return false
            val candidate = synchronized(owner) {
                if (owner.active !== this || baseline?.account?.organizationId != key.organizationId) null
                else access {
                    queue.recoveryRequests().singleOrNull {
                        it.key == key && it.entryId == entryId &&
                            it.action == Q.RecoveryAction.VERIFY_BASELINE
                    }
                }
            } ?: return false
            val actor = candidate.actorId ?: return false
            if (baseline?.account?.actorId != actor) return false
            fun current(): Boolean = synchronized(owner) {
                if (owner.active !== this) false
                else access {
                    val snapshot = queue.snapshot(key)
                    snapshot?.entryId == entryId && snapshot.state == Q.State.ACKNOWLEDGED &&
                        snapshot.acknowledgedRevision == candidate.acknowledgedRevision &&
                        !hasPendingOverride(key)
                }
            }
            var localVersion: Long? = null
            var remoteReads = 0
            fun localObservation(): P.Observation? {
                val row = if (current()) readLocal(::current) else null
                if (row == null || !current() || row.organizationId != key.organizationId ||
                    row.sourceLineage != sourceLineage || row.employeeId != key.employeeId ||
                    row.day != key.officialDate || row.statusId == UUID(0,0) || row.localVersion <= 0 ||
                    (localVersion != null && row.localVersion != localVersion)) return null
                localVersion = row.localVersion
                return P.Observation(key,P.statusDigest(row.statusId))
            }
            return completeOwnedBaseline(key,entryId,
                {
                    // Recheck local data after the second remote read too. This is
                    // still a point-in-time comparison, not a cross-database transaction.
                    if (!current() || (remoteReads >= 2 &&
                        localObservation()?.content != P.Content.Present(candidate.digest))) null
                    else readContext()
                }, ::localObservation, {
                    val row = if (current()) readRemote(::current) else null
                    if (row == null || !current() || row.organizationId != key.organizationId ||
                        row.actorId != actor || row.sessionId != sessionId ||
                        row.employeeId != key.employeeId || row.day != key.officialDate ||
                        row.statusId == UUID(0,0) || row.revision <= 0) null
                    else {
                        remoteReads++
                        P.Remote(P.Observation(key,P.statusDigest(row.statusId)),row.revision.toString())
                    }
                }, finalCheck)
        }

        /** Fresh Auth-scope composition. No caller-supplied CONFIRMED flags.
         * Scope observations must originate in the trusted Auth reader. The
         * latest observation must remain current at final queue removal.
         */
        fun completeAuthenticatedMappedBaseline(key: P.Key, entryId: UUID, sourceLineage: UUID,
            readScope: (() -> Boolean) -> BaselineScopeObserved?,
            readLocal: (() -> Boolean) -> com.altamam.app.data.local.MappedLocalAttendance?,
            readRemote: (() -> Boolean) -> BaselineAttendanceObserved?
        ): Boolean {
            val candidate = synchronized(owner) {
                if (owner.active !== this || baseline?.account?.organizationId != key.organizationId) null
                else access { queue.recoveryRequests().singleOrNull {
                    it.key == key && it.entryId == entryId && it.action == Q.RecoveryAction.VERIFY_BASELINE
                } }
            } ?: return false
            val actor = candidate.actorId ?: return false
            fun current(): Boolean = synchronized(owner) {
                if (owner.active !== this) false
                else access {
                    val snapshot = queue.snapshot(key)
                    snapshot?.entryId == entryId && snapshot.state == Q.State.ACKNOWLEDGED &&
                        snapshot.acknowledgedRevision == candidate.acknowledgedRevision && !hasPendingOverride(key)
                }
            }
            var latest: BaselineScopeObserved? = null
            return completeMappedBaseline(key,entryId,sourceLineage,{
                latest = null
                val proof = if (current()) readScope(::current) else null
                if (proof == null || !current() || !proof.isCurrent() ||
                    proof.organizationId != key.organizationId || proof.actorId != actor ||
                    proof.sessionId != sessionId || proof.employeeId != key.employeeId ||
                    proof.day != key.officialDate) null
                else {
                    latest = proof
                    Q.ReadContext(key,candidate.operationId,actor,P.Evidence.CONFIRMED,P.Evidence.CONFIRMED)
                }
            },readLocal,readRemote,{ latest?.isCurrent() == true })
        }

        fun removeTerminal(key: P.Key, entryId: UUID) = access { queue.removeTerminal(key, entryId) }
        fun removeAcknowledged(key: P.Key, entryId: UUID, baseline: P.Observation, remote: P.Remote, context: Q.ReadContext?) =
            access { queue.removeAcknowledged(key, entryId, baseline, remote, context) }
        fun removeSupersededAcknowledged(key: P.Key, entryId: UUID, local: P.Observation,
            baseline: P.Observation, remote: P.Remote, context: Q.ReadContext?,
            baselineVerification: P.Evidence, explicitlyConfirmed: Boolean) = access {
            queue.removeSupersededAcknowledged(key, entryId, local, baseline, remote, context,
                baselineVerification, explicitlyConfirmed)
        }
        // Even an acknowledged queue entry must first finish its existing baseline/removal contract.
        fun reserveOverride(request: O.FinalRequest, context: P.WriteContext?, today: LocalDate) = access {
            if (queue.snapshot(request.proposal.key) != null || queue.isFenced(request.operationId)) null else journal.reserve(request, context, today)
        }
        fun pendingOverrides() = access { journal.pendingRequests() }
        fun overrideUsage() = access { journal.usage() }
        fun beginOverrideLookup(operationId: String, context: Q.ReadContext) = access { journal.beginLookup(operationId, context) }
        fun reconcileOverride(lookup: ConfirmedOverrideJournal.Lookup, receipt: Q.Receipt?, context: Q.ReadContext,
            settlement: ConfirmedOverrideJournal.Settlement? = null) =
            access { journal.reconcile(lookup, receipt, context, settlement) }
        fun beginOverrideFence(operationId: String, context: Q.FenceContext) = access { journal.beginFence(operationId, context) }
        fun reconcileOverrideFenced(attempt: ConfirmedOverrideJournal.FenceAttempt, context: Q.FenceContext,
            proof: ConfirmedOverrideJournal.FenceProof?, settlement: ConfirmedOverrideJournal.Settlement?) = access {
            journal.reconcileFenced(attempt, context, proof, settlement)
        }
        fun reconcileOverrideFenceReply(attempt: ConfirmedOverrideJournal.FenceAttempt, context: Q.FenceContext,
            channel: AttendanceFenceWire.VerifiedChannel?, status: Int, contentType: String?, body: ByteArray,
            settlement: ConfirmedOverrideJournal.Settlement?) = access {
            when (val reply = AttendanceFenceWire.decodeOverride(attempt,channel,status,contentType,body)) {
                is AttendanceFenceWire.OverrideOutcome.Committed -> journal.reconcileFenceCommitted(attempt,context,reply.receipt,settlement)
                is AttendanceFenceWire.OverrideOutcome.Fenced -> journal.reconcileFenced(attempt,context,reply.proof,settlement)
                null -> journal.reconcileFenced(attempt,context,null,null)
            }
        }
        /** Called by the future transport on loss of verified connectivity or session evidence.
         * Invalidate owned stores and outstanding attempts. No automatic resend.
         * A delayed event cannot invalidate a replacement session. The adapter must cancel
         * its own I/O and perform fresh authentication before opening another session. */
        fun connectionLost(): Boolean = synchronized(owner) {
            if (owner.active !== this) false
            else access {
                queue.quarantineInterruptedSends()
                owner.close()
                true
            }
        }
        override fun close() = synchronized(owner) { if (owner.active === this) owner.close() }
        override fun toString() = "AttendanceMutationSession(redacted)"
    }

    companion object {
        internal fun forTest(root: File, keys: SyncQueueKeyStore.KeyBackend) =
            AttendanceMutationSession(SyncQueueKeyStore.forTest(root, keys), OverrideJournalKeyStore.forTest(root, keys))
    }
}
