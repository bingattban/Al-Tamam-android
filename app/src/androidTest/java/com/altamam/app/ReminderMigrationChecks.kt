package com.altamam.app

import android.content.Context
import com.altamam.app.data.local.AlTamamDbHelper
import org.json.JSONObject
import java.util.UUID

/** Real Android V7 upgrade and rollback against disposable databases. */
object ReminderMigrationChecks {
    fun run(context: Context) {
        for (broken in listOf(false, true)) {
            val name = "DEMO-reminder-migration-${UUID.randomUUID()}.db"
            val id = "reminder_note_${UUID.randomUUID()}"
            val note = JSONObject().apply {
                put("title", "DEMO"); put("message", "DEMO message"); put("author", "DEMO")
                put("created_at", "2026-11-28 01:00:00"); put("reminder_date", "2026-11-28")
                put("reminder_time", "09:30"); put("repeat_count", 3); put("interval_minutes", 45)
                put("stopped", true); put("deleted", true)
                put("deliveries", JSONObject().put("removed-account", JSONObject().put("count", 2).put("next_at", 12345L)))
            }
            try {
                AlTamamDbHelper(context, name).use { helper ->
                    val db = helper.writableDatabase
                    db.execSQL("DROP TABLE reminder_deliveries"); db.execSQL("DROP TABLE reminder_notes")
                    db.execSQL("INSERT INTO system_meta VALUES (?,?)", arrayOf(id, note.toString()))
                    if (broken) db.execSQL("INSERT INTO system_meta VALUES (?,?)", arrayOf("reminder_note_${UUID.randomUUID()}", "invalid-json"))
                    db.version = 7
                }
                if (broken) {
                    check(runCatching { AlTamamDbHelper(context, name).use { it.writableDatabase } }.isFailure)
                    context.openOrCreateDatabase(name, 0, null).use { db ->
                        check(db.version == 7)
                        db.rawQuery("SELECT meta_value FROM system_meta WHERE meta_key=?", arrayOf(id)).use { c -> check(c.moveToFirst() && c.getString(0) == note.toString()) }
                    }
                } else {
                    AlTamamDbHelper(context, name).use { helper ->
                        val db = helper.writableDatabase
                        check(db.version == 8)
                        db.rawQuery("SELECT reminder_time,repeat_count,interval_minutes,stopped,deleted FROM reminder_notes WHERE id=?", arrayOf(id)).use { c ->
                            check(c.moveToFirst() && c.getString(0) == "09:30" && c.getInt(1) == 3 && c.getInt(2) == 45 && c.getInt(3) == 1 && c.getInt(4) == 1)
                        }
                        db.rawQuery("SELECT shown_count,next_at FROM reminder_deliveries WHERE note_id=? AND user_id='removed-account'", arrayOf(id)).use { c -> check(c.moveToFirst() && c.getInt(0) == 2 && c.getLong(1) == 12345L) }
                        db.rawQuery("SELECT 1 FROM system_meta WHERE meta_key=?", arrayOf(id)).use { check(!it.moveToFirst()) }
                        db.rawQuery("PRAGMA foreign_key_check", null).use { check(!it.moveToFirst()) }
                    }
                }
            } finally { context.deleteDatabase(name) }
        }
    }
}
