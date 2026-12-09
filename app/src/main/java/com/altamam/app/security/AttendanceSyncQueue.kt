package com.altamam.app.security

import java.util.UUID
import java.io.File
import com.altamam.app.security.AttendanceSyncPreflight as Policy

/** Disconnected upload preflight with optional durable checkpoint. Not an integrated outbox or authorization boundary.
 * Caller must eventually persist operations atomically with local changes, verify server receipts,
 * enforce permissions/month closure on the server and use a monotonic clock.
 */
internal class AttendanceSyncQueue private constructor(private val capacity: Int, private val store: SyncQueueCheckpoint?, private val account: AccountScope? = null) : AutoCloseable {
    constructor(capacity: Int = 256) : this(capacity, null)
    /** Installation-local partition; caller must derive this from a verified current session. */
    data class AccountScope(val organizationId: UUID, val actorId: UUID) {
        init { require(organizationId != UUID(0, 0) && actorId != UUID(0, 0)) }
        override fun toString() = "SyncAccountScope(redacted)"
    }
    private var usable = true
    private fun ensureUsable() = check(usable) { "Sync queue unavailable" }
    private fun persist() {
        try {
            store?.save(entries.map { (key, e) -> SyncQueueCheckpoint.Record(key, e.entryId, e.operationId, e.revision, e.digest, e.state, e.attempts, e.acknowledgedRevision, e.actorId) }, fences.values.toList())
        } catch (failure: Throwable) {
            usable = false // Disk may contain either generation; reopen and reconcile, never continue in memory.
            throw failure
        }
    }
    @Synchronized
    override fun close() {
        usable = false
        store?.close()
    }
    private fun restore(nowMs: Long) {
        require(nowMs >= 0)
        val checkpoint = checkNotNull(store).load()
        val records = checkpoint.records
        check(checkpoint.fences.all { account != null && it.organizationId == account.organizationId && it.actorId == account.actorId }) {
            "Fence checkpoint account mismatch"
        }
        checkpoint.fences.forEach { check(fences.put(it.operationId, it) == null) }
        check(records.size <= capacity) { "Sync checkpoint exceeds capacity" }
        check(account == null || records.all { r ->
            r.key.organizationId == account.organizationId &&
                (r.actorId == account.actorId || (r.actorId == null && r.attempts == 0))
        }) { "Sync checkpoint account mismatch" }
        for (r in records) {
            // A crashed in-flight operation may already have committed remotely.
            val incompatible = account != null && (!validExpectedRevision(r.revision) ||
                (r.state == State.ACKNOWLEDGED && !exactNextRevision(r.revision, r.acknowledgedRevision)))
            val state = if (r.state == State.IN_FLIGHT || incompatible) State.REVIEW else r.state
            // Monotonic timestamps are not comparable after a reboot. Restart the full delay.
            val delay = if (state == State.WAITING && r.attempts > 0) 2000L shl (r.attempts - 1) else 0L
            val ready = nowMs.coerceAtMost(Long.MAX_VALUE - delay) + delay
            check(entries.put(r.key, Entry(r.entryId, r.operationId, r.revision, r.digest, state, r.attempts, ready, acknowledgedRevision = r.acknowledgedRevision.takeIf { state == State.ACKNOWLEDGED }, actorId = r.actorId)) == null)
        }
        persist() // Recovery transitions must be durable before returning the queue.
    }
    init { require(capacity in 1..1024) }
    enum class State { WAITING, IN_FLIGHT, REVIEW, ACKNOWLEDGED }
    /** Evidence must come from the trusted future adapter for this exact claim, not HTTP status alone. */
    enum class Failure { NOT_SENT, VERIFIED_ROLLBACK, INDETERMINATE, REJECTED }
    enum class Enqueue { ADDED, ALREADY_PENDING, CONFLICT, NOT_CANDIDATE, FULL, FENCED }
    class Snapshot internal constructor(val entryId: UUID, val state: State, val attempts: Int, val readyAtMs: Long, val acknowledgedRevision: String?) {
        override fun toString() = "SyncSnapshot($state, attempts=$attempts)"
    }
    class Claim internal constructor(val key: Policy.Key, val operationId: String, val expectedRevision: String,
                                     val digest: String, val actorId: UUID, internal val lease: UUID) {
        override fun toString() = "SyncClaim(redacted)"
    }
    /** Untrusted until future transport verifies the server response and authenticated scope. */
    class Receipt(val key: Policy.Key, val operationId: String, val content: Policy.Content.Present, val revision: String,
                  val actorId: UUID, val expectedRevision: String, val verification: Policy.Evidence) {
        override fun toString() = "SyncReceipt(redacted)"
    }
    /** Fresh authenticated read evidence from the future adapter, not from editable UI metadata. */
    class ReadContext(val key: Policy.Key, val operationId: String, val actorId: UUID,
                      val session: Policy.Evidence, val scope: Policy.Evidence) {
        override fun toString() = "SyncReadContext(redacted)"
    }
    /** Read-only lookup of an exact attempted mutation. Nonce is process-local and single-use. */
    class Lookup internal constructor(val key: Policy.Key, val entryId: UUID, val operationId: String,
                                      val expectedRevision: String, val digest: String, val actorId: UUID,
                                      internal val nonce: UUID) {
        override fun toString() = "SyncLookup(redacted)"
    }
    /** Explicit cancellation request, distinct from a read-only receipt lookup. The adapter must
     * bind transport and a post-COMMIT response to this exact session and attempt. */
    class FenceAttempt internal constructor(internal val lookup: Lookup, val sessionId: UUID) {
        val key get() = lookup.key
        val operationId get() = lookup.operationId
        val expectedRevision get() = lookup.expectedRevision
        val digest get() = lookup.digest
        val actorId get() = lookup.actorId
        override fun toString() = "SyncFenceAttempt(redacted)"
    }
    class FenceContext(val read: ReadContext, val sessionId: UUID, val explicitlyConfirmed: Boolean) {
        override fun toString() = "SyncFenceContext(redacted)"
    }
    /** Exact fenced result from the trusted adapter AFTER server COMMIT, not a HTTP error,
     * missing receipt, or locally manufactured cancellation. */
    class FenceProof(val key: Policy.Key, val operationId: String, val expectedRevision: String,
                     val digest: String, val actorId: UUID, val verification: Policy.Evidence) {
        override fun toString() = "SyncFenceProof(redacted)"
    }
    /** Read-only restart recovery metadata. A missing actor is not inferred from the current session.
     * No claim, payload or permission to send is returned. */
    enum class RecoveryAction { DISCARD_UNATTEMPTED, LOOKUP_RECEIPT, VERIFY_BASELINE, IDENTITY_UNAVAILABLE }
    class RecoveryRequest internal constructor(val key: Policy.Key, val entryId: UUID,
        val operationId: String, val expectedRevision: String, val digest: String,
        val actorId: UUID?, val attempts: Int, val acknowledgedRevision: String?, val action: RecoveryAction) {
        override fun toString() = "SyncRecoveryRequest($action, redacted)"
    }
    @Synchronized
    fun recoveryRequests(): List<RecoveryRequest> {
        ensureUsable()
        return entries.mapNotNull { (key, e) ->
            val action = when (e.state) {
                State.REVIEW -> when {
                    e.attempts == 0 -> RecoveryAction.DISCARD_UNATTEMPTED
                    e.actorId == null -> RecoveryAction.IDENTITY_UNAVAILABLE
                    else -> RecoveryAction.LOOKUP_RECEIPT
                }
                State.ACKNOWLEDGED -> if (e.actorId == null) RecoveryAction.IDENTITY_UNAVAILABLE else RecoveryAction.VERIFY_BASELINE
                else -> return@mapNotNull null
            }
            RecoveryRequest(key, e.entryId, e.operationId, e.revision, e.digest, e.actorId,
                e.attempts, e.acknowledgedRevision, action)
        }
    }
    private class Entry(val entryId: UUID, val operationId: String, val revision: String, val digest: String,
                        var state: State = State.WAITING, var attempts: Int = 0, var readyAtMs: Long = 0,
                        var lease: UUID? = null, var claimedAtMs: Long = 0, var acknowledgedRevision: String? = null,
                        var actorId: UUID? = null, var lookupNonce: UUID? = null, var fenceNonce: UUID? = null)
    private val entries = mutableMapOf<Policy.Key, Entry>()
    private val fences = mutableMapOf<String, SyncQueueCheckpoint.FenceRecord>()
    @Synchronized
    internal fun isFenced(operationId: String): Boolean {
        ensureUsable()
        return operationId in fences
    }
    @Synchronized
    internal fun fenceCount(): Int {
        ensureUsable()
        return fences.size
    }

    @Synchronized
    fun enqueue(local: Policy.Observation, remote: Policy.Remote, baseline: Policy.Observation?): Enqueue {
        ensureUsable()
        if (account != null && local.key.organizationId != account.organizationId) return Enqueue.NOT_CANDIDATE
        val plan = Policy.plan(local, remote, baseline)
        if (plan.decision != Policy.Decision.UPLOAD_CANDIDATE) return Enqueue.NOT_CANDIDATE
        val id = checkNotNull(plan.operationId)
        // Scoped queues speak the PostgreSQL bigint compare-and-set contract only.
        if (account != null && !validExpectedRevision(plan.expectedRemoteRevision)) return Enqueue.NOT_CANDIDATE
        if (isFenced(id)) return Enqueue.FENCED
        val previous = entries[local.key]
        if (previous != null) return if (previous.operationId == id) Enqueue.ALREADY_PENDING else Enqueue.CONFLICT
        if (entries.size >= capacity) return Enqueue.FULL
        entries[local.key] = Entry(UUID.randomUUID(), id, checkNotNull(plan.expectedRemoteRevision),
            (local.content as Policy.Content.Present).digest)
        persist()
        return Enqueue.ADDED
    }

    /** Reserve a single explicitly reviewed ordinary edit in the durable recovery queue
     * BEFORE any future transport can send it. Treat even a crash before transmission
     * as uncertain: no WAITING entry, retry, or inferred rollback is created.
     * A successful reservation is only recovery metadata, not permission to send.
     * The trusted future adapter must bind the exact reviewed ticket and verified session.
     */
    @Synchronized
    internal fun reserveOrdinaryReview(key: Policy.Key, baseRevision: Long, statusId: UUID,
        context: Policy.WriteContext?, officialToday: java.time.LocalDate): Boolean {
        ensureUsable()
        val scope = account ?: return false
        if (store == null || key.organizationId != scope.organizationId ||
            context?.actorId != scope.actorId || key.officialDate != officialToday ||
            baseRevision !in 0 until Long.MAX_VALUE || statusId == UUID(0, 0)) return false
        val revision = baseRevision.toString()
        val digest = Policy.statusDigest(statusId).digest
        val operation = Policy.operationId(key, revision, digest)
        if (Policy.writeDecision(key, operation, context, officialToday) != Policy.WriteDecision.ELIGIBLE ||
            entries.containsKey(key) || isFenced(operation) || entries.size >= capacity) return false
        entries[key] = Entry(UUID.randomUUID(), operation, revision, digest,
            state = State.REVIEW, attempts = 1, actorId = scope.actorId)
        persist()
        return true
    }

    @Synchronized
    fun snapshot(key: Policy.Key): Snapshot? {
        ensureUsable()
        return entries[key]?.let { Snapshot(it.entryId, it.state, it.attempts, it.readyAtMs, it.acknowledgedRevision) }
    }

    @Synchronized
    fun keys(): List<Policy.Key> {
        ensureUsable()
        return entries.keys.toList()
    }

    /** Older coordinators allowed overlapping reservations. Stop unattended retries permanently;
     * leave receipt lookup and existing terminal-removal rules intact. Called before session publication. */
    @Synchronized
    internal fun quarantineOverlap(key: Policy.Key) {
        ensureUsable()
        val e = entries[key] ?: return
        if (e.state == State.WAITING) {
            e.state = State.REVIEW
            persist()
        }
    }

    /** Connection loss is not proof of rollback. Persist uncertain sends for review
     * before closing the owning session. */
    @Synchronized
    internal fun quarantineInterruptedSends() {
        ensureUsable()
        var changed = false
        for (e in entries.values) {
            e.lookupNonce = null
            e.fenceNonce = null
            if (e.state == State.IN_FLIGHT) {
                e.lease = null
                e.state = State.REVIEW
                changed = true
            }
        }
        if (changed) persist()
    }

    /** Fresh observations and a caller-supplied permission/closure preflight are required at each attempt.
     * If the server may have committed a previous attempt, a changed revision requires reconciliation,
     * never a new operation ID or blind overwrite.
     */
    @Synchronized
    fun claim(local: Policy.Observation, remote: Policy.Remote, baseline: Policy.Observation?,
              context: Policy.WriteContext?, nowMs: Long, officialToday: java.time.LocalDate): Claim? {
        ensureUsable()
        require(nowMs >= 0)
        if (account != null && (local.key.organizationId != account.organizationId ||
                context?.actorId != account.actorId)) return null
        val e = entries[local.key] ?: return null
        if (e.state != State.WAITING || nowMs < e.readyAtMs) return null
        if (e.actorId != null && context?.actorId != e.actorId) return null
        val plan = Policy.plan(local, remote, baseline)
        val permission = Policy.writeDecision(local.key, e.operationId, context, officialToday)
        if (permission == Policy.WriteDecision.REVIEW || (plan.decision != Policy.Decision.WAIT &&
                (plan.decision != Policy.Decision.UPLOAD_CANDIDATE || plan.operationId != e.operationId))) {
            e.state = State.REVIEW
            persist()
            return null
        }
        if (permission == Policy.WriteDecision.WAIT || plan.decision == Policy.Decision.WAIT) return null
        val actor = checkNotNull(context).actorId
        e.actorId = actor
        e.attempts++
        e.state = State.IN_FLIGHT
        val lease = UUID.randomUUID()
        e.lease = lease
        e.claimedAtMs = nowMs
        persist()
        return Claim(local.key, e.operationId, e.revision, e.digest, actor, lease)
    }

    private fun current(claim: Claim): Entry? {
        ensureUsable()
        return entries[claim.key]?.takeIf {
        it.state == State.IN_FLIGHT && it.lease == claim.lease && it.operationId == claim.operationId &&
            it.revision == claim.expectedRevision && it.digest == claim.digest && it.actorId == claim.actorId
        }
    }

    /** Only a proven pre-send failure or a verified transient rollback can be retried.
     * Timeout, lost response, malformed receipt and uncertain commit must be INDETERMINATE.
     * The adapter must bind evidence to this exact claim; this queue cannot authenticate it.
     * No automatic network I/O; claim rechecks fresh evidence and the same operation ID.
     */
    @Synchronized
    fun recordFailure(claim: Claim, nowMs: Long, failure: Failure, sqlState: String? = null): Boolean {
        ensureUsable()
        require(nowMs >= 0)
        val e = current(claim) ?: return false
        if (nowMs < e.claimedAtMs) return false
        e.lease = null
        val retryable = when (failure) {
            Failure.NOT_SENT -> sqlState == null
            Failure.VERIFIED_ROLLBACK -> sqlState in setOf("55P03", "40001", "40P01")
            Failure.INDETERMINATE, Failure.REJECTED -> false
        }
        if (!retryable || e.attempts >= MAX_ATTEMPTS) e.state = State.REVIEW
        else {
            val delay = 2000L shl (e.attempts - 1)
            e.readyAtMs = nowMs.coerceAtMost(Long.MAX_VALUE - delay) + delay
            e.state = State.WAITING
        }
        persist()
        return true
    }

    @Synchronized
    fun hold(claim: Claim): Boolean {
        val e = current(claim) ?: return false
        e.lease = null
        e.state = State.REVIEW
        persist()
        return true
    }

    private fun receiptMatches(key: Policy.Key, e: Entry, receipt: Receipt): Boolean =
        e.actorId != null && receipt.actorId == e.actorId && receipt.verification == Policy.Evidence.CONFIRMED &&
            receipt.key == key && receipt.operationId == e.operationId && receipt.content.digest == e.digest &&
            receipt.expectedRevision == e.revision && receipt.revision != e.revision &&
            receipt.revision.length in 1..256 && receipt.revision.all { it.code in 33..126 } &&
            (account == null || exactNextRevision(e.revision, receipt.revision))

    /** Adapter must verify authenticated server receipt for this exact mutation. */
    @Synchronized
    fun acknowledge(claim: Claim, receipt: Receipt): Boolean {
        val e = current(claim) ?: return false
        val valid = receiptMatches(claim.key, e, receipt)
        e.lease = null
        e.acknowledgedRevision = if (valid) receipt.revision else null
        e.state = if (valid) State.ACKNOWLEDGED else State.REVIEW
        persist()
        return valid
    }

    private fun canRead(key: Policy.Key, e: Entry, context: ReadContext?): Boolean =
        context != null && e.actorId != null && context.actorId == e.actorId && context.key == key &&
            context.operationId == e.operationId && context.session == Policy.Evidence.CONFIRMED &&
            context.scope == Policy.Evidence.CONFIRMED

    /** No network I/O here. Never infer commit from the current attendance row or absence of a receipt. */
    @Synchronized
    fun beginLookup(key: Policy.Key, entryId: UUID, context: ReadContext?): Lookup? {
        ensureUsable()
        val e = entries[key] ?: return null
        if (e.entryId != entryId || e.state != State.REVIEW || e.attempts == 0 || !canRead(key, e, context)) return null
        val nonce = UUID.randomUUID()
        e.lookupNonce = nonce
        e.fenceNonce = null
        return Lookup(key, e.entryId, e.operationId, e.revision, e.digest, checkNotNull(e.actorId), nonce)
    }

    /** A missing, denied or unverifiable result remains REVIEW; no retry or discard follows.
     * Only a matching verified committed receipt can advance. A new lookup/reopen invalidates old responses.
     */
    @Synchronized
    fun reconcile(lookup: Lookup, context: ReadContext?, receipt: Receipt?): Boolean {
        ensureUsable()
        val e = entries[lookup.key] ?: return false
        if (e.state != State.REVIEW || e.entryId != lookup.entryId || e.lookupNonce != lookup.nonce ||
            e.operationId != lookup.operationId || e.revision != lookup.expectedRevision ||
            e.digest != lookup.digest || e.actorId != lookup.actorId) return false
        e.lookupNonce = null
        if (!canRead(lookup.key, e, context) || receipt == null || !receiptMatches(lookup.key, e, receipt)) return false
        e.acknowledgedRevision = receipt.revision
        e.state = State.ACKNOWLEDGED
        persist()
        return true
    }

    /** Only the account-bound coordinator may begin an explicit cancellation. A normal lookup
     * and a cancellation attempt invalidate each other; neither can authorize the other. */
    @Synchronized
    internal fun beginFence(key: Policy.Key, entryId: UUID, context: FenceContext, sessionId: UUID): FenceAttempt? {
        ensureUsable()
        val e = entries[key] ?: return null
        if (account == null || sessionId == UUID(0, 0) || context.sessionId != sessionId ||
            !context.explicitlyConfirmed || e.entryId != entryId || e.state != State.REVIEW ||
            e.attempts == 0 || !canRead(key, e, context.read) ||
            key.organizationId != account.organizationId || e.actorId != account.actorId ||
            canonicalRevision(e.revision)?.let { it < Long.MAX_VALUE } != true ||
            Policy.operationId(key, e.revision, e.digest) != e.operationId) return null
        val nonce = UUID.randomUUID()
        e.lookupNonce = null
        e.fenceNonce = nonce
        return FenceAttempt(Lookup(key, entryId, e.operationId, e.revision, e.digest,
            checkNotNull(e.actorId), nonce), sessionId)
    }

    private fun consumeFence(attempt: FenceAttempt, context: FenceContext, sessionId: UUID): Entry? {
        ensureUsable()
        val l = attempt.lookup
        val e = entries[l.key] ?: return null
        if (e.state != State.REVIEW || e.entryId != l.entryId || e.fenceNonce != l.nonce ||
            e.operationId != l.operationId || e.revision != l.expectedRevision ||
            e.digest != l.digest || e.actorId != l.actorId) return null
        e.fenceNonce = null
        return e.takeIf { account != null && account.actorId == l.actorId &&
            account.organizationId == l.key.organizationId && attempt.sessionId == sessionId &&
            context.sessionId == sessionId && context.explicitlyConfirmed && canRead(l.key, e, context.read) }
    }

    /** The server may report that commit won the race. Preserve the acknowledged entry until
     * the normal baseline contract succeeds. Enforce the server's exact bigint revision step. */
    @Synchronized
    internal fun reconcileFenceCommitted(attempt: FenceAttempt, context: FenceContext, sessionId: UUID,
                                         receipt: Receipt?): Boolean {
        val e = consumeFence(attempt, context, sessionId) ?: return false
        val expected = canonicalRevision(e.revision) ?: return false
        if (receipt == null || !receiptMatches(attempt.key, e, receipt) || expected == Long.MAX_VALUE ||
            canonicalRevision(receipt.revision) != expected + 1) return false
        e.acknowledgedRevision = receipt.revision
        e.state = State.ACKNOWLEDGED
        persist()
        return true
    }

    /** Release only with verified durable fence AND an explicitly accepted, already persisted
     * common baseline. Never edits local attendance. An absent row is valid only at revision zero.
     * On any error or restart before release, obtain a fresh attempt and server proof. */
    @Synchronized
    internal fun reconcileFenced(attempt: FenceAttempt, context: FenceContext, sessionId: UUID,
        proof: FenceProof?, local: Policy.Observation, baseline: Policy.Observation, remote: Policy.Remote,
        baselineVerification: Policy.Evidence): Boolean {
        val e = consumeFence(attempt, context, sessionId) ?: return false
        val key = attempt.key
        if (proof == null || proof.verification != Policy.Evidence.CONFIRMED || proof.key != key ||
            proof.actorId != e.actorId || proof.operationId != e.operationId || proof.digest != e.digest ||
            proof.expectedRevision != e.revision || baselineVerification != Policy.Evidence.CONFIRMED ||
            local.key != key || baseline.key != key || remote.observation.key != key ||
            local.content != baseline.content || remote.observation.content != baseline.content) return false
        val expected = canonicalRevision(e.revision) ?: return false
        val current = canonicalRevision(remote.revision) ?: return false
        if (current < expected || when (baseline.content) {
                Policy.Content.Unknown -> true
                Policy.Content.Absent -> current != 0L
                is Policy.Content.Present -> current == 0L
            }) return false
        // Save the fence and remove the pending entry in the SAME checkpoint generation.
        // No eviction: at capacity keep the REVIEW entry, even if the server already fenced it.
        val scope = account ?: return false
        if (store == null || fences.size >= SyncQueueCheckpoint.MAX_FENCES) return false
        check(fences.put(e.operationId, SyncQueueCheckpoint.FenceRecord(scope.organizationId, scope.actorId, e.operationId)) == null)
        entries.remove(key)
        persist()
        return true
    }

    /** A proposal never attempted may be discarded; an attempted mutation cannot be silently removed. */
    @Synchronized
    fun removeTerminal(key: Policy.Key, entryId: UUID): Boolean {
        ensureUsable()
        val e = entries[key] ?: return false
        if (e.entryId != entryId || e.state != State.REVIEW || e.attempts != 0) return false
        entries.remove(key)
        persist()
        return true
    }

    /** Release only after the caller supplies the matching persisted common baseline and fresh
     * remote observation. This is preflight evidence, not proof of an atomic database transaction.
     */
    @Synchronized
    fun removeAcknowledged(key: Policy.Key, entryId: UUID, baseline: Policy.Observation,
                           remote: Policy.Remote, context: ReadContext?): Boolean {
        ensureUsable()
        val e = entries[key] ?: return false
        if (e.entryId != entryId || e.state != State.ACKNOWLEDGED || !canRead(key, e, context) ||
            baseline.key != key || remote.observation.key != key ||
            baseline.content != Policy.Content.Present(e.digest) || remote.observation.content != baseline.content ||
            remote.revision == null || remote.revision != e.acknowledgedRevision) return false
        entries.remove(key)
        persist()
        return true
    }

    /** Explicit reconciliation after a committed mutation was superseded by another server edit.
     * Only the current PostgreSQL monotonic bigint revision contract is supported here.
     * The future adapter must verify and persist the current common baseline before calling;
     * neither a missing receipt nor matching content alone proves a commit. No local overwrite. */
    @Synchronized
    fun removeSupersededAcknowledged(key: Policy.Key, entryId: UUID, local: Policy.Observation,
        baseline: Policy.Observation, remote: Policy.Remote, context: ReadContext?,
        baselineVerification: Policy.Evidence, explicitlyConfirmed: Boolean): Boolean {
        ensureUsable()
        val e = entries[key] ?: return false
        if (!explicitlyConfirmed || baselineVerification != Policy.Evidence.CONFIRMED ||
            e.entryId != entryId || e.state != State.ACKNOWLEDGED || !canRead(key, e, context) ||
            local.key != key || baseline.key != key || remote.observation.key != key ||
            baseline.content !is Policy.Content.Present || local.content != baseline.content ||
            remote.observation.content != baseline.content) return false
        val expected = canonicalRevision(e.revision) ?: return false
        val acknowledged = canonicalRevision(e.acknowledgedRevision) ?: return false
        val current = canonicalRevision(remote.revision) ?: return false
        if (expected == Long.MAX_VALUE || acknowledged != expected + 1 || current <= acknowledged) return false
        entries.remove(key)
        persist()
        return true
    }

    private fun canonicalRevision(value: String?): Long? = value?.toLongOrNull()?.takeIf {
        it >= 0 && it.toString() == value
    }

    private fun validExpectedRevision(value: String?): Boolean =
        canonicalRevision(value)?.let { it < Long.MAX_VALUE } == true

    private fun exactNextRevision(expected: String, actual: String?): Boolean {
        val previous = canonicalRevision(expected) ?: return false
        return previous < Long.MAX_VALUE && canonicalRevision(actual) == previous + 1
    }

    companion object {
        const val MAX_ATTEMPTS = 5
        /** File must be in a private, existing directory. Explicit creation is separate from reopening. */
        fun durable(file: File, create: Boolean, nowMs: Long, capacity: Int = 256): AttendanceSyncQueue =
            openDurable(file, create, nowMs, capacity, null)

        /** Production integration must supply a dedicated, securely managed key. No plaintext fallback. */
        fun encryptedDurable(file: File, create: Boolean, nowMs: Long, encryptionKey: javax.crypto.SecretKey,
                             capacity: Int = 256): AttendanceSyncQueue =
            openDurable(file, create, nowMs, capacity, encryptionKey)

        /** Account-specific encrypted path; the factory must bind the key and path to this scope. */
        internal fun encryptedDurableForAccount(file: File, create: Boolean, nowMs: Long,
                                                encryptionKey: javax.crypto.SecretKey, capacity: Int,
                                                account: AccountScope): AttendanceSyncQueue =
            openDurable(file, create, nowMs, capacity, encryptionKey, account)

        private fun openDurable(file: File, create: Boolean, nowMs: Long, capacity: Int,
                                encryptionKey: javax.crypto.SecretKey?, account: AccountScope? = null): AttendanceSyncQueue {
            require(capacity in 1..1024 && nowMs >= 0)
            val store = SyncQueueCheckpoint(file, encryptionKey)
            try {
                val queue = AttendanceSyncQueue(capacity, store, account)
                if (create) { check(!store.exists()) { "Sync checkpoint already exists" }; queue.persist() }
                else queue.restore(nowMs)
                return queue
            } catch (failure: Throwable) {
                store.close()
                throw failure
            }
        }
    }
}
