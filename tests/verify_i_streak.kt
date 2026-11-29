import com.altamam.app.model.StreakInfo

fun main() {
    val days = (1..6).map { "2026-01-0$it" to if (it == 5) "absent" else "present" }
    check(StreakInfo.fromDescending("2026-01-04", "present", days.take(4).asReversed().asSequence()) == StreakInfo("present", "2026-01-01", 4))
    check(StreakInfo.fromDescending("2026-01-06", "present", days.asReversed().asSequence()) == StreakInfo("present", "2026-01-06", 1))
    check(StreakInfo.fromDescending("2026-01-04", "present", sequenceOf("2026-01-04" to "present", "2026-01-02" to "present")).daysCount == 1)
    check(StreakInfo.fromDescending("2026-03-01", "pending", sequenceOf("2026-03-01" to "pending", "2026-02-28" to "pending")).daysCount == 2)
    check(runCatching { StreakInfo.fromDescending("2026-01-04", "present", emptySequence()) }.isFailure)
    println("T10: 5/5 production streak-rule assertions passed")
}
