import com.altamam.app.model.SmartNotification
import com.altamam.app.util.AlertPresentationPolicy
import java.time.Instant
import java.time.LocalDate
import java.util.TimeZone

fun main() {
    var count = 0
    fun ok(value: Boolean, label: String) { check(value) { label }; count++ }
    val date = "2026-11-25"
    val alert = SmartNotification("id", "title", "message", "warning", "emp", expirationDate = date)
    val other = alert.copy(id = "pending", expirationDate = null)
    fun at(s: String) = Instant.parse(s)
    val before = at("2026-11-25T20:29:59Z")
    val threshold = at("2026-11-25T20:30:00Z")
    val end = at("2026-11-25T21:00:00Z")
    ok(AlertPresentationPolicy.expirationInstant(LocalDate.parse(date)) == end, "inclusive Yemen end date")
    ok(!AlertPresentationPolicy.isDue(alert, 30, before), "not early")
    ok(AlertPresentationPolicy.isDue(alert, 30, threshold), "exact threshold")
    ok(AlertPresentationPolicy.isDue(alert, 30, end.minusMillis(1)), "last eligible instant")
    ok(!AlertPresentationPolicy.isDue(alert, 30, end), "expired notice stops")
    ok(AlertPresentationPolicy.isDue(alert, 0, before), "zero means immediate")
    ok(!AlertPresentationPolicy.isDue(alert.copy(isRead = true), 0, before), "read stays quiet")
    ok(!AlertPresentationPolicy.isDue(other, 0, before), "non-expiry warning unchanged")
    ok(!AlertPresentationPolicy.isDue(alert.copy(expirationDate = "invalid"), 0, before), "invalid metadata ignored")
    ok(AlertPresentationPolicy.nextRefreshMillis(listOf(alert), 30, before, emptySet()) == 1000L, "scheduled threshold")
    ok(AlertPresentationPolicy.nextRefreshMillis(listOf(alert), 30, threshold, setOf("id")) > 0, "no repeated immediate task")
    ok(AlertPresentationPolicy.nextRefreshMillis(listOf(alert), 0, end.minusMillis(1), setOf("id")) == 1L, "midnight refresh")
    ok(AlertPresentationPolicy.isDue(alert, 1440, end.minusSeconds(86400)), "one day lead")
    ok(!AlertPresentationPolicy.isDue(alert, 1440, end.minusSeconds(86401)), "one day boundary")
    val note = other.copy(id = "reminder_note_test", isReminderNote = true)
    ok(AlertPresentationPolicy.isDue(note, 30, before), "new reminder immediate")
    ok(!AlertPresentationPolicy.isDue(note.copy(isRead = true), 30, before), "read reminder quiet")
    val scheduled = note.copy(reminderDate = "2026-11-26")
    ok(!AlertPresentationPolicy.isDue(scheduled, 1440, end.minusMillis(1)), "scheduled note not early even with lead")
    ok(AlertPresentationPolicy.isDue(scheduled, 0, end), "scheduled note exactly Yemen midnight")
    ok(AlertPresentationPolicy.isDue(scheduled, 0, end.plusSeconds(86400)), "missed date remains due")
    ok(!AlertPresentationPolicy.isDue(scheduled.copy(isRead = true), 0, end), "scheduled read quiet")
    ok(!AlertPresentationPolicy.isDue(note.copy(reminderDate = "2026-02-30"), 0, end), "invalid scheduled date hidden")
    ok(!AlertPresentationPolicy.isVisible(scheduled, LocalDate.parse(date)), "future note not visible")
    ok(AlertPresentationPolicy.isVisible(note, LocalDate.parse(date)), "legacy note visible")
    ok(AlertPresentationPolicy.nextRefreshMillis(listOf(scheduled), 0, end.minusMillis(1), emptySet()) == 1L, "midnight refresh with no lead")
    val popup = scheduled.copy(reminderTime="14:30", reminderRepeatCount=3)
    val first = at("2026-11-26T11:30:00Z")
    ok(!AlertPresentationPolicy.canPresentReminder(popup, first.minusMillis(1)), "not before scheduled hour")
    ok(AlertPresentationPolicy.canPresentReminder(popup, first), "exact Yemen hour")
    ok(!AlertPresentationPolicy.canPresentReminder(popup.copy(reminderStopped=true), first), "stopped note hidden")
    ok(!AlertPresentationPolicy.canPresentReminder(popup.copy(reminderShownCount=3), first), "limit respected")
    val nextAt = AlertPresentationPolicy.nextReminderAt(first, 5)
    val repeated = popup.copy(reminderShownCount=1, reminderNextAt=nextAt)
    ok(!AlertPresentationPolicy.canPresentReminder(repeated, Instant.ofEpochMilli(nextAt-1)), "no repeat before cooldown")
    ok(AlertPresentationPolicy.canPresentReminder(repeated, Instant.ofEpochMilli(nextAt)), "next repeat due")
    ok(!AlertPresentationPolicy.canPresentReminder(popup.copy(reminderTime="24:00"), first), "invalid hour rejected")
    ok(!AlertPresentationPolicy.canPresentReminder(popup.copy(reminderRepeatCount=101), first), "invalid count rejected")
    ok(!AlertPresentationPolicy.canPresentReminder(popup.copy(reminderShownCount=-1), first), "invalid progress rejected")
    ok(!AlertPresentationPolicy.canPresentReminder(popup.copy(reminderNextAt=-1), first), "invalid timestamp rejected")
    ok(AlertPresentationPolicy.canPresentReminder(popup, first.plusSeconds(86400)), "missed time recovered")
    ok(AlertPresentationPolicy.canPresentReminder(popup.copy(reminderShownCount=2), first), "last permitted repeat")
    for (minutes in listOf(5, 15, 30, 45, 60)) {
        val next = AlertPresentationPolicy.nextReminderAt(first, minutes)
        ok(next == first.plusSeconds(minutes * 60L).toEpochMilli(), "interval $minutes exact")
        val repeat = popup.copy(reminderIntervalMinutes=minutes, reminderShownCount=1, reminderNextAt=next)
        ok(!AlertPresentationPolicy.canPresentReminder(repeat, Instant.ofEpochMilli(next-1)), "interval $minutes not early")
        ok(AlertPresentationPolicy.canPresentReminder(repeat, Instant.ofEpochMilli(next)), "interval $minutes due")
    }
    for (minutes in listOf(0, 10, 61, -1)) {
        ok(!AlertPresentationPolicy.canPresentReminder(popup.copy(reminderIntervalMinutes=minutes), first), "invalid interval $minutes")
        ok(runCatching { AlertPresentationPolicy.nextReminderAt(first, minutes) }.isFailure, "invalid interval rejected $minutes")
    }
    ok(AlertPresentationPolicy.reminderState(popup, first.minusMillis(1)) == AlertPresentationPolicy.ReminderState.SCHEDULED, "scheduled label")
    ok(AlertPresentationPolicy.reminderState(popup, first) == AlertPresentationPolicy.ReminderState.DUE, "due label at exact time")
    ok(AlertPresentationPolicy.reminderState(popup.copy(reminderStopped=true), first.minusMillis(1)) == AlertPresentationPolicy.ReminderState.STOPPED, "stopped overrides schedule")
    ok(AlertPresentationPolicy.reminderState(popup.copy(reminderShownCount=3), first) == AlertPresentationPolicy.ReminderState.DUE, "one account completion is not global completion")
    ok(AlertPresentationPolicy.reminderState(note, first) == AlertPresentationPolicy.ReminderState.DUE, "legacy immediate label")
    val previous = TimeZone.getDefault()
    try {
        TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
        ok(AlertPresentationPolicy.isDue(alert, 30, threshold), "device timezone independent")
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
        ok(AlertPresentationPolicy.expirationInstant(LocalDate.parse("2028-02-29")) == at("2028-02-29T21:00:00Z"), "leap day")
    } finally { TimeZone.setDefault(previous) }
    println("Alert presentation policy: $count / $count PASSED")
}
