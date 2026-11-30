import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.altamam.app.data.local.calculateStreakInternal
import com.altamam.app.model.StreakInfo

/** The notification projection can reuse a membership boundary without a second SQL lookup. */
private class StreakDb(private val rows: List<Pair<String, String>>, private val lookup: Boolean) : SQLiteDatabase() {
    var calls = 0
    var closed = 0
    override fun rawQuery(sql: String, args: Array<String>?): Cursor {
        calls++
        val data = if (sql.contains("FROM employee_membership_periods")) {
            check(lookup && calls == 1 && args?.toList() == listOf("e"))
            listOf("2026-11-01" to "2026-11-28")
        } else {
            check(sql.contains("ORDER BY attendance_date DESC"))
            check(args?.toList() == listOf("e", "2026-11-28", "2026-11-01"))
            rows
        }
        return object : Cursor {
            var i = -1
            override fun moveToNext(): Boolean = ++i < data.size
            override fun getString(index: Int): String = if (index == 0) data[i].first else data[i].second
            override fun close() { closed++ }
        }
    }
    override fun beginTransaction(): Unit = error("caller owns the transaction")
    override fun endTransaction(): Unit = error("caller owns the transaction")
}
fun main() {
    val cases = listOf(
        listOf("2026-11-28" to "p", "2026-11-27" to "p", "2026-11-26" to "p") to 3,
        listOf("2026-11-28" to "p", "2026-11-26" to "p") to 1,
        listOf("2026-11-28" to "p", "2026-11-27" to "x", "2026-11-26" to "p") to 1
    )
    for ((rows, count) in cases) {
        val old = StreakDb(rows, true)
        val reused = StreakDb(rows, false)
        val expected = StreakInfo("p", if (count == 3) "2026-11-26" else "2026-11-28", count)
        check(calculateStreakInternal(old, "e", "2026-11-28", "p") == expected)
        check(calculateStreakInternal(reused, "e", "2026-11-28", "p", "2026-11-01") == expected)
        check(old.calls == 2 && old.closed == 2)
        check(reused.calls == 1 && reused.closed == 1)
    }
    println("Notification streak: 6 path checks passed; missing days and status changes stop the streak.")
}
