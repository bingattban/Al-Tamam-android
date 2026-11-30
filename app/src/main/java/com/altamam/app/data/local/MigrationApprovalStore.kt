package com.altamam.app.data.local

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Offline, write-once approval commitment. The deterministic identity map is rebuilt from
 * the original snapshot, not stored in plaintext. Caller must provide a private, trusted
 * directory, dedicated stable AES key and independently pinned source/organization scope.
 * This is not a rollback-resistant keystore, authorization gate or proof of database commit.
 * No automatic recreation on missing/corrupt files; initialize only by explicit approval.
 */
internal class MigrationApprovalStore(directory: File, private val key: SecretKey) {
    internal enum class Failure { GENERAL, SCOPE, ROOT, ALIAS, SLOT, DIRECTORY_SYNC, KEY_PROVIDER, ENCRYPT, TEMP_FILE, FILE_SYNC, PUBLICATION }
    class Rejected internal constructor(internal val stage: Failure = Failure.GENERAL) :
        IllegalStateException("Migration approval store rejected")
    private val folder = guarded { directory.absoluteFile.also {
        check(it == it.canonicalFile && Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS))
        check(key.algorithm == "AES")
    }.toPath() }
    private val target = folder.resolve("migration-approval.v1")

    private fun syncDirectory() = FileChannel.open(folder, StandardOpenOption.READ).use { it.force(true) }
    private fun cipher(mode: Int, nonce: ByteArray? = null): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        if (nonce == null) init(mode, key) else init(mode, key, GCMParameterSpec(128, nonce))
        updateAAD(HEADER)
        updateAAD(target.toString().toByteArray(Charsets.UTF_8))
    }
    /** Explicit one-time approval. CREATE_NEW atomically reserves the destination
     * without replacing an existing file, including on Android where hard links may
     * be denied. Only encrypted bytes are written. A failed or interrupted write
     * leaves the consumed slot intact: incomplete ciphertext is never accepted.
     * Cancellation is checked before reservation. Verification requires the exact
     * authenticated record and successful file/directory sync; never repair in place.
     */
    fun initialize(approved: MigrationIntegratedReview.Approved, checkpoint: () -> Unit) =
        publish(checkpoint) { commitment(approved, checkpoint) }

    /** Same write-once slot: legacy source-only approval cannot authorize a plan.
     * No implicit upgrade, replacement or fallback. */
    fun initializePlan(plan: MigrationCalendarPreview.Plan, checkpoint: () -> Unit) =
        publish(checkpoint) { planCommitment(plan, checkpoint) }

    private fun publish(checkpoint: () -> Unit, buildDigest: () -> ByteArray) = guarded {
        check(!Files.exists(target, LinkOption.NOFOLLOW_LINKS))
        val digest = buildDigest()
        val payload = try {
            at(Failure.ENCRYPT) {
                val c = cipher(Cipher.ENCRYPT_MODE)
                check(c.iv.size == NONCE)
                (HEADER + c.iv + c.doFinal(digest)).also { check(it.size == SIZE) }
            }
        } finally { digest.fill(0) }
        try {
            checkpoint()
            // CREATE_NEW performs the existence check and creation atomically.
            // No truncate, replace, unlink or retry after this boundary.
            val channel = at(Failure.PUBLICATION) {
                FileChannel.open(target, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
            }
            channel.use {
                // Persist the reservation before writing; never clean up a failed slot.
                at(Failure.DIRECTORY_SYNC) { syncDirectory() }
                at(Failure.FILE_SYNC) {
                    val bytes = ByteBuffer.wrap(payload)
                    while (bytes.hasRemaining()) check(it.write(bytes) > 0)
                    it.force(true)
                }
            }
            at(Failure.DIRECTORY_SYNC) { syncDirectory() }
        } finally { payload.fill(0) }
    }

    /** Missing, corrupt, wrong-key or changed source is rejected; never regenerate here. */
    fun requireApproved(candidate: MigrationIntegratedReview.Approved, checkpoint: () -> Unit) =
        verify(checkpoint) { commitment(candidate, checkpoint) }

    fun requireApprovedPlan(plan: MigrationCalendarPreview.Plan, checkpoint: () -> Unit) =
        verify(checkpoint) { planCommitment(plan, checkpoint) }

    private fun verify(checkpoint: () -> Unit, buildDigest: () -> ByteArray) = guarded {
        checkpoint()
        check(Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))
        val raw = ByteArray(SIZE)
        try {
            FileChannel.open(target, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                check(channel.size() == SIZE.toLong())
                val buf = ByteBuffer.wrap(raw)
                while (buf.hasRemaining()) check(channel.read(buf) > 0)
                check(channel.read(ByteBuffer.allocate(1)) == -1)
                // A reader racing initial publication must not accept data before it
                // has been synced. Reject on any unsupported/failed durability check.
                at(Failure.FILE_SYNC) { channel.force(true) }
            }
            check(raw.copyOfRange(0, HEADER.size).contentEquals(HEADER))
            val offset = HEADER.size + NONCE
            val actual = cipher(Cipher.DECRYPT_MODE, raw.copyOfRange(HEADER.size, offset)).doFinal(raw, offset, raw.size - offset)
            try {
                val expected = buildDigest()
                try { check(MessageDigest.isEqual(actual, expected)) } finally { expected.fill(0) }
            } finally { actual.fill(0) }
            syncDirectory()
            checkpoint()
        } finally { raw.fill(0) }
    }

    companion object {
        private fun commitment(approval: MigrationIntegratedReview.Approved, checkpoint: () -> Unit): ByteArray {
            val r = approval.review
            val d = MessageDigest.getInstance("SHA-256")
            fun number(n: Int) = d.update(ByteBuffer.allocate(4).putInt(n).array())
            fun text(s: String) { val b = s.toByteArray(Charsets.UTF_8); number(b.size); d.update(b) }
            checkpoint()
            text("AlTamam/migration-approval/v1")
            text(r.identity.scope.organization.toString()); text(r.identity.scope.sourceLineage.toString())
            number(r.identity.entries.size)
            for ((k, id) in r.identity.entries.entries.sortedWith(compareBy({ it.key.kind.tag }, { it.key.localId }))) {
                checkpoint(); number(k.kind.tag); text(k.localId); text(id.toString())
            }
            number(r.tables.size)
            for ((table, seal) in r.tables.toSortedMap()) {
                checkpoint(); text(table); number(seal.count); text(seal.sha256)
            }
            checkpoint()
            return d.digest()
        }

        internal fun planCommitment(plan: MigrationCalendarPreview.Plan, checkpoint: () -> Unit): ByteArray {
            val source = commitment(plan.source, checkpoint)
            try {
                val d = MessageDigest.getInstance("SHA-256")
                d.update("AlTamam/migration-approval/plan/v1".toByteArray(Charsets.US_ASCII))
                d.update(source); plan.appendTo(d); checkpoint()
                return d.digest()
            } finally { source.fill(0) }
        }

        private val HEADER = "ATMA1".toByteArray(Charsets.US_ASCII)
        private const val NONCE = 12
        private const val SIZE = 5 + NONCE + 32 + 16
        private inline fun <T> at(stage: Failure, block: () -> T): T = try { block() }
            catch (e: Rejected) { throw e }
            catch (_: Exception) { throw Rejected(stage) }
        private inline fun <T> guarded(block: () -> T): T = at(Failure.GENERAL, block)
    }
}
