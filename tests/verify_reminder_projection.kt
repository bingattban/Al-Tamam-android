import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.altamam.app.data.local.readReminderNotes
import com.altamam.app.data.local.readNextReminderPopup
import com.altamam.app.util.AlertPresentationPolicy
import java.time.Instant

private class ReminderDb(private val rows: List<Map<String, String?>>) : SQLiteDatabase() {
    var reads = 0; var closed = 0
    private val cols = listOf("id", "title", "message", "author", "created_at", "reminder_date", "reminder_time", "repeat_count", "interval_minutes", "stopped", "deleted", "legacy_single", "shown_count", "next_at")
    override fun rawQuery(sql: String, args: Array<String>?): Cursor {
        check(sql.contains("d.user_id=?") && sql.contains("n.deleted=0 ORDER BY n.rowid"))
        check(args?.toList() == listOf("u")); reads++
        return object : Cursor {
            private var pos = -1
            override fun moveToNext(): Boolean { pos++; return pos < rows.size }
            override fun getColumnIndexOrThrow(name: String) = cols.indexOf(name).also { check(it >= 0) }
            override fun getString(i: Int) = checkNotNull(rows[pos][cols[i]])
            override fun getInt(i: Int) = getString(i).toInt()
            override fun getLong(i: Int) = getString(i).toLong()
            override fun isNull(i: Int) = rows[pos][cols[i]] == null
            override fun close() { closed++ }
        }
    }
    override fun beginTransaction(): Unit = error("Projection owns no transaction")
    override fun execSQL(sql: String): Unit = error("Projection must not write")
}
private fun note(id: String, created: String, vararg overrides: Pair<String, String?>): Map<String, String?> =
    mapOf("id" to id, "title" to id, "message" to "message", "author" to "admin", "created_at" to created,
        "reminder_date" to "2026-11-27", "reminder_time" to "09:00", "repeat_count" to "3", "interval_minutes" to "15",
        "stopped" to "0", "deleted" to "0", "legacy_single" to "0", "shown_count" to null, "next_at" to null) + overrides
fun main() {
    val now = Instant.parse("2026-11-28T10:00:00Z")
    val rows = listOf(note("new", "2026-11-27"), note("first", "2026-11-25"), note("tie", "2026-11-25"),
        note("stopped", "2026-11-20", "stopped" to "1"), note("scheduled", "2026-11-20", "reminder_date" to "2026-11-29"),
        note("complete", "2026-11-20", "shown_count" to "3", "next_at" to "0"), note("waiting", "2026-11-20", "shown_count" to "1", "next_at" to now.plusSeconds(60).toEpochMilli().toString()),
        note("legacy", "2026-11-19", "legacy_single" to "1", "repeat_count" to "1"), note("invalid", "2026-11-18", "reminder_time" to "25:00"))
    var cases = 0
    fun checkSelection(input: List<Map<String, String?>>, legacy: Set<String>, expected: String?) {
        val db = ReminderDb(input)
        val list = readReminderNotes(db, "u", legacy)
        val next = readNextReminderPopup(db, "u", legacy, now)
        check(next == list.asReversed().firstOrNull { AlertPresentationPolicy.canPresentReminder(it, now) })
        check(next?.id == expected); check(db.reads == 2 && db.closed == 2); cases++
    }
    checkSelection(rows, setOf("legacy"), "tie")
    checkSelection(rows, emptySet(), "legacy")
    checkSelection(rows.reversed(), setOf("legacy"), "first")
    checkSelection(emptyList(), emptySet(), null)
    checkSelection(rows.drop(3), setOf("legacy"), null)
    checkSelection(listOf(note("exact", "2026-11-20", "shown_count" to "1", "next_at" to now.toEpochMilli().toString())), emptySet(), "exact")
    checkSelection((0..999).map { note("n$it", "2026-11-25") }, emptySet(), "n999")
    println("Reminder projection: $cases cases passed (read doubles, including 1000 rows).")
}
