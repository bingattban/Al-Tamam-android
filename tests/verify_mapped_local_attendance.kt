import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.altamam.app.data.local.MigrationIdentityMap as M
import com.altamam.app.data.local.MigrationSourceSnapshot as S
import com.altamam.app.data.local.readMappedLocalAttendance
import java.time.LocalDate
import java.util.UUID

private class LocalBaselineDb : SQLiteDatabase() {
    var rows: List<List<Any?>> = listOf(listOf("0007","2026-12-10","present",7L))
    var calls=0
    var closed=0
    var fail=false
    override fun rawQuery(sql:String,args:Array<String>?):Cursor {
        calls++
        check(args!!.contentEquals(arrayOf("0007","2026-12-10")))
        check(sql.contains("LIMIT 2") && sql.contains("integrity_restore_mode"))
        if(fail) error("private")
        return object:Cursor {
            var i=-1
            override fun moveToNext()=++i<rows.size
            override fun getString(j:Int)=rows[i][j] as String
            override fun getLong(j:Int)=rows[i][j] as Long
            override fun getType(j:Int)=when(rows[i][j]){
                is String->Cursor.FIELD_TYPE_STRING
                is Long->Cursor.FIELD_TYPE_INTEGER
                else->Cursor.FIELD_TYPE_NULL
            }
            override fun close(){closed++}
        }
    }
    override fun execSQL(sql:String){error("unexpected write")}
    override fun execSQL(sql:String,bindArgs:Array<out Any?>){error("unexpected write")}
}

fun main() {
    fun id(n:Long)=UUID(0,n)
    val scope=M.Scope(id(1),id(2))
    val day=LocalDate.parse("2026-12-10")
    val snapshot=S.Snapshot(M.Kind.values().associate{kind->
        kind.table to (when(kind){
            M.Kind.EMPLOYEE->listOf("0007","7")
            M.Kind.STATUS->listOf("present","absent")
            else->emptyList()
        }).map{S.Row(mapOf("id" to it))}
    })
    val plan=M.build(scope,snapshot){}
    val employee=plan.resolve(M.Kind.EMPLOYEE,"0007")
    val status=plan.resolve(M.Kind.STATUS,"present")
    val db=LocalBaselineDb()
    fun read(current:()->Boolean={true})=readMappedLocalAttendance(db,plan,scope,employee,day,current)
    val result=checkNotNull(read())
    check(result.organizationId==scope.organization && result.sourceLineage==scope.sourceLineage)
    check(result.employeeId==employee && result.statusId==status && result.day==day && result.localVersion==7L)
    check(db.calls==1 && db.closed==1)
    check(readMappedLocalAttendance(db,null,scope,employee,day){true}==null)
    check(readMappedLocalAttendance(db,plan,scope.copy(sourceLineage=id(99)),employee,day){true}==null)
    check(readMappedLocalAttendance(db,plan,scope.copy(organization=id(99)),employee,day){true}==null)
    check(readMappedLocalAttendance(db,plan,scope,id(99),day){true}==null)
    check(readMappedLocalAttendance(db,plan,scope,employee,LocalDate.of(10000,1,1)){true}==null)
    check(read{false}==null && db.calls==1)
    val good=listOf<Any?>("0007",day.toString(),"present",7L)
    for(rows in listOf(emptyList(),listOf(good,good),
        listOf(listOf("7",day.toString(),"present",7L)),
        listOf(listOf("0007","2026-12-09","present",7L)),
        listOf(listOf("0007",day.toString(),"unknown",7L)),
        listOf(listOf("0007",day.toString(),null,7L)),
        listOf(listOf("0007",day.toString(),"present",0L)),
        listOf(listOf("0007",day.toString(),"present","7")))){
        db.rows=rows
        check(read()==null)
        check(db.calls==db.closed)
    }
    db.rows=listOf(good)
    var count=0
    check(read{++count<4}==null)
    check(db.calls==db.closed)
    db.fail=true;check(read()==null)
    println("PASS exact mapped local attendance, strict SQLite row, lineage binding and cancellation")
}
