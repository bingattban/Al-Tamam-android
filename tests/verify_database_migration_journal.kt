import com.altamam.app.security.DatabaseMigrationJournal
import java.io.File
import java.nio.file.Files

fun main() {
    var passed = 0
    fun test(name: String, block: (File, File, DatabaseMigrationJournal) -> Unit) {
        val dir = Files.createTempDirectory("migration-test").toFile()
        try {
            val src = File(dir, "plain.db").apply { writeText("original") }
            val dst = File(dir, "encrypted.db")
            block(src, dst, DatabaseMigrationJournal(src, dst))
            passed++; println("PASS: $name")
        } finally { dir.deleteRecursively() }
    }
    fun reject(block: () -> Unit) { check(runCatching(block).isFailure) }
    val valid: (File, File) -> Unit = { s, d -> check(s.readText() == "original" && d.readText() == "verified") }
    fun prepare(d: File, j: DatabaseMigrationJournal) { j.begin(); d.writeText("verified"); j.markVerified(valid) }
    test("no marker never selects destination") { _, d, j -> d.writeText("partial"); reject { j.selectActive {} }; reject { j.begin() } }
    test("source WAL blocks preparation") { s, _, j -> File(s.path+"-wal").writeText("committed"); reject { j.begin() }; check(j.stage() == null) }
    test("orphan destination journal blocks preparation") { _, d, j -> File(d.path+"-journal").writeText("x"); reject { j.begin() } }
    test("interrupted before destination exists") { s, d, j -> j.begin(); val reopened = DatabaseMigrationJournal(s,d); check(reopened.stage()==DatabaseMigrationJournal.Stage.PREPARING); reject { reopened.markVerified(valid) }; reject { reopened.selectActive {} }; check(s.readText()=="original") }
    test("partial export not trusted") { s,d,j -> j.begin(); d.writeText("partial"); reject { j.markVerified(valid) }; check(j.stage()==DatabaseMigrationJournal.Stage.PREPARING); check(s.readText()=="original" && d.readText()=="partial") }
    test("source changes before verification") { s,d,j -> j.begin(); d.writeText("verified"); s.writeText("new data"); reject { j.markVerified(valid) }; check(j.stage()==DatabaseMigrationJournal.Stage.PREPARING) }
    test("sidecars prevent verification") { _,d,j -> j.begin(); d.writeText("verified"); File(d.path+"-shm").createNewFile(); reject { j.markVerified(valid) } }
    test("verification cannot modify files") { _,d,j -> j.begin(); d.writeText("verified"); reject { j.markVerified { _, f -> f.appendText("x") } }; check(j.stage()==DatabaseMigrationJournal.Stage.PREPARING) }
    test("verified but inactive cannot select") { s,d,j -> prepare(d,j); val next=DatabaseMigrationJournal(s,d); check(next.stage()==DatabaseMigrationJournal.Stage.VERIFIED); reject { next.selectActive {} } }
    test("changed destination blocks cutover") { _,d,j -> prepare(d,j); d.appendText("tamper"); reject { j.activate(valid) }; check(j.stage()==DatabaseMigrationJournal.Stage.VERIFIED) }
    test("changed original blocks cutover") { s,d,j -> prepare(d,j); s.appendText("new"); reject { j.activate(valid) } }
    test("key failure at cutover blocks activation") { _,d,j -> prepare(d,j); reject { j.activate { _,_ -> error("key unavailable") } }; check(j.stage()==DatabaseMigrationJournal.Stage.VERIFIED) }
    test("explicit durable cutover and reopen") { s,d,j -> prepare(d,j); j.activate(valid); val next=DatabaseMigrationJournal(s,d); check(next.stage()==DatabaseMigrationJournal.Stage.ACTIVE); check(next.selectActive { check(it.readText()=="verified") }==d.canonicalFile); check(s.readText()=="original") }
    test("active permits legitimate writes but no fallback") { s,d,j -> prepare(d,j); j.activate(valid); d.writeText("updated"); check(j.selectActive { check(it.readText()=="updated") }==d.canonicalFile); reject { j.selectActive { error("key lost") } }; d.delete(); reject { j.selectActive {} }; check(s.readText()=="original"); reject { j.begin() } }
    test("corrupt journal fails closed") { _,d,j -> prepare(d,j); File(d.path+".migration").appendText("x"); reject { j.stage() }; reject { j.selectActive {} }; reject { j.begin() } }
    test("lost journal never permits fallback") { s,d,j -> prepare(d,j); j.activate(valid); File(d.path+".migration").delete(); reject { j.selectActive {} }; reject { j.begin() }; check(s.readText()=="original") }
    test("no duplicate preparation or activation") { _,d,j -> prepare(d,j); reject { j.begin() }; j.activate(valid); reject { j.activate(valid) }; reject { j.markVerified(valid) } }
    test("loss of destination and journal blocks new migration") { s,d,j -> prepare(d,j); j.activate(valid); d.delete(); File(d.path+".migration").delete(); val next=DatabaseMigrationJournal(s,d); reject { next.stage() }; reject { next.begin() }; reject { next.selectActive {} }; check(s.readText()=="original") }
    test("missing cutover intent blocks active selection") { s,d,j -> prepare(d,j); j.activate(valid); File(s.path+".cutover").delete(); reject { j.stage() }; reject { j.selectActive {} } }
    test("corrupt cutover intent blocks active selection") { s,d,j -> prepare(d,j); j.activate(valid); File(s.path+".cutover").appendText("x"); reject { j.stage() }; reject { j.selectActive {} } }
    test("interruption between intent and active publication can resume") { s,d,j -> prepare(d,j); val marker=File(d.path+".migration"); val verified=marker.readBytes(); j.activate(valid); marker.writeBytes(verified); val next=DatabaseMigrationJournal(s,d); check(next.stage()==DatabaseMigrationJournal.Stage.VERIFIED); reject { next.selectActive {} }; next.activate(valid); check(next.selectActive {}==d.canonicalFile) }
    test("existing intent cannot approve changed source during resume") { s,d,j -> prepare(d,j); val marker=File(d.path+".migration"); val verified=marker.readBytes(); j.activate(valid); marker.writeBytes(verified); s.appendText("new"); reject { j.activate(valid) }; reject { j.selectActive {} } }
    test("dangling journal, intent and lock fail closed") { s,d,j ->
        for (marker in listOf(File(d.path+".migration"), File(s.path+".cutover"), File(d.path+".migration.lock"))) {
            Files.deleteIfExists(marker.toPath())
            Files.createSymbolicLink(marker.toPath(), File(s.parentFile,"missing").toPath())
            reject { j.stage() }; reject { j.begin() }
            check(Files.isSymbolicLink(marker.toPath()))
            Files.delete(marker.toPath())
        }
    }
    test("dangling sidecars block preparation") { s,d,j ->
        for (db in listOf(s,d)) {
            val sidecar = File(db.path+"-wal")
            Files.createSymbolicLink(sidecar.toPath(), File(s.parentFile,"missing").toPath())
            reject { j.begin() }; check(Files.isSymbolicLink(sidecar.toPath()))
            Files.delete(sidecar.toPath())
        }
    }
    test("database path alias and sidecar collision rejected") { s,d,_ ->
        Files.createSymbolicLink(d.toPath(), s.toPath())
        reject { DatabaseMigrationJournal(s,d) }
        Files.delete(d.toPath())
        reject { DatabaseMigrationJournal(s, File(s.path+"-wal")) }
        check(s.readText()=="original")
    }
    test("symlink substituted after activation cannot be selected") { s,d,j ->
        prepare(d,j); j.activate(valid)
        d.delete(); Files.createSymbolicLink(d.toPath(),s.toPath())
        reject { j.selectActive {} }; check(s.readText()=="original")
    }
    println("Database migration journal: $passed checks passed (JVM fixture; not SQLCipher)")
}
