package com.altamam.app.util

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Combine only adjacent recorded dates, never infer an unrecorded day. */
object ReportDateRanges {
    private val display = DateTimeFormatter.ofPattern("dd/MM/uuuu", Locale.ROOT)
    data class Span(val from: LocalDate, val to: LocalDate) {
        val fromText: String get() = from.format(display)
        val toText: String get() = to.format(display)
    }
    fun format(date: String): String = LocalDate.parse(date).format(display)
    fun group(dates: List<String>): List<Span> {
        val sorted = dates.map(LocalDate::parse).distinct().sorted()
        if (sorted.isEmpty()) return emptyList()
        val result = mutableListOf<Span>()
        var start = sorted.first()
        var end = start
        for (date in sorted.drop(1)) {
            if (date.toEpochDay() != end.toEpochDay() + 1) {
                result.add(Span(start, end))
                start = date
            }
            end = date
        }
        result.add(Span(start, end))
        return result
    }
}
