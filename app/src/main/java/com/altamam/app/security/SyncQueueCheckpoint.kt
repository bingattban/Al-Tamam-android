package com.altamam.app.security

import java.io.*
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.LocalDate
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import com.altamam.app.security.AttendanceSyncPreflight as Policy
import com.altamam.app.security.AttendanceSyncQueue.State

/** Disconnected checkpoint, not a database-transactional outbox.
 * Private directory ownership is a caller precondition. Encrypted mode requires an externally
 * managed, stable AES key; it authenticates the file identity but does not prevent replay of old files.
 * Legacy plaintext mode is retained for preflight compatibility only. No implicit downgrade/migration.
 */
internal class SyncQueueCheckpoint(file: File, private val encryptionKey: SecretKey? = null) : AutoCloseable {
    private val target = file.canonicalFile
    private val folder = requireNotNull(target.parentFile)
    private val owner: RandomAccessFile
    private val lock: java.nio.channels.FileLock
    private var closed = false
    init {
        require(folder.isDirectory && target.name.endsWith(".sync"))
        require(encryptionKey == null || encryptionKey.algorithm.equals("AES", ignoreCase = true))
        owner = RandomAccessFile(File(folder, target.name + ".lock"), "rw")
        try { lock = checkNotNull(owner.channel.tryLock()) { "Sync checkpoint already owned" } }
        catch (failure: Throwable) { owner.close(); throw failure }
    }
    class Record(val key: Policy.Key, val entryId: UUID, val operationId: String, val revision: String,
                 val digest: String, val state: State, val attempts: Int, val acknowledgedRevision: String?, val actorId: UUID?)
    data class FenceRecord(val organizationId: UUID, val actorId: UUID, val operationId: String) {
        override fun toString() = "FenceRecord(redacted)"
    }
    class Snapshot(val records: List<Record>, val fences: List<FenceRecord>)
    fun exists() = target.exists()
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun aad(cipher: Cipher) {
        cipher.updateAAD(ENCRYPTED_HEADER)
        cipher.updateAAD(target.path.toByteArray(Charsets.UTF_8))
    }
    private fun encode(body: ByteArray): ByteArray {
        val key = encryptionKey ?: return body + hash(body)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == NONCE_BYTES)
        aad(cipher)
        return ENCRYPTED_HEADER + cipher.iv + cipher.doFinal(body)
    }
    private fun decode(raw: ByteArray): ByteArray {
        val encrypted = raw.copyOfRange(0, ENCRYPTED_HEADER.size).contentEquals(ENCRYPTED_HEADER)
        val key = encryptionKey
        check(encrypted == (key != null)) { "Sync checkpoint protection mode mismatch" }
        if (key != null) {
            val offset = ENCRYPTED_HEADER.size + NONCE_BYTES
            check(raw.size >= offset + TAG_BYTES + 8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, raw.copyOfRange(ENCRYPTED_HEADER.size, offset)))
            aad(cipher)
            return cipher.doFinal(raw, offset, raw.size - offset)
        }
        val body = raw.copyOfRange(0, raw.size - 32)
        check(MessageDigest.isEqual(hash(body), raw.copyOfRange(body.size, raw.size))) { "Sync checkpoint checksum mismatch" }
        return body
    }
    private fun validate(r: Record, legacy: Boolean = false) {
        check(r.actorId == null || (r.actorId != UUID(0, 0) && r.attempts > 0))
        check(legacy || r.attempts == 0 || r.actorId != null || r.state in setOf(State.REVIEW, State.ACKNOWLEDGED))
        check(r.entryId != UUID(0, 0))
        Policy.Content.Present(r.digest)
        check(r.revision.length in 1..256 && r.revision.all { it.code in 33..126 })
        check(r.operationId == Policy.operationId(r.key, r.revision, r.digest))
        check(if (r.state == State.ACKNOWLEDGED) {
            val revision = r.acknowledgedRevision
            revision != null && revision != r.revision && revision.length in 1..256 && revision.all { it.code in 33..126 }
        } else r.acknowledgedRevision == null)
        check(r.attempts in 0..AttendanceSyncQueue.MAX_ATTEMPTS)
        check(when (r.state) {
            State.WAITING -> r.attempts < AttendanceSyncQueue.MAX_ATTEMPTS
            State.IN_FLIGHT, State.ACKNOWLEDGED -> r.attempts > 0
            State.REVIEW -> true
        })
    }
    private fun validateAll(records: List<Record>) {
        check(records.size <= 1024 && records.map { it.key }.toSet().size == records.size &&
            records.map { it.entryId }.toSet().size == records.size)
        records.forEach(::validate)
    }
    private fun validateFences(records: List<Record>, fences: List<FenceRecord>) {
        check(fences.size <= MAX_FENCES && fences.toSet().size == fences.size)
        fences.forEach { f ->
            check(f.organizationId != UUID(0, 0) && f.actorId != UUID(0, 0))
            Policy.Content.Present(f.operationId) // same canonical SHA-256 representation
        }
        val ids = fences.map { it.operationId }.toSet()
        check(records.none { it.operationId in ids }) { "Fenced operation in active queue" }
        check(fences.isEmpty() || encryptionKey != null) { "Fences require encryption" }
    }
    fun load(): Snapshot {
        check(!closed && target.isFile && target.length() in 40..MAX_BYTES.toLong()) { "Sync checkpoint missing or invalid" }
        val raw = target.inputStream().use { input ->
            val output = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                check(output.size() + n <= MAX_BYTES) { "Sync checkpoint exceeds limit" }
                output.write(buf, 0, n)
            }
            output.toByteArray()
        }
        check(raw.size >= 40)
        val body = decode(raw)
        return try { DataInputStream(ByteArrayInputStream(body)).use { input ->
            val version = input.readInt(); check(version == MAGIC || version == V4_MAGIC || version == V3_MAGIC || version == V2_MAGIC || version == LEGACY_MAGIC)
            val count = input.readInt(); check(count in 0..1024)
            val records = List(count) {
                val key = Policy.Key(UUID.fromString(input.readUTF()), UUID.fromString(input.readUTF()), LocalDate.parse(input.readUTF()))
                val entryId = UUID.fromString(input.readUTF())
                val operationId = input.readUTF(); val revision = input.readUTF(); val digest = input.readUTF()
                val state = State.valueOf(input.readUTF()); val attempts = input.readInt()
                val acknowledgedRevision = if (version != LEGACY_MAGIC && input.readBoolean()) input.readUTF() else null
                val actorId = if ((version == MAGIC || version == V4_MAGIC) && input.readBoolean()) UUID.fromString(input.readUTF()) else null
                // Version 1 did not preserve the receipt revision. Never invent it.
                if (version == LEGACY_MAGIC && state == State.ACKNOWLEDGED) {
                    check(attempts > 0)
                    Record(key, entryId, operationId, revision, digest, State.REVIEW, attempts, null, null)
                } else {
                    val record = Record(key, entryId, operationId, revision, digest, state, attempts, acknowledgedRevision, actorId)
                    validate(record, legacy = version != MAGIC && version != V4_MAGIC) // Reject malformed legacy data before converting state.
                    // Older versions do not record the original actor. Never resume an attempted mutation by guessing it.
                    if (version != MAGIC && version != V4_MAGIC && (state == State.IN_FLIGHT || state == State.WAITING && attempts > 0))
                        Record(key, entryId, operationId, revision, digest, State.REVIEW, attempts, null, null)
                    else record
                }
            }
            val fences = if (version == MAGIC) {
                val size = input.readInt(); check(size in 0..MAX_FENCES)
                List(size) { FenceRecord(UUID.fromString(input.readUTF()), UUID.fromString(input.readUTF()), input.readUTF()) }
            } else emptyList()
            check(input.read() == -1)
            validateAll(records)
            validateFences(records, fences)
            Snapshot(records, fences)
        } } finally { body.fill(0); raw.fill(0) }
    }
    fun save(records: List<Record>, fences: List<FenceRecord> = emptyList()) {
        check(!closed)
        validateAll(records)
        validateFences(records, fences)
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use { out ->
            out.writeInt(MAGIC); out.writeInt(records.size)
            for (r in records) {
                listOf(r.key.organizationId.toString(), r.key.employeeId.toString(), r.key.officialDate.toString(),
                    r.entryId.toString(), r.operationId, r.revision, r.digest, r.state.name).forEach(out::writeUTF)
                out.writeInt(r.attempts)
                out.writeBoolean(r.acknowledgedRevision != null)
                r.acknowledgedRevision?.let(out::writeUTF)
                out.writeBoolean(r.actorId != null)
                r.actorId?.let { out.writeUTF(it.toString()) }
            }
            out.writeInt(fences.size)
            for (f in fences) {
                out.writeUTF(f.organizationId.toString()); out.writeUTF(f.actorId.toString()); out.writeUTF(f.operationId)
            }
        }
        val body = output.toByteArray()
        val payload = try { encode(body) } finally { body.fill(0) }
        check(payload.size <= MAX_BYTES)
        val temp = File.createTempFile("sync_", ".pending", folder)
        try {
            FileOutputStream(temp).use { it.write(payload); it.fd.sync() }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            FileChannel.open(folder.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } finally { payload.fill(0); temp.delete() }
    }
    override fun close() {
        if (closed) return
        closed = true
        try { lock.release() } finally { owner.close() }
    }
    companion object {
        private const val LEGACY_MAGIC = 0x41545131 // ATQ1
        private const val V2_MAGIC = 0x41545132 // ATQ2
        private const val V3_MAGIC = 0x41545133 // ATQ3
        private const val V4_MAGIC = 0x41545134 // ATQ4: actor identity
        private const val MAGIC = 0x41545135 // ATQ5: atomic queue and durable fence history
        internal const val MAX_FENCES = 512
        private val ENCRYPTED_HEADER = "ATQE".toByteArray(Charsets.US_ASCII)
        private const val NONCE_BYTES = 12
        private const val TAG_BYTES = 16
        private const val MAX_BYTES = 1024 * 1024
    }
}
