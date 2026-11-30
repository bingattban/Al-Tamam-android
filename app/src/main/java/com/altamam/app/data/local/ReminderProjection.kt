package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase
import com.altamam.app.model.SmartNotification
import com.altamam.app.util.AlertPresentationPolicy
import com.altamam.app.util.DateUtils
import org.json.JSONObject
import java.time.Instant

/** Read-only projections. Session authorization and transactions belong to the caller. */
internal fun reminderModel(id: String, value: JSONObject, userId: String, legacyReadIds: Set<String>): SmartNotification? {
    if (value.optBoolean("deleted")) return null
    val reminderDate = if (value.has("reminder_date")) value.getString("reminder_date") else null
    val time = value.optString("reminder_time", "00:00")
    val repeats = value.optInt("repeat_count", 1)
    val interval = if (value.has("interval_minutes")) value.optInt("interval_minutes", -1) else 5
    if (reminderDate != null && !DateUtils.isValidIsoDate(reminderDate)) return null
    if (!AlertPresentationPolicy.validReminderTime(time) || repeats !in 1..100 || !AlertPresentationPolicy.validReminderInterval(interval)) return null
    val progress = value.optJSONObject("deliveries")?.optJSONObject(userId)
    val count = progress?.getInt("count") ?: if (!value.has("repeat_count") && id in legacyReadIds) 1 else 0
    val next = progress?.getLong("next_at") ?: 0L
    return SmartNotification(id, value.getString("title"), value.getString("message"), "info", null,
        isRead = count >= repeats, isReminderNote = true, reminderDate = reminderDate, reminderTime = time,
        reminderRepeatCount = repeats, reminderStopped = value.optBoolean("stopped"), reminderShownCount = count, reminderNextAt = next, reminderIntervalMinutes = interval)
}


internal fun readReminderNotes(db: SQLiteDatabase, userId: String, legacyReadIds: Set<String>): List<SmartNotification> {
    val notes = mutableListOf<Pair<String, SmartNotification>>()
    ReminderStorageV8.scan(db, userId) { id, value ->
        reminderModel(id, value, userId, legacyReadIds)?.let { notes.add(value.getString("created_at") to it) }
    }
    return notes.sortedByDescending { it.first }.map { it.second }
}

/** Equivalent to reversing the stable descending list, without retaining or sorting every note. */
internal fun readNextReminderPopup(db: SQLiteDatabase, userId: String, legacyReadIds: Set<String>, now: Instant): SmartNotification? {
    var best: SmartNotification? = null
    var bestCreatedAt: String? = null
    ReminderStorageV8.scan(db, userId) { id, value ->
        val note = reminderModel(id, value, userId, legacyReadIds)
        if (note != null && AlertPresentationPolicy.canPresentReminder(note, now)) {
            val createdAt = value.getString("created_at")
            val previous = bestCreatedAt
            // For equal timestamps, the later scanned row won in the original reversed list.
            if (previous == null || createdAt <= previous) {
                best = note
                bestCreatedAt = createdAt
            }
        }
    }
    return best
}
