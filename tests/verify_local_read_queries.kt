import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.altamam.app.data.local.*
import com.altamam.app.model.*

/** Exercises the extracted Kotlin code against strict read-only test doubles. */
private class Rows(private val columns: List<String>, private val rows: List<List<String>>) : Cursor {
    private var pos = -1
    var closed = false; private set
    override fun getColumnIndex(name: String) = columns.indexOf(name)
    override fun getColumnIndexOrThrow(name: String) = getColumnIndex(name).also { check(it >= 0) { name } }
    override fun getString(i: Int) = rows[pos][i]
    override fun getInt(i: Int) = getString(i).toInt()
    override fun getLong(i: Int) = getString(i).toLong()
    override fun moveToFirst(): Boolean { pos = 0; return rows.isNotEmpty() }
    override fun moveToNext(): Boolean { pos++; return pos < rows.size }
    override fun close() { closed = true }
}
private class ReadOnlyDb(private val expectedSql: String, private val expectedArgs: List<String>?, private val cursor: Rows): SQLiteDatabase() {
    var calls = 0; private set
    override fun rawQuery(sql: String, args: Array<String>?): Cursor {
        check(sql.contains(expectedSql)); check(args?.toList() == expectedArgs)
        calls++; return cursor
    }
    override fun beginTransaction(): Unit = error("read helper must not start a transaction")
    override fun endTransaction(): Unit = error("read helper must not end a transaction")
    override fun execSQL(sql: String): Unit = error("unexpected write")
    override fun execSQL(sql: String, bindArgs: Array<out Any?>): Unit = error("unexpected write")
    override fun close(): Unit = error("helper must not close caller database")
    fun verify() { check(calls == 1); check(cursor.closed) }
}
fun main() {
    val day = "2026-11-26"
    val membership = ReadOnlyDb("ORDER BY start_date", listOf("e1"), Rows(listOf("start_date","end_date"), listOf(listOf("2026-11-01", "2026-11-10"))))
    check(membershipPeriods(membership,"e1").single().contains("2026-11-10")); membership.verify()
    val empty = ReadOnlyDb("end_date>=?", listOf("e1",day,day), Rows(listOf("1"), emptyList()))
    check(!isMemberOn(empty,"e1",day)); empty.verify()
    val current = AttendanceStatus("s", "custom", "Current", "C", "#FFFFFF")
    val history = ReadOnlyDb("ORDER BY effective_date DESC, created_at DESC, rowid DESC", listOf("s",day), Rows(listOf("name","symbol","color_hex","text_color_hex"), listOf(listOf("Old","O","#000000","#FFFFFF"))))
    check(historicalStatusFor(history,current,day) == current.copy(name="Old",symbol="O",colorHex="#000000")); history.verify()
    val batch = ReadOnlyDb("WITH requested(status_id, day)", listOf("s", day, "s", "2026-11-25"),
        Rows(listOf("status_id", "day", "name", "symbol", "color_hex", "text_color_hex"),
            listOf(listOf("s", day, "Old", "O", "#000000", "#FFFFFF"))))
    val pairs = loadHistoricalStatusPairs(batch, mapOf("s" to current),
        listOf("s" to day, "s" to day, "unknown" to day, "s" to "2026-11-25"))
    check(pairs == mapOf(("s" to day) to current.copy(name="Old",symbol="O",colorHex="#000000"))); batch.verify()
    val noRead = object: SQLiteDatabase() {
        override fun rawQuery(sql: String, args: Array<String>?): Cursor = error("empty pairs must not query")
    }
    check(loadHistoricalStatusPairs(noRead, mapOf("s" to current), listOf("unknown" to day)).isEmpty())
    val many = (1..401).map { "status-$it" to day }
    val manyStatuses = many.associate { (id, _) -> id to current.copy(id=id) }
    val batchSizes = mutableListOf<Int>()
    val boundedDb = object: SQLiteDatabase() {
        override fun rawQuery(sql: String, args: Array<String>?): Cursor {
            check(sql.contains("WITH requested(status_id, day)"))
            batchSizes.add(checkNotNull(args).size)
            return Rows(emptyList(), emptyList())
        }
    }
    check(loadHistoricalStatusPairs(boundedDb, manyStatuses, many).isEmpty())
    check(batchSizes == listOf(800, 2))
    val fallback = Employee("e1","200","Rank","Current","new", "Current shift", "2026-01-01")
    val snapshot = ReadOnlyDb("shift_name_snapshot", listOf("e1",day), Rows(listOf("employee_code","full_name","rank","shift_id","shift_name_snapshot"), listOf(listOf("100","Old name","Old rank","old","Old shift"))))
    check(getEmployeeSnapshotAsOf(snapshot,"e1",day,fallback,emptyMap()) == fallback.copy(employeeCode="100",fullName="Old name",rank="Old rank",shiftId="old",shiftName="Old shift")); snapshot.verify()
    val users = Rows(listOf("id","username","internal_email","full_name","role","linked_employee_id","is_active","is_protected_root","created_at","updated_at","auth_version"), listOf(listOf("u","user","user@example.invalid","User","supervisor","e1","1","0","t1","t2","9876543210")))
    val userDb = ReadOnlyDb("WHERE id = ? LIMIT 1", listOf("u"),users)
    check(getUserByIdInternal(userDb,"u") == UserAccount("u","user","user@example.invalid","User",UserRole.SUPERVISOR,"e1",true,false,"t1","t2",9876543210L)); userDb.verify()
    val shifts = ReadOnlyDb("ORDER BY s.is_default_unassigned ASC",null,Rows(listOf("id","name","is_default_unassigned","active_cnt"),listOf(listOf("a","A","0","1"),listOf("u","U","1","0"))))
    check(getAllShiftsInternal(shifts,false) == listOf(Shift("a","A",false,1))); shifts.verify()
    val attendance = Rows(listOf("id","employee_id","attendance_date","status_id","source_type","grant_id","pending_origin_type","reason","approved_by_user_id","approved_by_name","approved_at","version"),listOf(listOf("r","e1",day,"s","manual","g","leave","why","u","User","t","7")))
    check(attendance.moveToFirst()); check(cursorToDailyAttendance(attendance).let { it.grantScopeType == null && it.version == 7 && it.employeeId == "e1" && it.pendingOriginType == "leave" })
    attendance.close()
    println("Local read queries: 10 scenario checks passed (test doubles).")
}
