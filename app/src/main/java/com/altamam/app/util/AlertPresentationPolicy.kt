package com.altamam.app.util

import com.altamam.app.model.SmartNotification
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

/** Presentation only. Expiration dates are inclusive in the official Yemen calendar. */
object AlertPresentationPolicy {
    fun expirationInstant(endDate: LocalDate): Instant =
        endDate.plusDays(1).atStartOfDay(DateUtils.OFFICIAL_ZONE_ID).toInstant()

    private fun expirationOf(alert: SmartNotification): Instant? {
        val date = alert.expirationDate ?: return null
        if (!DateUtils.isValidIsoDate(date)) return null
        return expirationInstant(DateUtils.parseDate(date))
    }

    val REMINDER_INTERVAL_OPTIONS: List<Int> = listOf(5, 15, 30, 45, 60)
    fun validReminderInterval(minutes: Int): Boolean = minutes in REMINDER_INTERVAL_OPTIONS
    fun nextReminderAt(now: Instant, minutes: Int): Long {
        require(validReminderInterval(minutes))
        return now.plusSeconds(minutes * 60L).toEpochMilli()
    }
    const val MAX_REMINDER_REPEATS = 100
    fun validReminderTime(value: String): Boolean = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]").matches(value)

    fun reminderInstant(date: String, time: String): Instant? {
        if (!DateUtils.isValidIsoDate(date) || !validReminderTime(time)) return null
        return DateUtils.parseDate(date).atTime(LocalTime.parse(time)).atZone(DateUtils.OFFICIAL_ZONE_ID).toInstant()
    }

    enum class ReminderState { SCHEDULED, DUE, STOPPED }

    /** Administrative list status is schedule-wide, not completion for the current account. */
    fun reminderState(note: SmartNotification, now: Instant): ReminderState {
        if (note.reminderStopped) return ReminderState.STOPPED
        val scheduled = note.reminderDate?.let { reminderInstant(it, note.reminderTime) }
        return if (scheduled != null && now.isBefore(scheduled)) ReminderState.SCHEDULED else ReminderState.DUE
    }

    fun canPresentReminder(note: SmartNotification, now: Instant): Boolean {
        if (!note.isReminderNote || note.reminderStopped || note.reminderRepeatCount !in 1..MAX_REMINDER_REPEATS ||
            note.reminderShownCount !in 0 until note.reminderRepeatCount || note.reminderNextAt < 0L || !validReminderInterval(note.reminderIntervalMinutes) || !validReminderTime(note.reminderTime)) return false
        val date = note.reminderDate
        if (date != null && (reminderInstant(date, note.reminderTime)?.let { now.isBefore(it) } != false)) return false
        return now.toEpochMilli() >= note.reminderNextAt
    }

    fun isVisible(alert: SmartNotification, today: LocalDate): Boolean {
        if (!alert.isReminderNote) return true
        val date = alert.reminderDate ?: return true // legacy immediate note
        return DateUtils.isValidIsoDate(date) && !DateUtils.parseDate(date).isAfter(today)
    }

    fun isDue(alert: SmartNotification, leadMinutes: Int, now: Instant): Boolean {
        if (alert.isRead) return false
        if (alert.isReminderNote) return canPresentReminder(alert, now)
        val end = expirationOf(alert) ?: return false
        if (!now.isBefore(end)) return false
        val lead = leadMinutes.coerceIn(0, 1440)
        return lead == 0 || !now.isBefore(end.minusSeconds(lead * 60L))
    }

    /** Re-check at the next reminder or official midnight, with a bounded clock-change fallback. */
    fun nextRefreshMillis(alerts: List<SmartNotification>, leadMinutes: Int, now: Instant, shown: Set<String>): Long {
        var next = now.atZone(DateUtils.OFFICIAL_ZONE_ID).toLocalDate().plusDays(1)
            .atStartOfDay(DateUtils.OFFICIAL_ZONE_ID).toInstant()
        val lead = leadMinutes.coerceIn(0, 1440)
        if (lead > 0) for (alert in alerts) {
            if (alert.isRead || alert.id in shown) continue
            val threshold = expirationOf(alert)?.minusSeconds(lead * 60L) ?: continue
            if (threshold.isAfter(now) && threshold.isBefore(next)) next = threshold
        }
        return Duration.between(now, next).toMillis().coerceIn(1L, 900_000L)
    }
}
