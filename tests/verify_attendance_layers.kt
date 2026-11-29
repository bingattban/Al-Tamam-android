import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.altamam.app.data.local.*
import com.altamam.app.model.*
import java.time.LocalDate

private const val DAY = "2026-11-26"
private class AttendanceDb(private val exists: Boolean, private val insertResult: Long = 1, private val updateResult: Int = 1): SQLiteDatabase() {
    var inserts=0; var updates=0; var reads=0; var closed=false
    override fun rawQuery(sql: String, args: Array<String>?): Cursor {
        check(sql.contains("daily_attendance")); check(args?.toList()==listOf("e",DAY)); reads++
        val values=linkedMapOf("id" to "row", "employee_id" to "e", "attendance_date" to DAY, "status_id" to "old", "source_type" to "manual", "grant_id" to "", "pending_origin_type" to "", "reason" to "", "approved_by_user_id" to "u", "approved_by_name" to "U", "approved_at" to "t", "version" to "7")
        return object: Cursor {
            override fun moveToFirst()=exists
            override fun getColumnIndex(name:String)=values.keys.indexOf(name)
            override fun getColumnIndexOrThrow(name:String)=getColumnIndex(name).also{check(it>=0)}
            override fun getString(i:Int)=values.values.elementAt(i)
            override fun getInt(i:Int)=getString(i).toInt()
            override fun close(){closed=true}
        }
    }
    override fun insertWithOnConflict(table:String, nullColumnHack:String?, values:ContentValues, conflictAlgorithm:Int):Long {
        check(table=="daily_attendance" && conflictAlgorithm==CONFLICT_IGNORE); inserts++; return insertResult
    }
    override fun update(table:String, values:ContentValues, whereClause:String?, whereArgs:Array<String>?):Int {
        check(table=="daily_attendance" && whereClause=="id = ? AND version = ?" && whereArgs?.toList()==listOf("row","7")); updates++; return updateResult
    }
    override fun beginTransaction():Unit=error("helper must not open transaction")
    override fun endTransaction():Unit=error("helper must not close transaction")
    override fun setTransactionSuccessful():Unit=error("helper must not commit")
    override fun close():Unit=error("helper must not close database")
}
private fun upsert(db:AttendanceDb)=upsertDailyAttendanceRow(db,"e",DAY,"new","correction",null,null,null,"u","U","t")
private fun denied(block:()->Unit){try{block(); error("expected DomainException")}catch(_:DomainException){}}
fun main(){
    val fresh=AttendanceDb(false); upsert(fresh); check(fresh.inserts==1 && fresh.updates==0 && fresh.closed)
    val conflict=AttendanceDb(false,insertResult=-1); denied{upsert(conflict)}; check(conflict.inserts==1 && conflict.updates==0 && conflict.closed)
    val current=AttendanceDb(true); upsert(current); check(current.inserts==0 && current.updates==1 && current.closed)
    val stale=AttendanceDb(true,updateResult=0); denied{upsert(stale)}; check(stale.inserts==0 && stale.updates==1 && stale.closed)
    val today=LocalDate.parse(DAY); validateCorrectionDates(today.minusDays(9),today,today)
    denied{validateCorrectionDates(today.minusDays(10),today,today)}
    denied{validateCorrectionDates(today,today.plusDays(1),today)}
    val actor=UserAccount("u","user","user@example.invalid","User",UserRole.ADMIN,null,true,false,"t","t",1L)
    val noReads=AttendanceDb(false)
    denied{preparedCorrection("e","2026-01-01","2026-01-02","s",true,noReads,today,actor,"reason")}; check(noReads.reads==0)
    for (match in listOf(null, "e1", "e500")) {
        var queries = 0
        var closed = 0
        val db = object : SQLiteDatabase() {
            override fun rawQuery(sql: String, args: Array<String>?): Cursor {
                queries++
                check(sql.contains("employee_id IN (") && sql.contains("status_id = ? LIMIT 1"))
                val bound = checkNotNull(args).toList()
                val ids = bound.dropLast(3)
                check(ids.size in 1..400 && ids.distinct() == ids)
                check(bound.takeLast(3) == listOf(DAY, DAY, AlTamamDbHelper.STATUS_LEAVE_ID))
                return object : Cursor {
                    override fun moveToFirst() = match != null && match in ids
                    override fun close() { closed++ }
                }
            }
        }
        check(hasApprovalExistingLeave(db, emptyList(), DAY, DAY) == false && queries == 0)
        val ids = (1..500).map { "e$it" } + "e1"
        check(hasApprovalExistingLeave(db, ids, DAY, DAY) == (match != null))
        check(queries == if (match == "e1") 1 else 2)
        check(closed == queries)
    }
    println("Attendance layers: 11 scenario checks passed (test doubles).")
}
