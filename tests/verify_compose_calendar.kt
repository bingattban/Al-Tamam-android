import com.altamam.app.util.DateUtils
import java.time.DayOfWeek
import java.time.YearMonth

fun main() {
    var checks = 0
    for (year in 2024..2032) for (m in 1..12) {
        val month = YearMonth.of(year, m)
        val weeks = DateUtils.calendarWeeks(month)
        check(weeks.all { it.size == 7 }); checks++
        check(weeks.flatten().filterNotNull() == (1..month.lengthOfMonth()).toList()); checks++
        for ((index, day) in weeks.flatten().withIndex()) if (day != null) {
            val expected = DayOfWeek.SATURDAY.plus((index % 7).toLong())
            check(month.atDay(day).dayOfWeek == expected); checks++
        }
    }
    println("Calendar alignment: $checks checks over 108 months, including leap years.")
}
