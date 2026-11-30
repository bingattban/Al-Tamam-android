import com.altamam.app.security.DatabaseKeyEnvelope
import com.altamam.app.security.DatabaseKeyStore
import com.altamam.app.security.publishDatabaseKeyEnvelope
import com.altamam.app.security.syncDatabaseKeyLocation
import android.content.Context
import java.io.File
import javax.crypto.KeyGenerator
import java.nio.file.Files

fun main() {
    var passed = 0
    fun test(name: String, block: () -> Unit) { block(); passed++; println("PASS: $name") }
    fun rejected(block: () -> Unit) { check(runCatching(block).isFailure) }
    val wrapping = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    val other = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    val data = DatabaseKeyEnvelope.generate()
    val id = "probe_test"
    val envelope = DatabaseKeyEnvelope.wrap(data, wrapping, id)
    test("256-bit random data key") { check(data.size == 32 && !data.contentEquals(DatabaseKeyEnvelope.generate())) }
    test("authenticated roundtrip") { check(DatabaseKeyEnvelope.unwrap(envelope, wrapping, id).contentEquals(data)) }
    test("fixed length versioned format") { check(envelope.size == 68 && envelope.copyOfRange(0,8).toString(Charsets.US_ASCII) == "ATDBKEY1") }
    test("unique provider IV") { val next = DatabaseKeyEnvelope.wrap(data, wrapping, id); check(!next.copyOfRange(8,20).contentEquals(envelope.copyOfRange(8,20))) }
    test("wrong wrapping key") { rejected { DatabaseKeyEnvelope.unwrap(envelope, other, id) } }
    test("different database identity") { rejected { DatabaseKeyEnvelope.unwrap(envelope, wrapping, "other") } }
    test("tampered header") { rejected { DatabaseKeyEnvelope.unwrap(envelope.copyOf().apply { this[0] = 0 }, wrapping, id) } }
    test("tampered IV") { rejected { DatabaseKeyEnvelope.unwrap(envelope.copyOf().apply { this[8] = (this[8].toInt() xor 1).toByte() }, wrapping, id) } }
    test("tampered ciphertext") { rejected { DatabaseKeyEnvelope.unwrap(envelope.copyOf().apply { this[20] = (this[20].toInt() xor 1).toByte() }, wrapping, id) } }
    test("tampered authentication tag") { rejected { DatabaseKeyEnvelope.unwrap(envelope.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }, wrapping, id) } }
    test("truncated or extended envelope") { rejected { DatabaseKeyEnvelope.unwrap(envelope.copyOf(67), wrapping, id) }; rejected { DatabaseKeyEnvelope.unwrap(envelope.copyOf(69), wrapping, id) } }
    test("invalid key size") { rejected { DatabaseKeyEnvelope.wrap(ByteArray(16), wrapping, id) } }
    val tmp = Files.createTempDirectory("db-key-test").toFile()
    try {
        val ctx = object : Context() { override val noBackupFilesDir: File = tmp }
        val store = DatabaseKeyStore(ctx, id)
        val db = File(tmp,"fixture.db")
        test("existing database blocks key generation") { db.writeText("fixture"); rejected { store.createForNewDatabase(db) }; check(db.readText()=="fixture"); db.delete() }
        test("orphan sidecar blocks key generation") { val wal = File(db.path+"-wal"); wal.writeText("wal"); rejected { store.createForNewDatabase(db) }; check(wal.readText()=="wal"); wal.delete() }
        test("missing envelope fails without generating") { rejected { store.loadExisting() }; check(!File(tmp,"database_keys/$id.enc").exists()) }
        test("existing envelope blocks replacement") { val f = File(tmp,"database_keys/$id.enc"); f.writeBytes(envelope); rejected { store.createForNewDatabase(db) }; check(f.readBytes().contentEquals(envelope)) }
        test("path traversal rejected") { rejected { DatabaseKeyStore(ctx,"../outside") } }
        val folder = File(tmp, "database_keys")
        test("dangling database symlink blocks creation") {
            Files.createSymbolicLink(db.toPath(), File(tmp, "missing-db").toPath())
            try { rejected { DatabaseKeyStore(ctx,"new_db").createForNewDatabase(db) }; check(Files.isSymbolicLink(db.toPath())) }
            finally { Files.delete(db.toPath()) }
        }
        test("symlink envelope rejected without following it") {
            val target = File(folder, "external.enc").apply { writeBytes(envelope) }
            val link = File(folder, "linked.enc")
            Files.createSymbolicLink(link.toPath(), target.toPath())
            rejected { DatabaseKeyStore(ctx,"linked").loadExisting() }
            rejected { publishDatabaseKeyEnvelope(link, envelope) }
            check(target.readBytes().contentEquals(envelope))
        }
        test("symlink lock rejected without following it") {
            val target = File(folder, "external.lock").apply { writeText("untouched") }
            Files.createSymbolicLink(File(folder,"linked_lock.lock").toPath(), target.toPath())
            rejected { DatabaseKeyStore(ctx,"linked_lock").loadExisting() }
            check(target.readText()=="untouched")
        }
        test("key directory symlink rejected") {
            val alternate = File(tmp,"alternate").apply { mkdir() }
            val root2 = File(tmp,"root2").apply { mkdir() }
            Files.createSymbolicLink(File(root2,"database_keys").toPath(),alternate.toPath())
            val ctx2 = object : Context() { override val noBackupFilesDir: File = root2 }
            rejected { DatabaseKeyStore(ctx2,"redirect").loadExisting() }
            check(alternate.listFiles()!!.isEmpty())
        }

        test("durable publication synchronizes key folder then parent after rename") {
            val target = File(folder, "durable.enc")
            val synced = mutableListOf<File>()
            publishDatabaseKeyEnvelope(target, envelope) { directory ->
                check(target.readBytes().contentEquals(envelope))
                synced.add(directory)
            }
            check(synced == listOf(folder, tmp))
            check(folder.listFiles()!!.none { it.name.startsWith("pending_") })
            syncDatabaseKeyLocation(target) // exercise real filesystem synchronization on JVM
        }
        for (failAt in 1..2) test("sync failure $failAt preserves published envelope and permits synchronization retry") {
            val target = File(folder, "failure-$failAt.enc")
            var calls = 0
            rejected {
                publishDatabaseKeyEnvelope(target, envelope) {
                    calls++
                    if (calls == failAt) throw java.io.IOException("simulated sync failure")
                }
            }
            check(calls == failAt && target.readBytes().contentEquals(envelope))
            check(folder.listFiles()!!.none { it.name.startsWith("pending_") })
            rejected { publishDatabaseKeyEnvelope(target, ByteArray(envelope.size)) }
            val synced = mutableListOf<File>()
            syncDatabaseKeyLocation(target) { synced.add(it) }
            check(synced == listOf(folder, tmp))
            check(DatabaseKeyEnvelope.unwrap(target.readBytes(), wrapping, id).contentEquals(data))
        }
        test("invalid wrapped length publishes nothing") {
            val target = File(folder, "invalid.enc")
            rejected { publishDatabaseKeyEnvelope(target, ByteArray(67)) }
            check(!target.exists())
        }
        test("successful real filesystem publication") {
            val target = File(folder, "real.enc")
            publishDatabaseKeyEnvelope(target, envelope)
            check(target.readBytes().contentEquals(envelope))
        }
    } finally { tmp.deleteRecursively(); data.fill(0) }
    println("Database key envelope: $passed checks passed (JVM; AndroidKeyStore provider not exercised)")
}
