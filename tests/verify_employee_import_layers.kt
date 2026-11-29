import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.altamam.app.data.local.*
import com.altamam.app.model.*
import com.altamam.app.util.*

private data class Query(val sql: String, val args: List<String>?, val rows: List<List<String>> = emptyList())
private class ReadDb(vararg queries: Query): SQLiteDatabase() {
    private val queue = ArrayDeque(queries.toList())
    private var opened = 0
    private var closed = 0
    override fun rawQuery(sql: String, args: Array<String>?): Cursor {
        val next = queue.removeFirst()
        check(sql.contains(next.sql) && args?.toList() == next.args) { "Unexpected query: $sql" }
        opened++
        return object: Cursor {
            private var pos = -1
            override fun moveToFirst(): Boolean { pos = 0; return next.rows.isNotEmpty() }
            override fun moveToNext(): Boolean { pos++; return pos < next.rows.size }
            override fun getString(i: Int) = next.rows[pos][i]
            override fun getInt(i: Int) = getString(i).toInt()
            override fun close() { closed++ }
        }
    }
    override fun beginTransaction(): Unit = error("helper started transaction")
    override fun endTransaction(): Unit = error("helper ended transaction")
    override fun setTransactionSuccessful(): Unit = error("helper committed")
    override fun execSQL(sql: String): Unit = error("helper wrote to database")
    override fun close(): Unit = error("helper closed database")
    fun verify() { check(queue.isEmpty() && opened == closed) }
}
fun main() {
    val db = ReadDb(Query("FROM employee_code_registry UNION",null,listOf(listOf(" 01 "))),
        Query("SELECT TRIM(full_name)",null,listOf(listOf(" أحمد محمد علي سالم "))),
        Query("FROM shifts s",null,listOf(listOf("s","الأول","0","2"),listOf("u","غير محدد","1","0"))))
    val snapshot = readImportLookupSnapshot(db); db.verify()
    check(snapshot.codes == setOf("01") && snapshot.names == setOf("أحمد محمد علي سالم") && snapshot.shiftsByName["غير محدد"]?.id == "u")
    fun row(n:Int,code:String,name:String="محمد علي سالم أحمد",shift:String="الأول",rank:String="رقيب") = n to listOf("",code,rank,name,shift)
    fun plan(vararg rows:Pair<Int,List<String>>) = planEmployeeImport(rows.toList(),snapshot.codes,snapshot.names,snapshot.shiftsByName,"u","actor",17L)
    val good = plan(row(2," 001 "))
    check(good.validNewRows.single().employeeCode == "001" && good.validNewRows.single().resolvedShiftId=="s" && good.previewOwnerId=="actor" && good.previewAuthVersion==17L)
    check(plan(row(3,"01")).rejectedRows.single().rejectionReason!!.contains("محجوز"))
    check(plan(row(4,"77"),row(5," 77 ")).let { it.validNewRows.isEmpty() && it.rejectedRows.size==2 })
    check(plan(row(6,"78",name="أحمد محمد علي سالم")).warningRows.single().duplicateNameWarning)
    val repeated = plan(row(7,"79"),row(8,"80")); check(repeated.validNewRows.size==2 && repeated.warningRows.single().excelRowNumber==8)
    val unknown = plan(row(9,"81",shift="جديد")); check(unknown.unknownShiftRows.single().resolvedShiftId=="u" && unknown.validNewRows.single().shiftName=="جديد")
    check(plan(row(10,"82",name="محمد علي")).rejectedRows.single().nonQuadrupleNameWarning && isFourPartName("  أحمد   محمد علي سالم  "))
    check(plan(row(11,"83",rank="")).rejectedRows.single().rejectionReason!!.contains("الرتبة"))
    val names = ReadDb(Query("AND id != ?",listOf("الاسم","e")),Query("TRIM(full_name) = TRIM(?) LIMIT",listOf("الاسم"),listOf(listOf("1"))))
    check(!readDuplicateFullName(names,"الاسم","e") && readDuplicateFullName(names,"الاسم",null)); names.verify()
    val removed = ReadDb(Query("e.is_active=0",null)); check(readRemovedEmployees(removed).isEmpty()); removed.verify()
    val missing = ReadDb(Query("WHERE e.id = ? LIMIT 1",listOf("missing"))); check(runCatching { readEmployeeProfile(missing,"missing") }.exceptionOrNull() is DomainException); missing.verify()
    println("Employee/import layers: 12 scenario checks passed (pure rules and test doubles).")
}
