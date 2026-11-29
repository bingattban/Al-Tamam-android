import com.altamam.app.util.*
import com.altamam.app.model.MonthArchiveState
import java.time.LocalDate
import java.time.YearMonth

fun main() {
    var count = 0
    fun test(label: String, passed: Boolean) { check(passed) { label }; count++; println("PASS: $label") }
    fun hash(vararg fields: String?): String = CorrectionFingerprint().apply { add(*fields) }.finish()
    test("delimiter ambiguity rejected", hash("a|b", "c") != hash("a", "b|c"))
    test("null and literal null distinguished", hash(null) != hash("null"))
    test("null and empty distinguished", hash(null) != hash(""))
    test("field order is preserved", hash("a", "b") != hash("b", "a"))
    test("Arabic UTF-8 and punctuation deterministic", hash("سبب | ؛", "؟") == hash("سبب | ؛", "؟"))
    test("additional blank field is significant", hash("a") != hash("a", ""))
    test("session replacement invalidates token", hash("session-a", "2026-11-27") != hash("session-b", "2026-11-27"))
    test("official day change invalidates token", hash("session-a", "2026-11-27") != hash("session-a", "2026-11-28"))
    test("SHA-256 format", hash("a").matches(Regex("[0-9a-f]{64}")))
    val day = LocalDate.parse("2026-03-09")
    val feb = YearMonth.of(2026, 2)
    test("last day of February is editable on March 9", DateUtils.isWithinStandardCorrectionWindow(feb.atEndOfMonth(),day))
    test("February is preliminarily closed on March 9", DateUtils.getMonthArchiveState(feb,day)==MonthArchiveState.PRELIM_CLOSED)
    test("February locks on March 10", DateUtils.getMonthArchiveState(feb,day.plusDays(1))==MonthArchiveState.LOCKED)
    test("last day of February outside window on March 10", !DateUtils.isWithinStandardCorrectionWindow(feb.atEndOfMonth(),day.plusDays(1)))
    val leap = YearMonth.of(2028,2)
    test("leap year boundary", DateUtils.getMonthArchiveState(leap, LocalDate.parse("2028-03-09"))==MonthArchiveState.PRELIM_CLOSED)
    test("year boundary", DateUtils.getMonthArchiveState(YearMonth.of(2026,12), LocalDate.parse("2027-01-10"))==MonthArchiveState.LOCKED)
    println("06D: $count / $count passed")
}
