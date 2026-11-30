package com.altamam.app.util

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Counts verified holes between official eligible dates without materializing all calendar days.
 * Attendance dates must be supplied in ascending order. Removed members are checked only until
 * their removal date. Missing days are NOT absence/presence records and are never inserted.
 */
class AttendanceGapAnalyzer(private val firstEligible: LocalDate, private val lastEligible: LocalDate) {
    data class Result(val count: Long, val firstDate: LocalDate?, val lastDate: LocalDate?)

    private var previousDate = firstEligible.minusDays(1)
    private var missingCount = 0L
    private var firstGap: LocalDate? = null
    private var lastGap: LocalDate? = null
    private var finished = false

    fun accept(recordedDate: LocalDate) {
        check(!finished) { "لا يمكن إضافة تاريخ بعد إنهاء الفحص" }
        if (lastEligible < firstEligible || recordedDate < firstEligible || recordedDate > lastEligible) return
        require(recordedDate > previousDate) { "تواريخ سجلات الحضور غير مرتبة أو مكررة" }
        addGapUntil(recordedDate.minusDays(1))
        previousDate = recordedDate
    }

    fun finish(): Result {
        if (!finished) {
            if (lastEligible >= firstEligible) addGapUntil(lastEligible)
            finished = true
        }
        return Result(missingCount, firstGap, lastGap)
    }

    private fun addGapUntil(end: LocalDate) {
        val start = previousDate.plusDays(1)
        if (end < start) return
        missingCount += ChronoUnit.DAYS.between(start, end) + 1
        if (firstGap == null) firstGap = start
        lastGap = end
    }
}
