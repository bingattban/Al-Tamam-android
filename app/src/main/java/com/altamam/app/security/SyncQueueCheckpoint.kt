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

/** Separate encrypted, account-scoped common baseline. Never stores attendance
 * rows or authorizes a write. Explicit provisioning and a dedicated AES key
 * are required. Atomic replacement and readback do not prevent filesystem rollback.
 */
internal class AttendanceBaselineStore(file: File, val account: AttendanceSyncQueue.AccountScope,
    private val key: SecretKey, create: Boolean) : AutoCloseable {
    private val target = file.absoluteFile
    private val folder = checkNotNull(target.parentFile)
    private val guard: RandomAccessFile
    private val lock: java.nio.channels.FileLock
    private var closed = false
    private var failed = false

    init {
        require(folder.isDirectory && folder.canonicalFile == folder.absoluteFile &&
            target.name.endsWith(".baseline") && key.algorithm.equals("AES",true))
        val guardFile = File(folder,target.name+".lock")
        check(!Files.isSymbolicLink(target.toPath()) && !Files.isSymbolicLink(guardFile.toPath()))
        guard = RandomAccessFile(guardFile,"rw")
        try { lock = checkNotNull(guard.channel.tryLock()) }
        catch (failure: Throwable) { guard.close(); throw failure }
        try {
            if (create) {
                check(!target.exists())
                save(emptyMap(), { true })
            } else { load() }
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    private fun aad(cipher: Cipher) {
        cipher.updateAAD(HEADER)
        cipher.updateAAD(("altamam-baseline-v1:"+account.organizationId+":"+account.actorId+":"+target.path)
            .toByteArray(Charsets.UTF_8))
    }

    private fun canonicalRevision(raw: String?): Long? =
        raw?.toLongOrNull()?.takeIf { it > 0 && it.toString()==raw }

    private fun load(): Map<Policy.Key,Policy.Remote> {
        check(!closed && !failed && !Files.isSymbolicLink(target.toPath()) &&
            target.isFile && target.length() in 36L..LIMIT.toLong())
        val raw = target.inputStream().use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                check(n > 0 && out.size()+n <= LIMIT)
                out.write(buffer,0,n)
            }
            out.toByteArray()
        }
        try {
            check(raw.size >= 36 && raw.copyOfRange(0,4).contentEquals(HEADER))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,raw.copyOfRange(4,16)))
            aad(cipher)
            val body = cipher.doFinal(raw,16,raw.size-16)
            try {
                return DataInputStream(ByteArrayInputStream(body)).use { input ->
                    check(input.readInt()==MAGIC)
                    val count = input.readInt()
                    check(count in 0..MAX_RECORDS)
                    val records = linkedMapOf<Policy.Key,Policy.Remote>()
                    repeat(count) {
                        val k = Policy.Key(account.organizationId,UUID.fromString(input.readUTF()),
                            LocalDate.parse(input.readUTF()))
                        val content = Policy.Content.Present(input.readUTF())
                        val revision = input.readUTF()
                        check(canonicalRevision(revision)!=null)
                        check(records.put(k,Policy.Remote(Policy.Observation(k,content),revision))==null)
                    }
                    check(input.read()==-1)
                    records
                }
            } finally { body.fill(0) }
        } finally { raw.fill(0) }
    }

    private fun save(records: Map<Policy.Key,Policy.Remote>, current: () -> Boolean): Boolean {
        check(!closed && !failed && records.size<=MAX_RECORDS)
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.writeInt(MAGIC); data.writeInt(records.size)
            records.forEach { (k,r) ->
                check(k.organizationId==account.organizationId && r.observation.key==k &&
                    canonicalRevision(r.revision)!=null)
                data.writeUTF(k.employeeId.toString()); data.writeUTF(k.officialDate.toString())
                data.writeUTF((r.observation.content as Policy.Content.Present).digest)
                data.writeUTF(checkNotNull(r.revision))
            }
        }
        val body=out.toByteArray()
        val payload=try {
            val cipher=Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE,key)
            check(cipher.iv.size==12); aad(cipher)
            HEADER+cipher.iv+cipher.doFinal(body)
        } finally { body.fill(0) }
        try {
            check(payload.size<=LIMIT)
            val temp=File.createTempFile("baseline_",".pending",folder)
            try {
                FileOutputStream(temp).use { it.write(payload); it.fd.sync() }
                if (!current()) return false
                check(!Files.isSymbolicLink(target.toPath()))
                Files.move(temp.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING)
                FileChannel.open(folder.toPath(),StandardOpenOption.READ).use { it.force(true) }
                return true
            } finally { temp.delete() }
        } finally { payload.fill(0) }
    }

    @Synchronized
    fun read(k: Policy.Key): Policy.Remote? {
        if (closed || failed || k.organizationId!=account.organizationId) return null
        return try { load()[k] } catch (_: Exception) { failed=true; null }
    }

    /** Monotonic per employee/day. Same revision with different content is
     * rejected; a previous higher revision is never silently replaced.
     */
    @Synchronized
    fun persist(value: Policy.Remote, current: () -> Boolean): Boolean {
        if (closed || failed || !current()) return false
        val k=value.observation.key
        val revision=canonicalRevision(value.revision) ?: return false
        if (k.organizationId!=account.organizationId || value.observation.content !is Policy.Content.Present)
            return false
        return try {
            val records=load().toMutableMap()
            val previous=records[k]
            if (previous!=null) {
                val prior=checkNotNull(canonicalRevision(previous.revision))
                if (prior>revision || (prior==revision && previous.observation.content!=value.observation.content))
                    return false
                if (prior==revision) return current()
            }
            if (previous==null && records.size>=MAX_RECORDS) return false
            records[k]=value
            save(records,current)
        } catch (_: Exception) { failed=true; false }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed=true
        try { lock.release() } finally { guard.close() }
    }

    companion object {
        private const val MAGIC=0x41544231
        private val HEADER="ATBE".toByteArray(Charsets.US_ASCII)
        private const val LIMIT=1024*1024
        private const val MAX_RECORDS=4096
    }
}
