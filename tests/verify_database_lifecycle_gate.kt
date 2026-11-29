import com.altamam.app.security.DatabaseLifecycleGate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

fun main() {
    var passed = 0
    fun test(name: String, action: () -> Unit) { action(); passed++; println("PASS: $name") }
    fun reject(action: () -> Unit) { check(runCatching(action).isFailure) }
    fun overlap(first: ((() -> Unit) -> Unit), second: () -> Unit) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val worker = thread {
            try { first { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) } }
            catch (e: Throwable) { failure.set(e); entered.countDown() }
        }
        try { check(entered.await(5, TimeUnit.SECONDS)); check(failure.get() == null); second() }
        finally { release.countDown(); worker.join(6000); check(!worker.isAlive) }
        failure.get()?.let { throw it }
    }
    val gate = DatabaseLifecycleGate()
    test("normal database lease returns value") { check(gate.withDatabase { 42 } == 42) }
    test("concurrent normal leases allowed") { overlap({ gate.withDatabase(it) }) { gate.withDatabase {} } }
    test("migration rejects outstanding database work without interruption") { overlap({ gate.withDatabase(it) }) { var ran=false; reject { gate.withMigration { ran=true } }; check(!ran); gate.withDatabase {} }; gate.withMigration {} }
    test("background database work rejected while migration owns lease") { overlap({ gate.withMigration(it) }) { var ran=false; reject { gate.withDatabase { ran=true } }; check(!ran) }; gate.withDatabase {} }
    test("concurrent migration rejected") { overlap({ gate.withMigration(it) }) { var ran=false; reject { gate.withMigration { ran=true } }; check(!ran) } }
    test("database failure releases lease") { reject { gate.withDatabase { error("failure") } }; gate.withMigration {} }
    test("migration failure releases lease") { reject { gate.withMigration { error("failure") } }; gate.withDatabase {} }
    test("no nested upgrade or read") { gate.withDatabase { reject { gate.withMigration {} }; reject { gate.withDatabase {} } } }
    test("no nested downgrade or write") { gate.withMigration { reject { gate.withDatabase {} }; reject { gate.withMigration {} } } }
    println("Database lifecycle gate: $passed checks passed (JVM; process-local)")
}
