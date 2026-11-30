package com.altamam.app.security

import java.io.*
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.LocalDate
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import com.altamam.app.security.AttendanceOverridePreflight as O
import com.altamam.app.security.AttendanceSyncPreflight as P
import com.altamam.app.security.AttendanceSyncQueue as Q

/** Experimental journal: requires a verified session adapter, private no-backup directory,
 * dedicated stable key and one canonical file per account. Never sends network requests. */
internal class ConfirmedOverrideJournal(file: File, private val secret: SecretKey,
    private val account: Q.AccountScope, create: Boolean) : AutoCloseable {
    private val target = file.canonicalFile
    private val folder = requireNotNull(target.parentFile)
    private val owner: RandomAccessFile
    private val lock: java.nio.channels.FileLock
    private var closed = false
    private var usable = true
    private enum class Terminal { PENDING, COMMITTED, FENCED }
    private data class Record(val p: O.Proposal, val expected: Long, val terminal: Terminal) {
        init { require(expected > p.baseRevision && expected < Long.MAX_VALUE) }
        val confirmed get() = terminal != Terminal.PENDING
        val content = P.statusDigest(p.statusId)
        val operation = P.operationId(p.key, expected.toString(), content.digest)
        override fun toString() = "OverrideRecord(redacted)"
    }
    private var records = emptyList<Record>()
    private val lookups = mutableMapOf<String, Lookup>()
    private val fences = mutableMapOf<String, FenceAttempt>()
    class Lookup internal constructor(val key: P.Key, val operationId: String, val expectedRevision: String,
        val content: P.Content.Present, val actorId: UUID, internal val sessionId: UUID) {
        override fun toString() = "OverrideLookup(redacted)"
    }
    init {
        require(folder.isDirectory && target.name.endsWith(".override") && secret.algorithm.equals("AES", true))
        owner = RandomAccessFile(File(folder, target.name + ".lock"), "rw")
        try { lock = checkNotNull(owner.channel.tryLock()) } catch (e: Throwable) { owner.close(); throw e }
        try { if (create) { check(!target.exists()); persist(emptyList()) } else records = load() }
        catch (e: Throwable) { close(); throw e }
    }
    private fun ensureUsable() = check(usable && !closed) { "Override journal unavailable" }
    private fun scoped(p: O.Proposal) = p.actorId == account.actorId && p.key.organizationId == account.organizationId
    /** Persist before exposing the request; a crash before sending also leaves an uncertain result. */
    @Synchronized fun reserve(request: O.FinalRequest, currentSessionId: UUID,
        context: P.WriteContext?, today: LocalDate): O.FinalRequest? {
        ensureUsable()
        val p = request.proposal
        if (!scoped(p) || p.sessionId != currentSessionId || p.key.officialDate != today ||
            context?.actorId != p.actorId || P.writeDecision(p.key, request.operationId, context, today) != P.WriteDecision.ELIGIBLE ||
            records.size >= CAPACITY || records.any { it.operation == request.operationId || it.p.ticketId == p.ticketId ||
                (!it.confirmed && it.p.key == p.key) }) return null
        persist(records + Record(p, request.expectedRevision, Terminal.PENDING))
        return request
    }
    private fun readAllowed(r: Record, context: Q.ReadContext, sessionId: UUID) =
        sessionId != UUID(0,0) && context.actorId == account.actorId && context.key == r.p.key &&
            context.operationId == r.operation && context.session == P.Evidence.CONFIRMED && context.scope == P.Evidence.CONFIRMED
    @Synchronized fun beginLookup(operationId: String, context: Q.ReadContext, currentSessionId: UUID): Lookup? {
        ensureUsable()
        val r = records.singleOrNull { it.operation == operationId && !it.confirmed } ?: return null
        if (!readAllowed(r, context, currentSessionId)) return null
        fences.remove(operationId)
        return Lookup(r.p.key, r.operation, r.expected.toString(), r.content, account.actorId, currentSessionId)
            .also { lookups[operationId] = it }
    }
    /** The future trusted adapter must verify the fresh server observation and durably persist
     * the common baseline before supplying this evidence. This type is not authentication.
     * Supersession requires explicit review; neither receipt alone nor matching content is enough. */
    class Settlement(val local: P.Observation, val baseline: P.Observation, val remote: P.Remote,
        val baselineVerification: P.Evidence, val explicitlyConfirmed: Boolean) {
        override fun toString() = "OverrideSettlement(redacted)"
    }
    @Synchronized fun reconcile(lookup: Lookup, receipt: Q.Receipt?, context: Q.ReadContext,
        currentSessionId: UUID, settlement: Settlement? = null): Boolean {
        ensureUsable()
        if (lookups[lookup.operationId] !== lookup) return false
        lookups.remove(lookup.operationId)
        val r = records.singleOrNull { it.operation == lookup.operationId && !it.confirmed } ?: return false
        if (lookup.sessionId != currentSessionId || !readAllowed(r, context, currentSessionId) || receipt == null ||
            receipt.verification != P.Evidence.CONFIRMED || receipt.actorId != account.actorId ||
            receipt.key != r.p.key || receipt.operationId != r.operation || receipt.content != r.content ||
            receipt.expectedRevision != r.expected.toString() || receipt.revision != (r.expected + 1).toString()) return false
        // No state change until both commit and durable common baseline are established.
        val s = settlement ?: return false
        if (s.baselineVerification != P.Evidence.CONFIRMED || s.local.key != r.p.key ||
            s.baseline.key != r.p.key || s.remote.observation.key != r.p.key ||
            s.baseline.content !is P.Content.Present || s.local.content != s.baseline.content ||
            s.remote.observation.content != s.baseline.content) return false
        val current = s.remote.revision?.toLongOrNull()?.takeIf { it >= 0 && it.toString() == s.remote.revision }
            ?: return false
        val committed = r.expected + 1
        if (current < committed || (current == committed && s.baseline.content != r.content) ||
            (current > committed && !s.explicitlyConfirmed)) return false
        persist(records.map { if (it === r) it.copy(terminal = Terminal.COMMITTED) else it })
        return true
    }
    /** The adapter must authenticate this exact attempt and the post-COMMIT server reply.
     * Original ticket identity survives process restart; this is not a sendable edit. */
    class FenceAttempt internal constructor(val key: P.Key, val operationId: String,
        val expectedRevision: String, val content: P.Content.Present, val actorId: UUID,
        val originalSessionId: UUID, val ticketId: UUID, val statusId: UUID, val baseRevision: Long,
        val sessionId: UUID, val nonce: UUID) {
        override fun toString() = "OverrideFenceAttempt(redacted)"
    }
    class FenceProof(val key: P.Key, val operationId: String, val expectedRevision: String,
        val content: P.Content.Present, val actorId: UUID, val originalSessionId: UUID,
        val ticketId: UUID, val sessionId: UUID, val nonce: UUID, val verification: P.Evidence) {
        override fun toString() = "OverrideFenceProof(redacted)"
    }
    @Synchronized fun beginFence(operationId: String, context: Q.FenceContext, sessionId: UUID): FenceAttempt? {
        ensureUsable()
        val r = records.singleOrNull { it.operation == operationId && !it.confirmed } ?: return null
        if (!context.explicitlyConfirmed || context.sessionId != sessionId || !readAllowed(r, context.read, sessionId)) return null
        lookups.remove(operationId)
        return FenceAttempt(r.p.key, r.operation, r.expected.toString(), r.content, account.actorId,
            r.p.sessionId, r.p.ticketId, r.p.statusId, r.p.baseRevision, sessionId, UUID.randomUUID())
            .also { fences[operationId] = it }
    }
    @Synchronized fun reconcileFenced(attempt: FenceAttempt, context: Q.FenceContext, sessionId: UUID,
        proof: FenceProof?, settlement: Settlement?): Boolean {
        ensureUsable()
        if (fences[attempt.operationId] !== attempt) return false
        fences.remove(attempt.operationId)
        val r = records.singleOrNull { it.operation == attempt.operationId && !it.confirmed } ?: return false
        if (!context.explicitlyConfirmed || context.sessionId != sessionId || attempt.sessionId != sessionId ||
            !readAllowed(r, context.read, sessionId) || proof == null || proof.verification != P.Evidence.CONFIRMED ||
            proof.key != r.p.key || proof.operationId != r.operation || proof.expectedRevision != r.expected.toString() ||
            proof.content != r.content || proof.actorId != account.actorId || proof.originalSessionId != r.p.sessionId ||
            proof.ticketId != r.p.ticketId || proof.sessionId != sessionId || proof.nonce != attempt.nonce) return false
        val s = settlement ?: return false
        if (s.baselineVerification != P.Evidence.CONFIRMED || s.local.key != r.p.key ||
            s.baseline.key != r.p.key || s.remote.observation.key != r.p.key ||
            s.baseline.content !is P.Content.Present || s.local.content != s.baseline.content ||
            s.remote.observation.content != s.baseline.content) return false
        val revision = s.remote.revision?.toLongOrNull()?.takeIf { it.toString() == s.remote.revision } ?: return false
        if (revision < r.expected || (revision > r.expected && !s.explicitlyConfirmed)) return false
        // Terminal proof and release are one durable encrypted generation. Never evict.
        persist(records.map { if (it === r) it.copy(terminal = Terminal.FENCED) else it })
        return true
    }
    /** A fence request may discover an already committed override. Consume the exact
     * live attempt, then apply the existing receipt and durable-baseline checks. */
    @Synchronized fun reconcileFenceCommitted(attempt: FenceAttempt, context: Q.FenceContext,
        sessionId: UUID, receipt: Q.Receipt?, settlement: Settlement?): Boolean {
        ensureUsable()
        if (fences[attempt.operationId] !== attempt) return false
        fences.remove(attempt.operationId)
        val r = records.singleOrNull { it.operation == attempt.operationId && !it.confirmed } ?: return false
        if (!context.explicitlyConfirmed || context.sessionId != sessionId || attempt.sessionId != sessionId ||
            !readAllowed(r, context.read, sessionId) || receipt == null) return false
        val lookup = Lookup(r.p.key,r.operation,r.expected.toString(),r.content,account.actorId,sessionId)
        lookups[r.operation] = lookup
        return reconcile(lookup,receipt,context.read,sessionId,settlement)
    }
    @Synchronized fun isFenced(operationId: String): Boolean {
        ensureUsable()
        return records.any { it.operation == operationId && it.terminal == Terminal.FENCED }
    }
    /** Scoped metadata for preparing a fresh read context after process restart; not a sendable request. */
    class Pending internal constructor(val key: P.Key, val operationId: String, val expectedRevision: String,
        val content: P.Content.Present, val actorId: UUID, val ticketId: UUID, val originalSessionId: UUID,
        val statusId: UUID, val baseRevision: Long) {
        override fun toString() = "PendingOverride(redacted)"
    }
    @Synchronized fun pendingRequests(): List<Pending> {
        ensureUsable()
        return records.filterNot { it.confirmed }.map { Pending(it.p.key, it.operation, it.expected.toString(), it.content, account.actorId, it.p.ticketId, it.p.sessionId, it.p.statusId, it.p.baseRevision) }
    }
    /** Retention is fail-closed: confirmed markers consume capacity until a verified retirement policy exists. */
    data class Usage(val pending: Int, val confirmed: Int, val capacity: Int, val fenced: Int = 0)
    @Synchronized fun usage(): Usage {
        ensureUsable()
        val confirmed = records.count { it.terminal == Terminal.COMMITTED }
        val fenced = records.count { it.terminal == Terminal.FENCED }
        return Usage(records.size - confirmed - fenced, confirmed, CAPACITY, fenced)
    }
    private fun cipher(mode: Int, nonce: ByteArray? = null): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        if (nonce == null) init(mode, secret) else init(mode, secret, GCMParameterSpec(128, nonce))
        updateAAD(HEADER); updateAAD(target.path.toByteArray(Charsets.UTF_8))
        updateAAD(account.organizationId.toString().toByteArray(Charsets.US_ASCII))
        updateAAD(account.actorId.toString().toByteArray(Charsets.US_ASCII))
    }
    private fun load(): List<Record> {
        check(target.isFile && target.length() in 32..MAX_BYTES.toLong())
        val raw = target.inputStream().use { input ->
            val buffer = ByteArrayOutputStream(); val chunk = ByteArray(8192)
            while (true) { val n = input.read(chunk); if (n < 0) break; check(buffer.size() + n <= MAX_BYTES); buffer.write(chunk,0,n) }
            buffer.toByteArray()
        }
        check(raw.size >= 32 && raw.copyOfRange(0,4).contentEquals(HEADER))
        val body = cipher(Cipher.DECRYPT_MODE, raw.copyOfRange(4,16)).doFinal(raw,16,raw.size-16)
        return try { DataInputStream(ByteArrayInputStream(body)).use { input ->
            val magic = input.readInt(); check(magic == MAGIC || magic == OLD_MAGIC)
            val count = input.readInt(); check(count in 0..CAPACITY)
            fun id() = UUID.fromString(input.readUTF())
            val loaded = List(count) {
                val key = P.Key(id(),id(),LocalDate.parse(input.readUTF()))
                val p = O.Proposal(key,id(),id(),id(),id(),input.readLong())
                val expected = input.readLong()
                val code = input.readUnsignedByte()
                check(code in 0..(if (magic == OLD_MAGIC) 1 else 2))
                Record(p, expected, Terminal.values()[code]).also { check(scoped(p)) }
            }
            check(input.read() == -1 && loaded.map { it.operation }.toSet().size == count && loaded.map { it.p.ticketId }.toSet().size == count)
            val pending = loaded.filterNot { it.confirmed }; check(pending.map { it.p.key }.toSet().size == pending.size)
            loaded
        } } finally { body.fill(0); raw.fill(0) }
    }
    private fun persist(next: List<Record>) {
        try {
            val buffer = ByteArrayOutputStream()
            DataOutputStream(buffer).use { out ->
                out.writeInt(MAGIC); out.writeInt(next.size)
                for (r in next) {
                    val p = r.p
                    listOf(p.key.organizationId,p.key.employeeId,p.key.officialDate,p.actorId,p.sessionId,p.ticketId,p.statusId)
                        .forEach { out.writeUTF(it.toString()) }
                    out.writeLong(p.baseRevision); out.writeLong(r.expected); out.writeByte(r.terminal.ordinal)
                }
            }
            val body = buffer.toByteArray()
            val payload = try { val c = cipher(Cipher.ENCRYPT_MODE); check(c.iv.size == 12); HEADER + c.iv + c.doFinal(body) }
                finally { body.fill(0) }
            check(payload.size <= MAX_BYTES)
            val temp = File.createTempFile("override_", ".pending", folder)
            try {
                FileOutputStream(temp).use { it.write(payload); it.fd.sync() }
                Files.move(temp.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
                FileChannel.open(folder.toPath(),StandardOpenOption.READ).use { it.force(true) }
            } finally { payload.fill(0); temp.delete() }
            records = next
        } catch (e: Throwable) { usable = false; lookups.clear(); fences.clear(); throw e }
    }
    @Synchronized override fun close() {
        if (closed) return
        closed = true; usable = false; lookups.clear(); fences.clear(); records = emptyList()
        try { lock.release() } finally { owner.close() }
    }
    companion object {
        private val HEADER = "ATOE".toByteArray(Charsets.US_ASCII)
        private const val OLD_MAGIC = 0x41544F31 // ATO1
        private const val MAGIC = 0x41544F32 // ATO2
        private const val CAPACITY = 256
        private const val MAX_BYTES = 256 * 1024
    }
}
