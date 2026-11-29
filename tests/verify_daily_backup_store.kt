import android.content.Context
import com.altamam.app.security.DailyBackupStore
import java.nio.file.Files
import java.time.LocalDate
import com.altamam.app.data.local.checkDailyPublication
import com.altamam.app.security.SecurityUtils

fun main() {
    val folder = Files.createTempDirectory("altamam-daily-test").toFile()
    try {
        val context = object : Context() { override val noBackupFilesDir = folder }
        val store = DailyBackupStore(context)
        check(!store.configured && store.copies().isEmpty())
        val first = LocalDate.of(2026, 11, 1)
        repeat(9) { store.save(first.plusDays(it.toLong()), byteArrayOf(it.toByte())); store.prune() }
        check(store.copies().size == 7)
        check(store.copies().first().readBytes().contentEquals(byteArrayOf(8)))
        check(!store.forDay(first).exists())
        store.save(first.plusDays(8), byteArrayOf(42)); store.prune()
        check(store.copies().size == 7 && store.copies().first().readBytes().contentEquals(byteArrayOf(42)))
        // A failed retention attempt preserves every file and can be retried independently.
        store.save(first.plusDays(9), byteArrayOf(9))
        check(store.copies().size == 8)
        check(runCatching { store.prune { false } }.isFailure)
        check(store.copies().size == 8)
        store.prune()
        check(store.copies().size == 7)
        val day = first.plusDays(10)
        val bytes = ByteArray(100) { it.toByte() }
        val digest = SecurityUtils.sha256Hex(bytes)
        check(!checkDailyPublication(store.forDay(day), digest))
        store.save(day, bytes)
        check(checkDailyPublication(store.forDay(day), digest))
        val syncs = mutableListOf<java.io.File>()
        check(checkDailyPublication(store.forDay(day), digest) { syncs.add(it) })
        check(syncs == listOf(store.forDay(day).parentFile, folder))
        for (failAt in 1..2) {
            var calls = 0
            check(runCatching { checkDailyPublication(store.forDay(day), digest) {
                if (++calls == failAt) throw java.io.IOException("simulated directory sync failure")
            } }.isFailure)
            check(store.forDay(day).readBytes().contentEquals(bytes))
            check(checkDailyPublication(store.forDay(day), digest))
        }
        var synced = false
        check(!checkDailyPublication(store.forDay(day.plusDays(1)), digest) { synced = true })
        check(!synced)
        check(runCatching { checkDailyPublication(store.forDay(day), "0".repeat(64)) }.isFailure)
        store.forDay(day).writeBytes(bytes.copyOf(20))
        check(runCatching { checkDailyPublication(store.forDay(day), digest) }.isFailure)
        check(folder.walkTopDown().none { it.name.endsWith(".tmp") })
        println("Daily backup store: filesystem checks passed (Android Keystore not simulated)")
    } finally { folder.deleteRecursively() }
}
