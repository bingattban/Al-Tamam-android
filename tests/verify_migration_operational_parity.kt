import com.altamam.app.data.local.MigrationOperationalParity as P
import com.altamam.app.data.local.MigrationIntegratedReview as G
import com.altamam.app.data.local.MigrationSourceSnapshot as S
import com.altamam.app.data.local.MigrationIdentityMap as M
import java.util.UUID

fun main() {
    val scope=M.Scope(UUID(1,2),UUID(3,4)); val cols=S.projectionColumns()
    fun row(t:String,vararg fields:Pair<String,Any?>)=S.Row(cols.getValue(t).associateWith{null as Any?}+fields)
    fun att(id:String,day:String,kind:String,grant:String?=null,origin:String?=null)=row("daily_attendance","id" to id,"employee_id" to "e","attendance_date" to day,"status_id" to "s","version" to 1L,"source_type" to kind,"grant_id" to grant,"pending_origin_type" to origin)
    val source=S.Snapshot(cols.keys.associateWith{ t -> when(t) {
        "employees" -> listOf(row(t,"id" to "e","shift_id" to "sh","joined_date" to "2024-01-01","is_active" to 1L))
        "shifts" -> listOf(row(t,"id" to "sh"))
        "statuses" -> listOf(row(t,"id" to "s"))
        "employee_membership_periods" -> listOf(row(t,"employee_id" to "e","start_date" to "2024-01-01"))
        "leave_permission_grants" -> listOf(row(t,"id" to "g","start_date" to "2024-01-01","end_date" to "2024-01-01"))
        "leave_permission_members" -> listOf(row(t,"grant_id" to "g","employee_id" to "e"))
        "grant_member_periods" -> listOf(row(t,"grant_id" to "g","employee_id" to "e","period_start" to "2024-01-01"))
        "daily_attendance" -> listOf(att("a","2024-01-01","grant_auto","g"),att("b","2024-01-02","smart_pending",origin="leave"),att("c","2024-01-03","auto_rollover"),att("d","2024-01-04","correction"))
        "reminder_notes" -> listOf(row(t,"id" to "n","stopped" to 0L,"deleted" to 0L),row(t,"id" to "old","stopped" to 1L,"deleted" to 1L))
        "reminder_deliveries" -> listOf(row(t,"note_id" to "n","user_id" to "u","shown_count" to 1L,"next_at" to 100L))
        else -> emptyList()
    }})
    val approved=G.approve(scope,source){}
    fun inspect(s:S.Snapshot=source)=P.inspect(approved,s){}
    fun change(t:String,rows:List<S.Row>)=S.Snapshot(source.tables+(t to rows))
    fun reject(b:()->Unit){check(runCatching(b).exceptionOrNull() is P.Rejected)}
    val c=inspect().counts
    check(c==mapOf(P.Gap.GRANT_MEMBER_RECEIPT to 1,P.Gap.GRANT_ATTENDANCE_PROVENANCE to 1,P.Gap.ROLLOVER_PROVENANCE to 2,P.Gap.PENDING_ORIGIN to 1,P.Gap.CORRECTION_PROVENANCE to 1,P.Gap.ACTIVE_REMINDER_POLICY to 1,P.Gap.REMINDER_READ_TIMESTAMP to 1))
    check(!inspect().readyForWrite); println("PASS: separate gap counts, no invented provenance")
    reject{inspect(change("daily_attendance",source.tables.getValue("daily_attendance").dropLast(1)))};println("PASS: changed sealed source rejected")
    val invalid=change("daily_attendance",listOf(att("a","2024-01-01","grant_auto")))
    reject{P.inspect(G.approve(scope,invalid){},invalid){}};println("PASS: invalid grant-auto rejected")
    val empty=S.Snapshot(cols.keys.associateWith{emptyList()})
    val e=P.inspect(G.approve(scope,empty){},empty){};check(e.counts.values.all{it==0}&&!e.readyForWrite);println("PASS: empty inventory cannot grant write readiness")
    var n=0;P.inspect(approved,source){n++};for(stop in 1..n){var k=0;reject{P.inspect(approved,source){if(++k==stop)error("secret")}}};println("PASS: cancellation at every checkpoint")
    println("5 operational parity groups passed")
}
