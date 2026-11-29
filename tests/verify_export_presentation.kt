import com.altamam.app.model.Employee
import com.altamam.app.model.EmployeePeriodReport
import com.altamam.app.util.ExportPresentation
import com.altamam.app.util.DateUtils
import java.time.YearMonth

fun main() {
    val e = Employee("demo", "0042", "جندي", "محمد صالح أحمد سالم", "s", "الأول", "2026-11-01")
    val rep = EmployeePeriodReport(e, "2026-11-01", "2026-11-30", 30, 0, 0, 30, emptyList())
    for (m in 1..12) check(ExportPresentation.monthlyFileName(YearMonth.of(2026,m)) == "التمام الشهري لشهر ${DateUtils.arabicMonthName(m)} 2026.xlsx")
    check(ExportPresentation.reportFileName(listOf(rep)) == "التقرير لـ محمد صالح أحمد سالم للفترة من 01-11-2026 إلى 30-11-2026.pdf")
    check(ExportPresentation.reportFileName(listOf(rep, rep.copy(startDate="2026-10-01",endDate="2026-12-01"))) == "تقرير التمام لعدد 2 أفراد للفترة من 01-10-2026 إلى 01-12-2026.pdf")
    check(ExportPresentation.reportFileName(listOf(rep.copy(employee=e.copy(fullName=" أ/ب\\ج:د\u202e\n ")))) == "التقرير لـ أ ب ج د للفترة من 01-11-2026 إلى 30-11-2026.pdf")
    check(ExportPresentation.reportFileName(listOf(rep.copy(employee=e.copy(fullName="س".repeat(300))))).toByteArray().size <= 255)
    check(ExportPresentation.reportFileName(listOf(rep.copy(employee=e.copy(fullName="/?")))).contains("التقرير لـ فرد"))
    check(runCatching { ExportPresentation.reportFileName(emptyList()) }.isFailure)
    val layouts = listOf(listOf(44f,92f,86f,212f,104f,232f),listOf(44f,92f,86f,212f,104f,116f,116f),listOf(44f,176f,78f,472f),listOf(44f,176f,78f,238f,234f))
    for (widths in layouts) {
        var offset = 0f
        var right = 770f
        for (w in widths) {
            val x = ExportPresentation.rtlLeft(770f,offset,w)
            check(x+w == right && x >= 0)
            right=x; offset += w
        }
        check(right == 0f && offset == 770f)
    }
    check(ExportPresentation.rtlLeft(770f, 44f, 176f) == 550f)
    println("PASS 12 month names, individual/group PDF names, unsafe and long names, all four RTL row layouts")
}
