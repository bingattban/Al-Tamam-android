import com.altamam.app.data.local.MigrationCalendarPreview as C
import com.altamam.app.data.local.MigrationIntegratedReview as G
import com.altamam.app.data.local.MigrationIdentityMap as M
import com.altamam.app.data.local.MigrationSourceSnapshot as S
import java.time.LocalDate
import java.util.UUID

fun main() {
    val scope=M.Scope(UUID(1,2),UUID(3,4)); val cols=S.projectionColumns()
    fun row(t:String,vararg values:Pair<String,Any?>)=S.Row(cols.getValue(t).associateWith{null}+values)
    val empty=S.Snapshot(cols.keys.associateWith{emptyList()})
    val source=S.Snapshot(empty.tables+mapOf(
        "shifts" to listOf(row("shifts","id" to "s")),
        "employees" to listOf(row("employees","id" to "e","shift_id" to "s","joined_date" to "2024-01-31","is_active" to 1L)),
        "employee_membership_periods" to listOf(row("employee_membership_periods","employee_id" to "e","start_date" to "2024-01-31")),
        "leave_permission_grants" to listOf(row("leave_permission_grants","id" to "g","start_date" to "2024-03-31","end_date" to "2024-05-01")),
        "system_meta" to listOf(row("system_meta","meta_key" to "last_rollover_date","meta_value" to "2024-03-08"))))
    val a=G.approve(scope,source){}
    fun preview(day:String="2024-03-09", s:S.Snapshot=source)=C.preview(a,s,LocalDate.parse(day)){}
    fun reject(b:()->Unit){check(runCatching(b).exceptionOrNull() is C.Rejected)}
    var n=0;fun test(name:String,b:()->Unit){b();n++;println("PASS: $name")}
    test("continuous months, future grant and leap-year correction boundary") {
        val p=preview();check(!p.readyForWrite && p.projectedCount==5)
        val rows=p.tables.getValue("at_months");check(rows.map{it.fields["month_start"]}==listOf("2024-01-01","2024-02-01","2024-03-01","2024-04-01","2024-05-01"))
        check(rows.map{it.fields["state"]}==listOf("LOCKED","PRELIM_CLOSED","OPEN","OPEN","OPEN"))
        check(preview("2024-03-10").tables.getValue("at_months")[1].fields["state"]=="LOCKED")
        check(rows.all{it.fields.keys==setOf("organization_id","month_start","state") && it.fields["organization_id"]==scope.organization.toString()})
    }
    test("empty source still covers current correction window") {
        val p=C.preview(G.approve(scope,empty){},empty,LocalDate.parse("2024-01-01")){}
        check(p.tables.getValue("at_months").map{it.fields["state"]}==listOf("PRELIM_CLOSED","OPEN"))
    }
    test("source commitment and future rollover marker fail closed") {
        reject{preview("2024-03-07")}
        val changed=S.Snapshot(source.tables+("system_meta" to emptyList()));reject{preview(s=changed)}
        val bad=S.Snapshot(source.tables+("system_meta" to listOf(row("system_meta","meta_key" to "last_rollover_date","meta_value" to "2024-02-30"))))
        reject{C.preview(G.approve(scope,bad){},bad,LocalDate.parse("2024-03-09")){}}
    }
    test("unbounded calendar horizon rejected") {
        val s=S.Snapshot(source.tables+("leave_permission_grants" to listOf(row("leave_permission_grants","id" to "g","start_date" to "2024-03-31","end_date" to "9999-12-31"))))
        reject{C.preview(G.approve(scope,s){},s,LocalDate.parse("2024-03-09")){}}
    }
    test("cancellation at every checkpoint") {
        var count=0;C.preview(a,source,LocalDate.parse("2024-03-09")){count++}
        for(stop in 1..count){var i=0;reject{C.preview(a,source,LocalDate.parse("2024-03-09")){if(++i==stop)error("private")}}}
        println("Cancellation checkpoints: $count")
    }
    println("$n migration calendar preview groups passed")
}
