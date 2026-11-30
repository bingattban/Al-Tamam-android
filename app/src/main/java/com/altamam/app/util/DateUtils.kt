package com.altamam.app.util

import com.altamam.app.model.MonthArchiveState
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.Instant
import java.time.ZoneId
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

object DateUtils {

    /** Owner-approved official calendar/time zone (Yemen), independent of the device zone. */
    val OFFICIAL_ZONE_ID: ZoneId = ZoneId.of("Asia/Aden")

    val ISO_DATE: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE
    val ISO_DATETIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    fun today(): LocalDate = LocalDate.now(OFFICIAL_ZONE_ID)

    fun todayStr(): String = today().format(ISO_DATE)

    /** Local display only; persisted events must use nowEventTimestamp. */
    fun nowDateTimeStr(): String = LocalDateTime.now(OFFICIAL_ZONE_ID).format(ISO_DATETIME)

    /** Fixed-width offset-aware timestamp, preserving the chronological order in Yemen. */
    fun nowEventTimestamp(): String = java.time.OffsetDateTime.now(OFFICIAL_ZONE_ID)
        .format(DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ssXXX"))

    /** Compute the next official midnight in Yemen, strictly after the reference instant. */
    fun nextDailyRolloverInstant(reference: Instant = Instant.now()): Instant {
        val inYemen = reference.atZone(OFFICIAL_ZONE_ID)
        val midnightCheck = inYemen.toLocalDate().atStartOfDay(OFFICIAL_ZONE_ID)
        return (if (midnightCheck.toInstant().isAfter(reference)) midnightCheck else midnightCheck.plusDays(1)).toInstant()
    }

    fun parseDate(dateStr: String): LocalDate = LocalDate.parse(dateStr.trim(), ISO_DATE)

    fun formatDate(date: LocalDate): String = date.format(ISO_DATE)

    fun isValidIsoDate(value: String): Boolean = try {
        LocalDate.parse(value, ISO_DATE).format(ISO_DATE) == value && value.length == 10
    } catch (_: Exception) {
        false
    }

    /**
     * Normal correction window: target date must be within the last 10 days relative to today
     * (today plus the 9 immediately preceding calendar days; 10 dates total).
     */
    fun isWithinStandardCorrectionWindow(targetDate: LocalDate, referenceToday: LocalDate = today()): Boolean {
        val diff = ChronoUnit.DAYS.between(targetDate, referenceToday)
        return diff in 0..9
    }

    fun getMonthArchiveState(yearMonth: YearMonth, referenceToday: LocalDate = today()): MonthArchiveState {
        val currentYm = YearMonth.from(referenceToday)
        if (yearMonth >= currentYm) return MonthArchiveState.OPEN
        val lastDayOfMonth = yearMonth.atEndOfMonth()
        val diff = ChronoUnit.DAYS.between(lastDayOfMonth, referenceToday)
        return if (diff <= 9) MonthArchiveState.PRELIM_CLOSED else MonthArchiveState.LOCKED
    }

    fun arabicDayName(dayOfWeek: DayOfWeek): String = when (dayOfWeek) {
        DayOfWeek.SATURDAY -> "السبت"
        DayOfWeek.SUNDAY -> "الأحد"
        DayOfWeek.MONDAY -> "الاثنين"
        DayOfWeek.TUESDAY -> "الثلاثاء"
        DayOfWeek.WEDNESDAY -> "الأربعاء"
        DayOfWeek.THURSDAY -> "الخميس"
        DayOfWeek.FRIDAY -> "الجمعة"
    }

    /** Calendar presentation only: seven columns, Saturday through Friday; null means padding. */
    fun calendarWeeks(month: YearMonth): List<List<Int?>> {
        val offset = (month.atDay(1).dayOfWeek.value - DayOfWeek.SATURDAY.value + 7) % 7
        val cells = MutableList<Int?>(offset) { null }
        cells.addAll((1..month.lengthOfMonth()).toList())
        while (cells.size % 7 != 0) cells.add(null)
        return cells.chunked(7)
    }

    fun arabicMonthName(month: Int): String = when (month) {
        1 -> "يناير"
        2 -> "فبراير"
        3 -> "مارس"
        4 -> "أبريل"
        5 -> "مايو"
        6 -> "يونيو"
        7 -> "يوليو"
        8 -> "أغسطس"
        9 -> "سبتمبر"
        10 -> "أكتوبر"
        11 -> "نوفمبر"
        12 -> "ديسمبر"
        else -> month.toString()
    }

    fun formatOfficialArabicHeader(date: LocalDate = today()): String {
        return "${arabicDayName(date.dayOfWeek)}، ${date.dayOfMonth} ${arabicMonthName(date.monthValue)} ${date.year} (${formatDate(date)})"
    }

    fun formatYearMonthArabic(ym: YearMonth): String =
        "${arabicMonthName(ym.monthValue)} ${ym.year}"

    /** Match the grant-sync pilot limits before materializing days or writing records. */
    fun isWithinGrantPilotLimits(start: LocalDate, end: LocalDate, memberCount: Int): Boolean {
        if (start.year !in 1..9999 || end.year !in 1..9999 || memberCount !in 1..500) return false
        val days = ChronoUnit.DAYS.between(start, end) + 1
        return days in 1L..366L && days * memberCount <= 20_000L
    }

    fun datesBetweenInclusive(start: LocalDate, end: LocalDate): List<LocalDate> {
        if (end.isBefore(start)) return emptyList()
        val list = mutableListOf<LocalDate>()
        var cur = start
        while (!cur.isAfter(end)) {
            list.add(cur)
            cur = cur.plusDays(1)
        }
        return list
    }
}
