import com.altamam.app.util.FieldRuntimeJournal
import java.nio.file.Files
import java.io.File

fun main() {
    val dir = Files.createTempDirectory("field-runtime-fixture").toFile()
    try {
        val journal = FieldRuntimeJournal(dir, 512)
        journal.append(false, "APP_START")
        journal.append(true, "LOGIN_FAILED type=java.lang.IllegalStateException")
        journal.append(false, "invalid password=secret")
        journal.append(false, "APP_START\nPERSONAL_DATA")
        val first = journal.snapshot()
        check("OK APP_START" in first)
        check("ERROR LOGIN_FAILED type=java.lang.IllegalStateException" in first)
        check("secret" !in first && "PERSONAL_DATA" !in first)
        check(FieldRuntimeJournal(dir, 512).snapshot() == first)
        repeat(150) { journal.append(false, "APP_READY") }
        check(dir.listFiles()!!.all { it.length() <= 512 })
        check(dir.listFiles()!!.size <= 2)
        check("APP_START" !in journal.snapshot())
        check("APP_READY" in journal.snapshot())
        val current = File(dir, "current.log")
        current.appendText("2026-12-12T12:00:00Z OK PARTIAL")
        check("PARTIAL" !in journal.snapshot())
        current.writeBytes(ByteArray(513) { 65 })
        check("AAA" !in journal.snapshot())
        println("PASS: persistent bounded field journal, rejection and incomplete record handling")
    } finally { dir.deleteRecursively() }
}
