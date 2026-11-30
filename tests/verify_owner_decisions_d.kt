/**
 * Deterministic Kotlin/JVM business tests for the owner's approved D03/D04c policies.
 * No Android emulator or SQLite mock; these exercise production policy functions.
 */
import com.altamam.app.model.MonthArchiveState
import com.altamam.app.util.DateUtils
import com.altamam.app.util.EffectiveShiftVersion
import com.altamam.app.util.MonthlyShiftPolicy
import java.time.LocalDate
import java.time.YearMonth

private var passed = 0
private fun verify(label: String, body: () -> Unit) {
    body()
    passed++
    println("PASS $passed: $label")
}

private val month = YearMonth.of(2026, 11)
private val versions = listOf(
    EffectiveShiftVersion("2026-10-15", "A", "الصباحي"),
    EffectiveShiftVersion("2026-11-15", "B", "المسائي")
)
private fun project(filter: String? = null) = MonthlyShiftPolicy.project(
    month, "2026-11-01", null, versions, filter
)

fun main() {
    verify("all shifts: every eligible day included") {
        val r = project()
        check(r.includedDays == (1..30).toSet())
        check(r.outsideSelectedShiftDays.isEmpty())
        check(r.displayShiftName == "الصباحي ← المسائي")
    }
    verify("shift A: strictly first 14 calendar days") {
        val r = project("A")
        check(r.includedDays == (1..14).toSet())
        check(r.outsideSelectedShiftDays == (15..30).toSet())
        check(r.displayShiftName == "الصباحي")
    }
    verify("shift B: transfer date belongs to new shift") {
        val r = project("B")
        check(r.includedDays == (15..30).toSet())
        check(r.outsideSelectedShiftDays == (1..14).toSet())
        check(r.displayShiftName == "المسائي")
    }
    verify("an unrelated shift does not include employee") {
        val r = project("C")
        check(r.includedDays.isEmpty())
        check(r.outsideSelectedShiftDays.size == 30)
    }
    verify("joining and removal exclude ineligible days") {
        val r = MonthlyShiftPolicy.project(month, "2026-11-10", "2026-11-20", versions, "A")
        check(r.includedDays == (10..14).toSet())
        check(r.outsideSelectedShiftDays == (15..20).toSet())
        check(1 !in r.outsideSelectedShiftDays && 21 !in r.outsideSelectedShiftDays)
    }
    verify("same-date changes use final timestamp-ordered snapshot") {
        val v = versions + EffectiveShiftVersion("2026-11-15", "C", "ليلي")
        val r = MonthlyShiftPolicy.project(month, "2026-11-01", null, v, "C")
        check(r.includedDays == (15..30).toSet())
        check(r.displayShiftName == "ليلي")
    }
    verify("back transfer appears twice in history but only one row") {
        val v = versions + EffectiveShiftVersion("2026-11-25", "A", "الصباحي")
        val r = MonthlyShiftPolicy.project(month, "2026-11-01", null, v, null)
        check(r.displayShiftName == "الصباحي ← المسائي ← الصباحي")
        check(r.includedDays.size == 30)
    }
    verify("historical rename is not replaced with current shift label") {
        val v = versions + EffectiveShiftVersion("2026-11-20", "B", "المسائي الجديد")
        val r = MonthlyShiftPolicy.project(month, "2026-11-01", null, v, "B")
        check(r.displayShiftName == "المسائي ← المسائي الجديد")
        check(r.includedDays == (15..30).toSet())
    }
    verify("missing employee history is not guessed from current master shift") {
        val noHistory = MonthlyShiftPolicy.project(month, "2026-11-01", null, emptyList(), "B")
        check(noHistory.includedDays.isEmpty())
        val all = MonthlyShiftPolicy.project(month, "2026-11-01", null, emptyList(), null)
        check(all.displayShiftName == "شفت غير موثق تاريخيا")
        check(all.includedDays.size == 30)
    }
    verify("December to January cross-year shift") {
        val v = listOf(EffectiveShiftVersion("2026-12-15", "A", "أ"), EffectiveShiftVersion("2027-01-03", "B", "ب"))
        val r = MonthlyShiftPolicy.project(YearMonth.of(2027, 1), "2026-12-15", null, v, "B")
        check(r.includedDays == (3..31).toSet())
    }
    verify("February leap-year month length") {
        val v = listOf(EffectiveShiftVersion("2028-02-01", "A", "أ"))
        check(MonthlyShiftPolicy.project(YearMonth.of(2028, 2), "2028-02-01", null, v, "A").includedDays.size == 29)
    }
    val today = LocalDate.of(2026, 11, 3)
    verify("today within normal correction window") {
        check(DateUtils.isWithinStandardCorrectionWindow(today, today))
    }
    verify("9 days before today is within window") {
        check(DateUtils.isWithinStandardCorrectionWindow(today.minusDays(9), today))
    }
    verify("10 days before today is forbidden") {
        check(!DateUtils.isWithinStandardCorrectionWindow(today.minusDays(10), today))
    }
    verify("tomorrow is forbidden") {
        check(!DateUtils.isWithinStandardCorrectionWindow(today.plusDays(1), today))
    }
    verify("correction window crosses previous month") {
        check(DateUtils.isWithinStandardCorrectionWindow(LocalDate.of(2026, 10, 25), today))
        check(!DateUtils.isWithinStandardCorrectionWindow(LocalDate.of(2026, 10, 24), today))
    }
    verify("last month prelim until final eligible day") {
        check(DateUtils.getMonthArchiveState(YearMonth.of(2026, 10), LocalDate.of(2026, 11, 9)) == MonthArchiveState.PRELIM_CLOSED)
    }
    verify("last month locks immediately when no eligible correction date remains") {
        check(DateUtils.getMonthArchiveState(YearMonth.of(2026, 10), LocalDate.of(2026, 11, 10)) == MonthArchiveState.LOCKED)
    }
    verify("current month remains open") {
        check(DateUtils.getMonthArchiveState(YearMonth.of(2026, 11), today) == MonthArchiveState.OPEN)
    }
    println("SUCCESS: $passed owner-approved daily shift and correction-window checks")
}
