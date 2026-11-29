import com.altamam.app.util.ReportDateRanges

fun main() {
    fun spans(vararg dates: String) = ReportDateRanges.group(dates.toList()).map { it.fromText to it.toText }
    check(spans().isEmpty())
    check(spans("2026-11-12") == listOf("12/11/2026" to "12/11/2026"))
    check(spans("2026-11-13", "2026-11-12", "2026-11-13", "2026-11-16", "2026-11-17") == listOf("12/11/2026" to "13/11/2026", "16/11/2026" to "17/11/2026"))
    check(spans("2028-02-28", "2028-02-29", "2028-03-01") == listOf("28/02/2028" to "01/03/2028"))
    check(spans("2026-12-31", "2027-01-01") == listOf("31/12/2026" to "01/01/2027"))
    check(runCatching { spans("2026-02-30") }.isFailure)
    println("PASS 6 report date range checks")
}
