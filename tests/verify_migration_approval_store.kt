import com.altamam.app.data.local.MigrationApprovalStore as Store
import com.altamam.app.data.local.MigrationIntegratedReview as G
import com.altamam.app.data.local.MigrationIdentityMap as M
import com.altamam.app.data.local.MigrationSourceSnapshot as S
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator

fun main() {
    val scope = M.Scope(UUID(1,2), UUID(3,4))
    val columns = S.projectionColumns()
    fun source(id: String = "0007", name: String = "عربي") = S.Snapshot(columns.keys.associateWith { t ->
        if (t == "shifts") listOf(S.Row(columns.getValue(t).associateWith { null as Any? } + mapOf("id" to id, "name" to name))) else emptyList()
    })
    val approved = G.approve(scope, source()) {}
    val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    val wrong = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    fun reject(b: () -> Unit) { val e = runCatching(b).exceptionOrNull(); check(e is Store.Rejected && e.message == "Migration approval store rejected") }
    var n = 0
    fun test(name: String, b: (java.io.File) -> Unit) {
        val dir = Files.createTempDirectory("approval-test-").toFile().canonicalFile
        try { b(dir); n++; println("PASS: $name") } finally { dir.deleteRecursively() }
    }
    fun file(dir: java.io.File) = dir.resolve("migration-approval.v1")
    test("write once and reopen with same key and snapshot") { d ->
        Store(d,key).initialize(approved) {}; Store(d,key).requireApproved(G.approve(scope,source()) {}) {}
        check(file(d).length() == 65L); val before = file(d).readBytes()
        reject { Store(d,key).initialize(approved) {} }; check(before.contentEquals(file(d).readBytes()))
        check(d.listFiles()!!.size == 1)
    }
    test("changed content identity and scope rejected") { d ->
        val s = Store(d,key); s.initialize(approved) {}
        reject { s.requireApproved(G.approve(scope,source(name="changed")) {}) {} }
        reject { s.requireApproved(G.approve(scope,source(id="7")) {}) {} }
        reject { s.requireApproved(G.approve(scope.copy(sourceLineage=UUID(4,5)),source()) {}) {} }
        reject { s.requireApproved(G.approve(scope.copy(organization=UUID(4,5)),source()) {}) {} }
    }
    test("invalid encryption key is rejected with fixed diagnostic and no output") { d ->
        val bad = javax.crypto.spec.SecretKeySpec(ByteArray(7), "AES")
        val error = runCatching { Store(d,bad).initialize(approved){} }.exceptionOrNull()
        check(error is Store.Rejected && error.stage == Store.Failure.ENCRYPT)
        check(error.message == "Migration approval store rejected" && error.cause == null)
        check(d.listFiles()!!.isEmpty())
    }
    test("wrong key, corruption, truncation, excess bytes") { d ->
        val s = Store(d,key); s.initialize(approved) {}; val f = file(d); val raw = f.readBytes()
        reject { Store(d,wrong).requireApproved(approved) {} }
        for (i in raw.indices) { f.writeBytes(raw.copyOf().apply { this[i] = (this[i].toInt() xor 1).toByte() }); reject { s.requireApproved(approved) {} } }
        f.writeBytes(raw.copyOf(64)); reject { s.requireApproved(approved) {} }
        f.writeBytes(raw + 0.toByte()); reject { s.requireApproved(approved) {} }
    }
    test("interrupted exclusive publication cannot be replaced or approved") { d ->
        val f = file(d)
        for (partial in listOf(ByteArray(0), "ATMA1".toByteArray(), ByteArray(64))) {
            // Simulate an interruption after the exclusive reservation.
            f.writeBytes(partial)
            reject { Store(d,key).requireApproved(approved) {} }
            reject { Store(d,key).initialize(approved) {} }
            check(f.exists() && f.readBytes().contentEquals(partial))
        }
    }
    test("missing approval is never silently created") { d ->
        val s=Store(d,key); reject { s.requireApproved(approved) {} }; check(d.listFiles()!!.isEmpty())
        s.initialize(approved) {}; check(file(d).delete()); reject { s.requireApproved(approved) {} }; check(!file(d).exists())
    }
    test("symlink is rejected and target unchanged") { d ->
        val other=d.resolve("other"); other.writeText("untouched")
        Files.createSymbolicLink(file(d).toPath(),other.toPath()); val s=Store(d,key)
        reject { s.initialize(approved) {} }; reject { s.requireApproved(approved) {} }; check(other.readText()=="untouched")
    }
    test("copy into another directory cannot authenticate") { d ->
        val s=Store(d,key); s.initialize(approved) {}; val other=d.resolve("other").apply { mkdir() }
        file(d).copyTo(file(other)); reject { Store(other,key).requireApproved(approved) {} }
    }
    test("concurrent initialization cannot replace winner") { d ->
        val other=G.approve(scope,source(name="other")) {}; val start=CountDownLatch(1); val count=AtomicInteger()
        val threads=listOf(approved,other).map { a -> Thread { start.await(); if(runCatching { Store(d,key).initialize(a) {} }.isSuccess) count.incrementAndGet() }.apply { start() } }
        start.countDown(); threads.forEach { it.join() }; check(count.get()==1)
        check(listOf(approved,other).count { runCatching { Store(d,key).requireApproved(it) {} }.isSuccess }==1)
        check(d.listFiles()!!.size == 1)
    }
    test("cancellation before publication leaves no approval") { d ->
        var checks=0; Store(d,key).initialize(approved) { checks++ }; check(file(d).delete())
        for(stop in 1..checks) { var i=0; reject { Store(d,key).initialize(approved) { if(++i==stop) error("sensitive") } }; check(d.listFiles()!!.isEmpty()) }
        Store(d,key).initialize(approved) {}; var reads=0; Store(d,key).requireApproved(approved) { reads++ }
        for(stop in 1..reads) { var i=0; reject { Store(d,key).requireApproved(approved) { if(++i==stop) error("sensitive") } } }
        Store(d,key).requireApproved(approved) {}; println("Cancellation checkpoints: ${checks+reads}")
    }
    println("$n migration approval store groups passed")
}
