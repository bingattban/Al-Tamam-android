package com.altamam.app.security

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/** Experimental cutover protocol. NOT connected to the production database helper.
 * Caller must exclusively own BOTH databases and close/checkpoint all handles before prepare/verify/activate.
 * Callbacks must be read-only, close handles and not reenter this journal. No automatic deletion or rollback.
 */
internal class DatabaseMigrationJournal(source: File, destination: File) {
    private val original = source.canonicalFile
    private val encrypted = destination.canonicalFile
    private val folder = requireNotNull(encrypted.parentFile)
    private val journal = File(folder, "${encrypted.name}.migration")
    private val lock = File(folder, "${encrypted.name}.migration.lock")
    // Separate source-side intent survives loss of destination and its journal.
    private val cutover = File(requireNotNull(original.parentFile), "${original.name}.cutover")
    init {
        require(!Files.isSymbolicLink(source.toPath()) && !Files.isSymbolicLink(destination.toPath())) { "Migration database path is a link" }
        // A journal, lock or destination must never alias another database's sidecar.
        val paths = listOf(original, encrypted, journal, lock, cutover) + sidecars(original) + sidecars(encrypted)
        require(paths.map { it.canonicalFile }.distinct().size == paths.size) { "Migration path collision" }
    }

    enum class Stage { PREPARING, VERIFIED, ACTIVE }
    private data class Record(val stage: Stage, val originalHash: String, val encryptedHash: String)

    private fun <T> locked(block: () -> T): T = synchronized(processLock) {
        check(folder.isDirectory) { "Migration directory unavailable" }
        check(!exists(lock) || regular(lock)) { "Invalid migration lock" }
        RandomAccessFile(lock, "rw").use { f -> f.channel.lock().use { block() } }
    }

    private fun exists(file: File) = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
    private fun regular(file: File) = Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
    private fun sidecars(file: File) = listOf("-wal", "-shm", "-journal").map { File(file.path + it) }
    private fun quiescent(file: File) {
        check(regular(file) && file.length() > 0 && sidecars(file).none { exists(it) }) { "Database not quiescent" }
    }
    private fun digest(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) { val n = input.read(buf); if (n == -1) break; md.update(buf, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
    private fun checksum(s: String): String = MessageDigest.getInstance("SHA-256")
        .digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    private fun read(file: File = journal): Record? {
        if (!exists(file)) return null
        check(regular(file) && file.length() in 1..512) { "Invalid migration journal" }
        val parts = file.readText(Charsets.UTF_8).split('|')
        check(parts.size == 5 && parts[0] == "ATMIG1" && checksum(parts.take(4).joinToString("|")) == parts[4]) { "Invalid migration journal" }
        val stage = Stage.valueOf(parts[1])
        check(parts[2].matches(hashPattern) && (if (stage == Stage.PREPARING) parts[3] == "-" else parts[3].matches(hashPattern)))
        return Record(stage, parts[2], parts[3])
    }
    private fun syncDirectory(directory: File = folder) = FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
    private fun syncFile(file: File) = FileChannel.open(file.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
    private fun publish(record: Record, target: File = journal) {
        val parent = requireNotNull(target.parentFile)
        val body = "ATMIG1|${record.stage}|${record.originalHash}|${record.encryptedHash}"
        val temp = File.createTempFile("migration_", ".pending", parent)
        try {
            FileOutputStream(temp).use { it.write("$body|${checksum(body)}".toByteArray(Charsets.UTF_8)); it.fd.sync() }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            syncDirectory(parent) // If unsupported, fail closed; do not authorize opening for writes.
        } finally { temp.delete() }
    }
    fun stage(): Stage? = locked {
        val record = read()
        val intent = read(cutover)
        if (intent != null) {
            check(record != null && record.stage != Stage.PREPARING &&
                record.copy(stage = Stage.ACTIVE) == intent) { "Cutover intent mismatch" }
        } else check(record?.stage != Stage.ACTIVE) { "Cutover intent missing" }
        record?.stage
    }

    /** Explicit first preparation only. Missing marker never authorizes selecting an existing destination. */
    fun begin() = locked {
        check(read() == null && !exists(cutover) && !exists(encrypted) && sidecars(encrypted).none { exists(it) })
        quiescent(original)
        publish(Record(Stage.PREPARING, digest(original), "-"))
    }
    private fun verifyFiles(record: Record, verify: (File, File) -> Unit): String {
        quiescent(original); quiescent(encrypted)
        check(digest(original) == record.originalHash) { "Original changed" }
        val before = digest(encrypted)
        verify(original, encrypted) // Engine must verify key, integrity, schema and logical rows.
        quiescent(original); quiescent(encrypted)
        check(digest(original) == record.originalHash && digest(encrypted) == before) { "Migration files changed" }
        syncFile(encrypted)
        return before
    }
    /** A partial destination is never trusted; verification must succeed again after interruption. */
    fun markVerified(verify: (File, File) -> Unit) = locked {
        val record = checkNotNull(read())
        check(record.stage == Stage.PREPARING && !exists(cutover))
        val hash = verifyFiles(record, verify)
        publish(record.copy(stage = Stage.VERIFIED, encryptedHash = hash))
    }
    /** Explicit cutover only, after a second read-only validation. No production routing is implemented. */
    fun activate(verify: (File, File) -> Unit) = locked {
        val record = checkNotNull(read())
        check(record.stage == Stage.VERIFIED)
        quiescent(encrypted)
        check(digest(encrypted) == record.encryptedHash)
        check(verifyFiles(record, verify) == record.encryptedHash)
        val active = record.copy(stage = Stage.ACTIVE)
        val intent = read(cutover)
        check(intent == null || intent == active) { "Cutover intent mismatch" }
        // Intent is durable first. A crash here can only resume explicit activation;
        // neither a fresh migration nor selecting plaintext is authorized by it.
        if (intent == null) publish(active, cutover)
        else syncDirectory(requireNotNull(cutover.parentFile))
        publish(active)
    }
    /** Once active, never fall back to plaintext, even if key or database is missing.
     * The encrypted database may have legitimate new writes; validate it rather than comparing its old hash.
     */
    fun selectActive(validate: (File) -> Unit): File = locked {
        val record = checkNotNull(read())
        check(record.stage == Stage.ACTIVE && read(cutover) == record)
        syncDirectory(requireNotNull(cutover.parentFile))
        check(regular(encrypted) && encrypted.length() > 0)
        syncDirectory()
        validate(encrypted)
        encrypted
    }
    companion object {
        private val processLock = Any()
        private val hashPattern = Regex("[0-9a-f]{64}")
    }
}
