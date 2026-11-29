package com.altamam.app.data.local

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.altamam.app.model.DomainException
import com.altamam.app.util.DateUtils
import com.altamam.app.util.AlertPresentationPolicy
import org.json.JSONObject

/** Caller owns transaction. Preserve identifiers and legacy read markers across upgrades. */
internal object ReminderStorageV8 {
    fun install(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS reminder_notes (
                id TEXT PRIMARY KEY NOT NULL CHECK(length(id)=50 AND substr(id,1,14)='reminder_note_'),
                title TEXT NOT NULL CHECK(length(trim(title)) BETWEEN 1 AND 120),
                message TEXT NOT NULL CHECK(length(trim(message)) BETWEEN 1 AND 2000),
                author TEXT NOT NULL CHECK(length(trim(author))>0),
                created_at TEXT NOT NULL CHECK(length(trim(created_at))>0),
                reminder_date TEXT,
                reminder_time TEXT NOT NULL CHECK(length(reminder_time)=5 AND reminder_time GLOB '[0-2][0-9]:[0-5][0-9]' AND reminder_time<'24:00'),
                repeat_count INTEGER NOT NULL CHECK(typeof(repeat_count)='integer' AND repeat_count BETWEEN 1 AND 100),
                interval_minutes INTEGER NOT NULL CHECK(interval_minutes IN (5,15,30,45,60)),
                stopped INTEGER NOT NULL CHECK(stopped IN (0,1)),
                deleted INTEGER NOT NULL CHECK(deleted IN (0,1) AND deleted<=stopped),
                legacy_single INTEGER NOT NULL CHECK(legacy_single IN (0,1) AND (legacy_single=0 OR repeat_count=1))
            )
        """.trimIndent())
        // User IDs deliberately survive account deletion; old delivery history remains inert.
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS reminder_deliveries (
                note_id TEXT NOT NULL REFERENCES reminder_notes(id) ON DELETE CASCADE,
                user_id TEXT NOT NULL CHECK(length(trim(user_id))>0),
                shown_count INTEGER NOT NULL CHECK(typeof(shown_count)='integer' AND shown_count BETWEEN 1 AND 100),
                next_at INTEGER NOT NULL CHECK(typeof(next_at)='integer' AND next_at>=0),
                PRIMARY KEY(note_id,user_id)
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_reminder_visible ON reminder_notes(deleted,created_at)")
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS reminder_delivery_count_insert BEFORE INSERT ON reminder_deliveries
            WHEN NEW.shown_count > (SELECT repeat_count FROM reminder_notes WHERE id=NEW.note_id)
            BEGIN SELECT RAISE(ABORT,'reminder count exceeds limit'); END""".trimIndent())
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS reminder_delivery_count_update BEFORE UPDATE ON reminder_deliveries
            WHEN NEW.shown_count > (SELECT repeat_count FROM reminder_notes WHERE id=NEW.note_id)
            BEGIN SELECT RAISE(ABORT,'reminder count exceeds limit'); END""".trimIndent())
        installDeliveryLimitGuard(db)
    }

    /** Additive guard also installed for existing V8 databases on open. */
    fun installDeliveryLimitGuard(db: SQLiteDatabase) {
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS reminder_note_repeat_limit_update BEFORE UPDATE OF repeat_count ON reminder_notes
            WHEN EXISTS (SELECT 1 FROM reminder_deliveries WHERE note_id=OLD.id AND shown_count>NEW.repeat_count)
            BEGIN SELECT RAISE(ABORT,'reminder count exceeds limit'); END""".trimIndent())
    }

    fun validateLegacy(id: String, note: JSONObject) {
        val uuid = id.removePrefix("reminder_note_")
        if (!id.startsWith("reminder_note_") || runCatching { java.util.UUID.fromString(uuid).toString() == uuid }.getOrDefault(false) != true ||
            note.getString("title").length !in 1..120 || note.getString("message").length !in 1..2000 ||
            note.getString("title").isBlank() || note.getString("message").isBlank() ||
            note.getString("author").isBlank() || note.getString("created_at").isBlank() ||
            (note.has("reminder_date") && !DateUtils.isValidIsoDate(note.getString("reminder_date"))))
            throw DomainException("ملاحظة تذكيرية غير صالحة")
        val repeats = note.optInt("repeat_count", 1)
        val time = note.optString("reminder_time", "00:00")
        val interval = if (note.has("interval_minutes")) note.optInt("interval_minutes", -1) else 5
        if (repeats !in 1..100 || !AlertPresentationPolicy.validReminderInterval(interval) || !AlertPresentationPolicy.validReminderTime(time) ||
            (note.optBoolean("deleted") && !note.optBoolean("stopped"))) throw DomainException("جدولة ملاحظة غير صالحة")
        if (note.has("deliveries")) {
            val deliveries = note.getJSONObject("deliveries")
            val keys = deliveries.keys()
            while (keys.hasNext()) {
                val user = keys.next()
                val progress = deliveries.getJSONObject(user)
                if (user.isBlank() || progress.getInt("count") !in 1..repeats || progress.getLong("next_at") < 0L)
                    throw DomainException("سجل ظهور ملاحظة غير صالح")
            }
        }
    }

    fun insert(db: SQLiteDatabase, id: String, note: JSONObject) {
        validateLegacy(id, note)
        db.insertOrThrow("reminder_notes", null, ContentValues().apply {
            put("id", id); put("title", note.getString("title")); put("message", note.getString("message"))
            put("author", note.getString("author")); put("created_at", note.getString("created_at"))
            if (note.has("reminder_date")) put("reminder_date", note.getString("reminder_date")) else putNull("reminder_date")
            put("reminder_time", note.optString("reminder_time", "00:00")); put("repeat_count", note.optInt("repeat_count", 1))
            put("interval_minutes", note.optInt("interval_minutes", 5))
            put("stopped", if (note.optBoolean("stopped")) 1 else 0); put("deleted", if (note.optBoolean("deleted")) 1 else 0)
            put("legacy_single", if (!note.has("repeat_count")) 1 else 0)
        })
        note.optJSONObject("deliveries")?.let { deliveries ->
            val keys = deliveries.keys()
            while (keys.hasNext()) {
                val user = keys.next(); val progress = deliveries.getJSONObject(user)
                recordDelivery(db, id, user, progress.getInt("count"), progress.getLong("next_at"))
            }
        }
    }

    /** SQLiteOpenHelper and restore both call inside a transaction; never discard unparsed data. */
    fun migrateLegacy(db: SQLiteDatabase) {
        db.rawQuery("SELECT meta_key, meta_value FROM system_meta WHERE meta_key >= ? AND meta_key < ? ORDER BY rowid",
            arrayOf("reminder_note_", "reminder_note`")).use { c ->
            while (c.moveToNext()) insert(db, c.getString(0), JSONObject(c.getString(1)))
        }
        validateStored(db)
        db.delete("system_meta", "meta_key >= ? AND meta_key < ?", arrayOf("reminder_note_", "reminder_note`"))
    }

    private fun value(c: Cursor, user: String): JSONObject = JSONObject().apply {
        fun string(key: String) = c.getString(c.getColumnIndexOrThrow(key))
        fun number(key: String) = c.getInt(c.getColumnIndexOrThrow(key))
        for (key in listOf("title", "message", "author", "created_at", "reminder_time")) put(key, string(key))
        if (!c.isNull(c.getColumnIndexOrThrow("reminder_date"))) put("reminder_date", string("reminder_date"))
        if (number("legacy_single") == 0) put("repeat_count", number("repeat_count"))
        put("interval_minutes", number("interval_minutes")); put("stopped", number("stopped") == 1); put("deleted", number("deleted") == 1)
        if (!c.isNull(c.getColumnIndexOrThrow("shown_count"))) put("deliveries", JSONObject().put(user, JSONObject().apply {
            put("count", number("shown_count")); put("next_at", c.getLong(c.getColumnIndexOrThrow("next_at")))
        }))
    }

    private const val SELECT_FOR_USER = "SELECT n.*, d.shown_count, d.next_at FROM reminder_notes n LEFT JOIN reminder_deliveries d ON d.note_id=n.id AND d.user_id=?"

    fun read(db: SQLiteDatabase, id: String, user: String): JSONObject? =
        db.rawQuery("$SELECT_FOR_USER WHERE n.id=?", arrayOf(user,id)).use { c -> if (c.moveToFirst()) value(c,user) else null }

    fun scan(db: SQLiteDatabase, user: String, consume: (String, JSONObject) -> Unit) {
        db.rawQuery("$SELECT_FOR_USER WHERE n.deleted=0 ORDER BY n.rowid", arrayOf(user)).use { c ->
            while (c.moveToNext()) consume(c.getString(c.getColumnIndexOrThrow("id")), value(c,user))
        }
    }

    /** Backup imports may bypass insert(); validate canonical identifiers and calendar dates. */
    fun validateStored(db: SQLiteDatabase) {
        db.rawQuery("$SELECT_FOR_USER ORDER BY n.rowid", arrayOf("")).use { c ->
            while (c.moveToNext()) validateLegacy(c.getString(c.getColumnIndexOrThrow("id")), value(c, ""))
        }
        // Deleted accounts retain historical deliveries; validate all users, not a single account.
        db.rawQuery("""SELECT 1 FROM reminder_deliveries d LEFT JOIN reminder_notes n ON n.id=d.note_id
            WHERE n.id IS NULL OR length(trim(d.user_id))=0
            OR typeof(d.shown_count)<>'integer' OR d.shown_count NOT BETWEEN 1 AND n.repeat_count
            OR typeof(d.next_at)<>'integer' OR d.next_at<0 LIMIT 1""".trimIndent(), null).use { c ->
            if (c.moveToFirst()) throw DomainException("سجل ظهور ملاحظة غير صالح")
        }
    }

    fun stop(db: SQLiteDatabase, id: String, delete: Boolean) {
        check(db.update("reminder_notes", ContentValues().apply { put("stopped",1); if (delete) put("deleted",1) }, "id=?", arrayOf(id)) == 1)
    }

    fun recordDelivery(db: SQLiteDatabase, id: String, user: String, count: Int, next: Long) {
        db.insertWithOnConflict("reminder_deliveries", null, ContentValues().apply {
            put("note_id",id); put("user_id",user); put("shown_count",count); put("next_at",next)
        }, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) }
    }
}
