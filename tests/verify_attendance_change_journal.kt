import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.altamam.app.data.local.AttendanceChangeJournalPreflight as Journal

private class JournalDb : SQLiteDatabase() {
    var transaction = true
    var recursive = true
    var writes = 0
    var deletes = 0
    var deletedRows = 1
    var reads = 0
    override fun inTransaction() = transaction
    override fun execSQL(sql: String) { check(sql.startsWith("CREATE")); writes++ }
    override fun rawQuery(sql: String, args: Array<String>?): Cursor {
        reads++
        if (sql == "PRAGMA recursive_triggers") return object : Cursor {
            override fun moveToFirst() = true
            override fun getInt(i: Int) = if (recursive) 1 else 0
        }
        check(sql == Journal.READ_BATCH && args?.toList() == listOf("0", "25"))
        return object : Cursor {
            var index = 0
            override fun moveToNext() = index++ == 0
            override fun getString(i: Int) = listOf("local-employee", "2026-01-06", "a".repeat(32))[i]
            override fun getInt(i: Int) = 0
        }
    }
    override fun delete(table: String, whereClause: String?, whereArgs: Array<String>?): Int {
        check(table == "attendance_sync_dirty_preflight" && whereClause == Journal.MATCH_GENERATION)
        check(whereArgs?.toList() == listOf("local-employee", "2026-01-06", "a".repeat(32)))
        deletes++
        return deletedRows
    }
    override fun beginTransaction(): Unit = error("caller owns transaction")
    override fun setTransactionSuccessful(): Unit = error("caller owns commit")
    override fun endTransaction(): Unit = error("caller owns rollback")
}
private fun journalRejected(block: () -> Unit) { check(runCatching(block).isFailure) }
fun main() {
    val db = JournalDb()
    db.transaction = false
    journalRejected { Journal.installForPreflight(db) }
    journalRejected { Journal.readBatch(db, false, 25) }
    check(db.reads == 0 && db.writes == 0)
    db.transaction = true
    db.recursive = false
    journalRejected { Journal.installForPreflight(db) }
    check(db.writes == 0)
    db.recursive = true
    Journal.installForPreflight(db)
    check(db.writes == 4)
    journalRejected { Journal.readBatch(db, false, 257) }
    val marker = Journal.readBatch(db, false, 25).single()
    check(marker.employeeId == "local-employee" && !marker.needsReview && marker.toString() == "AttendanceDirtyMarker(redacted)")
    db.transaction = false
    journalRejected { Journal.removeAfterVerifiedBaseline(db, marker) }
    db.transaction = true
    val review = Journal.Marker(marker.employeeId, marker.date, marker.generation, true)
    check(!Journal.removeAfterVerifiedBaseline(db, review) && db.deletes == 0)
    db.deletedRows = 0
    check(!Journal.removeAfterVerifiedBaseline(db, marker))
    db.deletedRows = 1
    check(Journal.removeAfterVerifiedBaseline(db, marker) && db.deletes == 2)
    journalRejected { Journal.Marker("x", "2026-01-06", "invalid", false) }
    println("Attendance change journal: 10 scenario checks passed (test doubles).")
}
