import com.altamam.app.util.AttendanceGapAnalyzer
import java.time.LocalDate

private fun date(s: String) = LocalDate.parse(s)
private var checks = 0
private fun checkThat(value: Boolean, what: String) {
    if (!value) error("FAIL: $what")
    checks++
}
fun main() {
    val allMissing = AttendanceGapAnalyzer(date("2026-11-01"), date("2026-11-11")).finish()
    checkThat(allMissing.count == 11L, "missing all days")
    checkThat(allMissing.firstDate == date("2026-11-01"), "first gap")
    checkThat(allMissing.lastDate == date("2026-11-11"), "last gap")

    val complete = AttendanceGapAnalyzer(date("2026-11-01"), date("2026-11-03"))
    listOf("2026-11-01", "2026-11-02", "2026-11-03").forEach { complete.accept(date(it)) }
    checkThat(complete.finish().count == 0L, "complete interval")

    val sparse = AttendanceGapAnalyzer(date("2026-01-01"), date("2026-01-10"))
    sparse.accept(date("2026-01-03"))
    sparse.accept(date("2026-01-08"))
    val gaps = sparse.finish()
    checkThat(gaps.count == 8L, "sparse gaps count")
    checkThat(gaps.firstDate == date("2026-01-01"), "sparse first")
    checkThat(gaps.lastDate == date("2026-01-10"), "sparse last")

    val removed = AttendanceGapAnalyzer(date("2025-01-01"), date("2025-01-03"))
    removed.accept(date("2025-01-02"))
    checkThat(removed.finish().count == 2L, "removed member interval ends at removal")
    checkThat(removed.finish().count == 2L, "finish idempotent")

    val futureJoin = AttendanceGapAnalyzer(date("2027-01-01"), date("2026-11-23"))
    checkThat(futureJoin.finish().count == 0L, "future join not eligible")

    val rangeBound = AttendanceGapAnalyzer(date("2026-02-01"), date("2026-02-03"))
    rangeBound.accept(date("2026-01-31"))
    rangeBound.accept(date("2026-02-04"))
    checkThat(rangeBound.finish().count == 3L, "outside records ignored")

    val unsorted = AttendanceGapAnalyzer(date("2026-02-01"), date("2026-02-03"))
    unsorted.accept(date("2026-02-02"))
    val rejected = try { unsorted.accept(date("2026-02-01")); false } catch (_: IllegalArgumentException) { true }
    checkThat(rejected, "unsorted dates rejected")

    val historical = AttendanceGapAnalyzer(date("2024-12-30"), date("2025-01-03"))
    historical.accept(date("2024-12-30"))
    historical.accept(date("2025-01-03"))
    checkThat(historical.finish().count == 3L, "year boundary")
    println("PASS: $checks Kotlin historical-gap checks")
}
