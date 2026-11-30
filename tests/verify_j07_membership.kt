import com.altamam.app.model.MembershipPeriod
import com.altamam.app.util.EffectiveShiftVersion
import com.altamam.app.util.MonthlyShiftPolicy
import java.time.YearMonth

fun main() {
    val month=YearMonth.of(2026,11)
    val periods=listOf(MembershipPeriod("2026-11-01","2026-11-10"),MembershipPeriod("2026-11-20",null))
    val history=listOf(EffectiveShiftVersion("2026-11-01","A","الأول"),EffectiveShiftVersion("2026-11-20","B","الثاني"))
    val all=MonthlyShiftPolicy.project(month,"2026-11-01",null,history,null,periods)
    check(all.includedDays==(1..10).toSet()+(20..30).toSet())
    check((11..19).none { it in all.includedDays || it in all.outsideSelectedShiftDays })
    val first=MonthlyShiftPolicy.project(month,"2026-11-01",null,history,"A",periods)
    check(first.includedDays==(1..10).toSet() && first.outsideSelectedShiftDays==(20..30).toSet())
    val second=MonthlyShiftPolicy.project(month,"2026-11-01",null,history,"B",periods)
    check(second.includedDays==(20..30).toSet() && second.outsideSelectedShiftDays==(1..10).toSet())
    check(periods.first().contains("2026-11-10") && !periods.first().contains("2026-11-11"))
    check(!periods.last().contains("2026-11-19") && periods.last().contains("2026-11-20"))
    val adjacent=listOf(MembershipPeriod("2026-11-01","2026-11-10"),MembershipPeriod("2026-11-11",null))
    check(!adjacent.last().contains("2026-11-10")) // no previous-period rollover anchor
    val cross=listOf(MembershipPeriod("2026-10-28","2026-11-02"),MembershipPeriod("2026-12-03",null))
    check(MonthlyShiftPolicy.project(month,"2026-10-28",null,history,null,cross).includedDays==setOf(1,2))
    println("PASS: 8 membership projection, shift-filter and period-boundary checks")
}
