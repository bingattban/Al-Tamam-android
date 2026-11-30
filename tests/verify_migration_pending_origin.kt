import com.altamam.app.data.local.MigrationPendingOriginReview as P
import com.altamam.app.data.local.MigrationIntegratedReview as G
import com.altamam.app.data.local.MigrationSourceSnapshot as S
import com.altamam.app.data.local.MigrationIdentityMap as M
import java.util.UUID

fun main() {
    val scope=M.Scope(UUID(1,2),UUID(3,4)); val cols=S.projectionColumns()
    fun row(t:String,vararg fields:Pair<String,Any?>)=S.Row(cols.getValue(t).associateWith{null as Any?}+fields)
    fun att(id:String,day:String,status:String,kind:String,grant:String?=null,origin:String?=null)=row("daily_attendance","id" to id,"employee_id" to "e","attendance_date" to day,"status_id" to status,"version" to 1L,"source_type" to kind,"grant_id" to grant,"pending_origin_type" to origin)
    fun grant(id:String,frozen:Long=1L)=row("leave_permission_grants","id" to id,"grant_type" to "leave","start_date" to "2024-01-01","end_date" to "2024-01-01","is_frozen" to frozen)
    fun member(id:String)=row("leave_permission_members","grant_id" to id,"employee_id" to "e")
    fun link(id:String)=row("grant_member_periods","grant_id" to id,"employee_id" to "e","period_start" to "2024-01-01")
    val days=listOf(att("a","2024-01-01","l","grant_auto","g"),att("b","2024-01-02","p","smart_pending",origin="leave"),att("c","2024-01-03","p","smart_pending",origin="leave"))
    fun source(attendance:List<S.Row> = days, gs:List<S.Row> = listOf(grant("g")), ids:List<String> = listOf("g"))=S.Snapshot(cols.keys.associateWith{t->when(t){
        "employees"->listOf(row(t,"id" to "e","shift_id" to "sh","joined_date" to "2024-01-01","is_active" to 1L))
        "shifts"->listOf(row(t,"id" to "sh"))
        "statuses"->listOf(row(t,"id" to "l","code_key" to "leave"),row(t,"id" to "p","code_key" to "pending_confirm"))
        "employee_membership_periods"->listOf(row(t,"employee_id" to "e","start_date" to "2024-01-01"))
        "leave_permission_grants"->gs
        "leave_permission_members"->ids.map(::member)
        "grant_member_periods"->ids.map(::link)
        "daily_attendance"->attendance
        else->emptyList()
    }})
    fun inspect(s:S.Snapshot)=P.inspect(G.approve(scope,s){},s){}
    val candidates=inspect(source());check(candidates.map{it.attendanceId}==listOf("b","c")&&candidates.all{it.finding==P.Finding.CANDIDATE&&it.candidateGrantId=="g"});println("PASS: exact preceding grant and continuous pending candidates")
    val corrected=listOf(att("a","2024-01-01","l","correction"))+days.drop(1)
    check(inspect(source(corrected,emptyList(),emptyList())).all{it.finding==P.Finding.STANDALONE_CORRECTION&&it.candidateGrantId==null});println("PASS: correction without fabricated grant")
    check(inspect(source(days.drop(1))).all{it.finding==P.Finding.MISSING_PREDECESSOR&&it.candidateGrantId==null});println("PASS: missing day cannot infer origin")
    check(inspect(source(gs=listOf(grant("g"),grant("h")),ids=listOf("g","h"))).all{it.finding==P.Finding.AMBIGUOUS_OR_INCONSISTENT});println("PASS: overlapping grants rejected as candidates")
    check(inspect(source(gs=listOf(grant("g",0L)))).all{it.finding==P.Finding.AMBIGUOUS_OR_INCONSISTENT});println("PASS: unfrozen grant not a candidate")
    val wrong=days.take(1)+att("b","2024-01-02","p","smart_pending",origin="permission")+days.takeLast(1)
    check(inspect(source(wrong)).all{it.finding==P.Finding.AMBIGUOUS_OR_INCONSISTENT});println("PASS: mismatched origin not propagated")
    val s=source();val a=G.approve(scope,s){};check(runCatching{P.inspect(a,source(days.dropLast(1))) {}}.exceptionOrNull() is P.Rejected)
    var n=0;P.inspect(a,s){n++};for(stop in 1..n){var k=0;check(runCatching{P.inspect(a,s){if(++k==stop)error("secret")}}.exceptionOrNull() is P.Rejected)};println("PASS: sealed source and cancellation")
    println("7 pending origin review groups passed")
}
