import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.altamam.app.data.local.MigrationSourceSnapshot

private class SnapshotDb(private val fault: String = "", private val version: Long = 8L): SQLiteDatabase() {
    var active = false; var starts = 0; var ends = 0; var successes = 0; var opened = 0; var closed = 0
    val queries = mutableListOf<String>()
    override fun inTransaction() = active
    override fun beginTransaction() { check(!active); active = true; starts++ }
    override fun endTransaction() { check(active); active = false; ends++ }
    override fun setTransactionSuccessful() { check(active); successes++ }
    override fun rawQuery(sql: String, args: Array<String>?): Cursor {
        check(active); queries.add(sql)
        if (fault == "query" && sql.contains("FROM employees ")) error("private-data")
        val columns = if (sql.startsWith("SELECT ")) sql.substringAfter("SELECT ").substringBefore(" FROM ").split(',').map { it.substringAfter(" AS ") } else listOf("value")
        val rows: List<List<Any?>> = when {
            sql == "PRAGMA user_version" -> listOf(listOf(version))
            sql == "PRAGMA foreign_key_check" && fault == "foreign" -> listOf(listOf("broken"))
            sql.startsWith("SELECT 1 FROM system_meta") && fault == "restore" -> listOf(listOf(1L))
            sql.contains("FROM users ") -> listOf(columns.map { if (it == "id") "private-data" else if (it == "is_active") 1L else null })
            sql.contains("FROM employee_history ") -> listOf(columns.map { if (it == "source_rowid") 17L else if (it == "employee_code") "0007" else null })
            sql.contains("FROM system_meta WHERE meta_key IN") -> {
                check(args?.toList() == listOf("audit_deleted_sha256:", "audit_deleted_sha256;"))
                listOf(listOf(if (fault == "marker") "audit_deleted_sha256:invalid" else "audit_deleted_sha256:" + "a".repeat(64), "2"))
            }
            sql.contains("FROM shifts ") && fault == "blob" -> listOf(columns.map { byteArrayOf(1) })
            sql.contains("FROM shifts ") && fault == "budget" -> listOf(columns.map { "a".repeat(4_000_000) })
            else -> emptyList()
        }
        opened++
        return object: Cursor {
            private var pos = -1
            override val columnNames = columns.toTypedArray()
            override fun moveToNext(): Boolean { pos++; return pos < rows.size }
            override fun getType(i: Int) = when(rows[pos][i]) { null -> 0; is Long -> 1; is String -> 3; else -> 4 }
            override fun getLong(i: Int) = rows[pos][i] as Long
            override fun getString(i: Int) = rows[pos][i] as String
            override fun close() { closed++ }
        }
    }
}
fun main() {
    val db = SnapshotDb()
    var checks = 0
    val snapshot = MigrationSourceSnapshot.capture(db) { checks++ }
    check(snapshot.tables.size == 19 && snapshot.counts["users"] == 1)
    check(snapshot.tables.getValue("users").single().fields.keys.none { it in setOf("password_hash", "internal_email", "auth_version") })
    val history = snapshot.tables.getValue("employee_history").single().fields
    check(history["employee_code"] == "0007" && history["source_rowid"] == 17L)
    check(!snapshot.toString().contains("private-data") && !snapshot.tables.toString().contains("private-data"))
    check(db.starts == 1 && db.ends == 1 && db.successes == 1 && db.opened == db.closed && !db.active)
    for (fault in listOf("query", "foreign", "restore", "marker", "blob", "budget", "version")) {
        val bad = SnapshotDb(fault, if (fault == "version") 7L else 8L)
        val failure = runCatching { MigrationSourceSnapshot.capture(bad) {} }.exceptionOrNull()
        check(failure is MigrationSourceSnapshot.ExtractionRejected && !failure.toString().contains("private-data"))
        check(bad.starts == 1 && bad.ends == 1 && bad.successes == 0 && bad.opened == bad.closed)
    }
    for (stop in 1..checks) {
        val cancelled = SnapshotDb(); var n = 0
        check(runCatching { MigrationSourceSnapshot.capture(cancelled) { if (++n == stop) error("private-data") } }.exceptionOrNull() is MigrationSourceSnapshot.ExtractionRejected)
        check(!cancelled.active && cancelled.starts == cancelled.ends && cancelled.opened == cancelled.closed)
    }
    val nested = SnapshotDb().apply { active = true }
    check(runCatching { MigrationSourceSnapshot.capture(nested) {} }.exceptionOrNull() is MigrationSourceSnapshot.ExtractionRejected)
    check(nested.active && nested.starts == 0 && nested.ends == 0)
    println("Migration source snapshot: 10 scenario groups passed; $checks cancellation points passed.")
}
