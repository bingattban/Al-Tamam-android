package com.altamam.app.util

import com.altamam.app.model.EmployeePeriodReport
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Presentation only: filenames and physical column coordinates, not attendance calculations. */
object ExportPresentation {
    private val dateFormat = DateTimeFormatter.ofPattern("dd-MM-uuuu", Locale.ROOT)
    private val forbidden = Regex("[\\p{Cc}\\p{Cf}<>:\"/\\\\|?*]")
    private val spaces = Regex("\\s+")

    fun monthlyFileName(month: YearMonth): String =
        "التمام الشهري لشهر ${DateUtils.formatYearMonthArabic(month)}.xlsx"

    fun reportFileName(reports: List<EmployeePeriodReport>): String {
        require(reports.isNotEmpty())
        val from = reports.minOf { DateUtils.parseDate(it.startDate) }
        val to = reports.maxOf { DateUtils.parseDate(it.endDate) }
        val title = if (reports.size == 1) "التقرير لـ ${safeName(reports.single().employee.fullName)}"
            else "تقرير التمام لعدد ${reports.size} أفراد"
        return "$title للفترة من ${from.format(dateFormat)} إلى ${to.format(dateFormat)}.pdf"
    }

    private fun safeName(raw: String): String {
        val cleaned = raw.replace(forbidden, " ").replace(spaces, " ").trim(' ', '.')
        // Keep a portable filename below typical 255-byte filesystem limits, without splitting code points.
        val limited = StringBuilder()
        var bytes = 0
        val points = cleaned.codePoints().iterator()
        while (points.hasNext()) {
            val part = String(Character.toChars(points.nextInt()))
            val size = part.toByteArray(Charsets.UTF_8).size
            if (bytes + size > 120) break
            limited.append(part)
            bytes += size
        }
        return limited.toString().trim(' ', '.').ifBlank { "فرد" }
    }

    /** The logical first column starts on the right, even when its content is numeric. */
    fun rtlLeft(totalWidth: Float, logicalOffset: Float, cellWidth: Float): Float =
        totalWidth - logicalOffset - cellWidth
}
