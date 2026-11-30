import com.altamam.app.data.local.MigrationAuditOriginReview as A
import com.altamam.app.data.local.MigrationRolloverContinuityReview as R
import com.altamam.app.data.local.MigrationIntegratedReview as G
import com.altamam.app.data.local.MigrationSourceSnapshot as S
import com.altamam.app.data.local.MigrationIdentityMap as M
import java.util.UUID
import com.altamam.app.data.local.MigrationAcceptanceReview as Q
import com.altamam.app.data.local.MigrationEvidenceDisposition as D

fun main() {
    val scope=M.Scope(UUID(1,2),UUID(3,4)); val cols=S.projectionColumns()
    fun row(t:String,vararg f:Pair<String,Any?>)=S.Row(cols.getValue(t).associateWith{null as Any?}+f)
    val time="2024-01-01 10:00:00+03:00"; val target="اسم فرد (001)"
    fun att(id:String,day:String,status:String,source:String,grant:String?=null,actor:String?=null,reason:String?=null,origin:String?=null,version:Long=1L)=row("daily_attendance","id" to id,"employee_id" to "e","attendance_date" to day,"status_id" to status,"source_type" to source,"grant_id" to grant,"approved_by_user_id" to actor,"approved_at" to time,"reason" to reason,"pending_origin_type" to origin,"version" to version)
    fun audit(id:Long,action:String,display:String,after:String,tx:String?="t",actor:String?="u",whenAt:String=time,before:String="لا يوجد سجل سابق")=row("audit_logs","id" to id,"action_name" to action,"target_display" to display,"after_details" to after,"before_details" to before,"transaction_id" to tx,"actor_user_id" to actor,"created_at" to whenAt)
    val summary=audit(2L,"اعتماد التمام اليومي","إجازة","ملخص",before="الفترة: 2024-01-01 إلى 2024-01-01")
    val grantAudit=audit(1L,"تغيير سجل التمام","$target | 2024-01-01","الحالة: l | الإجازة/الإذن: g | السبب: -")
    val correctionAudit=audit(3L,"استدراك حالة سابقة","$target | 2024-01-03","موجود | التاريخ: 2024-01-03 | السبب: -",tx="c")
    val records=listOf(att("a","2024-01-01","l","grant_auto","g","u"),att("b","2024-01-02","p","smart_pending",reason="انتهت الإجازة — بانتظار تحديد الحالة",origin="leave"),att("c","2024-01-03","m","correction",actor="u"),att("d","2024-01-04","m","auto_rollover"))
    fun grant(id:String="g",frozen:Long=1L)=row("leave_permission_grants","id" to id,"grant_type" to "leave","start_date" to "2024-01-01","end_date" to "2024-01-01","created_by_user_id" to "u","created_at" to time,"is_frozen" to frozen)
    fun source(att:List<S.Row> = records,audits:List<S.Row> = listOf(grantAudit,summary,correctionAudit),gs:List<S.Row> = listOf(grant()))=S.Snapshot(cols.keys.associateWith{t->when(t){
        "employees"->listOf(row(t,"id" to "e","full_name" to "اسم فرد","employee_code" to "001","shift_id" to "sh","joined_date" to "2024-01-01","is_active" to 1L))
        "shifts"->listOf(row(t,"id" to "sh"))
        "statuses"->listOf(row(t,"id" to "l","code_key" to "leave","name" to "إجازة"),row(t,"id" to "p","code_key" to "pending_confirm","name" to "انتظار"),row(t,"id" to "m","code_key" to "present","name" to "موجود"),row(t,"id" to "n","code_key" to "permission","name" to "إذن"))
        "employee_membership_periods"->listOf(row(t,"employee_id" to "e","start_date" to "2024-01-01"))
        "leave_permission_grants"->gs
        "leave_permission_members"->gs.map{row(t,"grant_id" to it.fields.getValue("id"),"employee_id" to "e")}
        "grant_member_periods"->gs.map{row(t,"grant_id" to it.fields.getValue("id"),"employee_id" to "e","period_start" to "2024-01-01")}
        "daily_attendance"->att
        "audit_logs"->audits
        else->emptyList()
    }})
    fun inspect(s:S.Snapshot=source())=A.inspect(G.approve(scope,s){},s){}
    fun rollover(s:S.Snapshot=source())=R.inspect(G.approve(scope,s){},s){}
    val good=inspect();check(good.members.single().candidateAuditId==1L && !good.readyForWrite);check(good.attendance.map{it.finding}==listOf(A.Finding.CANDIDATE,A.Finding.BATCH_ONLY,A.Finding.CANDIDATE,A.Finding.BATCH_ONLY));println("PASS: grant and correction candidates; automatic batch not a receipt")
    check(inspect(source(audits=listOf(grantAudit,correctionAudit))).members.single().finding==A.Finding.MISSING);println("PASS: grant summary required")
    val duplicate=audit(4L,"تغيير سجل التمام","$target | 2024-01-01","الحالة: l | الإجازة/الإذن: g | السبب: -")
    check(inspect(source(audits=listOf(grantAudit,duplicate,summary,correctionAudit))).members.single().finding==A.Finding.AMBIGUOUS);println("PASS: duplicate plausible grant audit")
    val wrong=audit(3L,"استدراك حالة سابقة","$target | 2024-01-03","موجود | التاريخ: 2024-01-03 | السبب: -",actor="other")
    check(inspect(source(audits=listOf(grantAudit,summary,wrong))).attendance[2].finding==A.Finding.MISSING);println("PASS: correction actor mismatch")
    val old=audit(1L,"تغيير سجل التمام","$target | 2024-01-01","الحالة: l | الإجازة/الإذن: g | السبب: -",whenAt="2024-01-01 09:00:00+03:00")
    check(inspect(source(audits=listOf(old,summary))).members.single().finding==A.Finding.MISSING);println("PASS: earlier audit not matched")
    check(inspect(source(gs=listOf(grant(frozen=0L)))).members.single().finding==A.Finding.INCONSISTENT);println("PASS: unfrozen grant not matched")
    check(runCatching{inspect(source(audits=listOf(grantAudit,grantAudit)))}.exceptionOrNull() is A.Rejected);println("PASS: duplicate original audit ID rejected")
    val s=source();val approved=G.approve(scope,s){};check(runCatching{A.inspect(approved,source(audits=emptyList())){}}.exceptionOrNull() is A.Rejected);var n=0;A.inspect(approved,s){n++};for(stop in 1..n){var k=0;check(runCatching{A.inspect(approved,s){if(++k==stop)error("private")}}.exceptionOrNull() is A.Rejected)};println("PASS: sealed source and cancellation")
    check(rollover().map{it.finding}==listOf(R.Finding.RULE_MATCH,R.Finding.RULE_MATCH));println("PASS: actual daily rules for grant end and ordinary carry-forward")
    check(rollover(source(att=records.take(3)+att("d","2024-01-04","n","auto_rollover"))).last().finding==R.Finding.DIFFERENT_RESULT);println("PASS: different carry-forward status")
    check(rollover(source(att=records.take(2)+records.last())).last().finding==R.Finding.MISSING_CONTEXT);println("PASS: no carry-forward across missing predecessor")
    check(rollover(source(att=records.take(3)+att("d","2024-01-04","m","auto_rollover",version=2L))).last().finding==R.Finding.REVISED_ROW);println("PASS: revised automatic row")
    check(rollover(source(gs=listOf(grant(),grant("h")))).first().finding==R.Finding.CONFLICT);println("PASS: overlapping grants")
    check(rollover(source(att=listOf(att("a","2024-01-01","l","grant_auto","g")))).single().finding==R.Finding.RULE_MATCH);println("PASS: system-generated grant evaluated by actual rule")
    n=0;R.inspect(approved,s){n++};for(stop in 1..n){var k=0;check(runCatching{R.inspect(approved,s){if(++k==stop)error("private")}}.exceptionOrNull() is R.Rejected)};check(runCatching{R.inspect(approved,source(att=records.dropLast(1))) {}}.exceptionOrNull() is R.Rejected);println("PASS: continuity sealed source and cancellation")
    fun disposition(x:S.Snapshot=source())=D.inspect(G.approve(scope,x){},x){}
    val review=disposition();check(!review.readyForWrite && review.attendance.size==4 && review.members.size==1)
    check(review.attendance.map{it.action}==listOf(D.Action.VERIFY_CANDIDATE,D.Action.REVIEW_HISTORY_ONLY,D.Action.VERIFY_CANDIDATE,D.Action.REVIEW_HISTORY_ONLY));println("PASS: complete queue; even rule match is not provenance")
    check(disposition(source(audits=emptyList())).members.single().action==D.Action.REVIEW_HISTORY_ONLY);println("PASS: absent evidence retained for explicit history review")
    check(disposition(source(audits=listOf(grantAudit,duplicate,summary,correctionAudit))).members.single().action==D.Action.RESOLVE_CONFLICT);println("PASS: ambiguous member blocks candidate")
    check(disposition(source(att=records.take(3)+att("d","2024-01-04","n","auto_rollover"))).attendance.last().action==D.Action.RESOLVE_CONFLICT);println("PASS: conflicting rollover cannot be silently archived")
    check(runCatching{D.inspect(approved,source(audits=emptyList())){}}.exceptionOrNull() is D.Rejected);check(runCatching{D.inspect(approved,s){error("private")}}.exceptionOrNull() is D.Rejected);println("PASS: disposition seal and cancellation")
    val central=Q.inspect(approved,s,UUID(5,6),emptySet()){}
    check(central.items.size==5 && central.conflictCount==0 && !central.readyForWrite)
    val conflict=source(att=records.take(3)+att("d","2024-01-04","n","auto_rollover"))
    val blocked=Q.inspect(G.approve(scope,conflict){},conflict,UUID(5,6),emptySet()){}
    check(blocked.items.single{it.key.first=="d"}.action==Q.Action.HOLD_CONFLICT && blocked.conflictCount>0 && !blocked.readyForWrite)
    check(runCatching{Q.inspect(approved,conflict,UUID(5,6),emptySet()){}}.exceptionOrNull() is Q.Rejected)
    println("PASS: centralized review preserves conflicts and rejects changed source")
    // A pending status with a non-pending source was previously absent from the
    // continuity check. It must now be a conflict in the central review.
    val wrongPending=source(att=records.take(1)+att("b","2024-01-02","p","correction",actor="u")+records.drop(2))
    val pr=Q.inspect(G.approve(scope,wrongPending){},wrongPending,UUID(5,6),emptySet()){}
    check(pr.items.single{it.key.first=="b"}.let{it.action==Q.Action.HOLD_CONFLICT && it.finding.endsWith("AMBIGUOUS_OR_INCONSISTENT")})
    check(central.items.single{it.key.first=="b"}.finding.endsWith("CANDIDATE"))
    println("PASS: pending-origin findings reach the central decision commitment")
    // The source permits inactive historical rows outside membership, but matching
    // audit text cannot convert those records into operational candidates.
    val inactive = source(att=listOf(records[2]), gs=emptyList())
    val inactiveTables = inactive.tables + ("employees" to inactive.tables.getValue("employees").map {
        S.Row(it.fields + mapOf("is_active" to 0L, "removed_date" to "2024-01-02"))
    }) + ("employee_membership_periods" to inactive.tables.getValue("employee_membership_periods").map {
        S.Row(it.fields + ("end_date" to "2024-01-02"))
    })
    val outside = S.Snapshot(inactiveTables)
    check(inspect(outside).attendance.single().finding == A.Finding.MISSING)
    check(disposition(outside).attendance.single().action == D.Action.REVIEW_HISTORY_ONLY)
    println("PASS: inactive legacy correction outside membership stays historical")
    val disjoint = source(att=emptyList(), gs=listOf(grant()))
    val disjointTables = disjoint.tables + ("employees" to disjoint.tables.getValue("employees").map {
        S.Row(it.fields + ("joined_date" to "2024-01-02"))
    }) + ("employee_membership_periods" to disjoint.tables.getValue("employee_membership_periods").map {
        S.Row(it.fields + ("start_date" to "2024-01-02"))
    }) + ("grant_member_periods" to disjoint.tables.getValue("grant_member_periods").map {
        S.Row(it.fields + ("period_start" to "2024-01-02"))
    })
    val noOverlap = S.Snapshot(disjointTables)
    check(inspect(noOverlap).members.single().finding == A.Finding.INCONSISTENT)
    check(disposition(noOverlap).members.single().action == D.Action.RESOLVE_CONFLICT)
    println("PASS: grant membership without date overlap blocks the candidate")
    val archived = row("excluded_attendance", *records[2].fields.map { it.key to it.value }.toTypedArray())
    val archiveOnly = S.Snapshot(inactiveTables + mapOf("daily_attendance" to emptyList(), "excluded_attendance" to listOf(archived)))
    val archiveReview = Q.inspect(G.approve(scope,archiveOnly){},archiveOnly,UUID(5,6),emptySet()){}
    check(archiveReview.items.single().let { it.key.kind == Q.Kind.EXCLUDED_ATTENDANCE && it.key.first == "c" && it.action == Q.Action.REVIEW_HISTORY_ONLY })
    check(!archiveReview.readyForWrite)
    println("PASS: excluded attendance has separate immutable history review")
    println("25 audit origin and rollover continuity groups passed")
}
