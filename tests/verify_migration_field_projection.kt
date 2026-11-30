import com.altamam.app.data.local.MigrationFieldProjection as F
import com.altamam.app.data.local.MigrationIntegratedReview as G
import com.altamam.app.data.local.MigrationIdentityMap as M
import com.altamam.app.data.local.MigrationSourceSnapshot as S
import java.util.UUID

fun main() {
    val scope = M.Scope(UUID(1,2), UUID(3,4))
    val snapshotId = UUID(5,6)
    val columns = S.projectionColumns()
    fun row(t: String, vararg fields: Pair<String, Any?>) = S.Row(columns.getValue(t).associateWith { null } + fields)
    val source = S.Snapshot(columns.keys.associateWith { t -> when (t) {
        "employees" -> listOf(row(t,"id" to "0007","shift_id" to "sh","joined_date" to "2024-01-01","is_active" to 1L))
        "shifts" -> listOf(row(t,"id" to "sh"))
        "statuses" -> listOf(row(t,"id" to "s"))
        "employee_membership_periods" -> listOf(row(t,"employee_id" to "0007","start_date" to "2024-01-01","end_date" to "2024-01-31"),row(t,"employee_id" to "0007","start_date" to "2024-03-01"))
        "leave_permission_grants" -> listOf(row(t,"id" to "g","start_date" to "2024-01-20","end_date" to "2024-03-05"))
        "leave_permission_members" -> listOf(row(t,"grant_id" to "g","employee_id" to "0007"))
        "grant_member_periods" -> listOf(row(t,"grant_id" to "g","employee_id" to "0007","period_start" to "2024-01-01"))
        "excluded_attendance" -> listOf(row(t,"id" to "0009","employee_id" to "0007","attendance_date" to "2024-03-02","status_id" to "s","grant_id" to "g","version" to 3L,"source_type" to "grant","reason" to "سبب عربي","approved_by_user_id" to "old-user","approved_by_name" to "اسم","approved_at" to "original timestamp"))
        "audit_logs" -> listOf(row(t,"id" to 7L,"action_name" to "عملية","actor_user_id" to "old-user","actor_name" to "اسم","target_display" to "0007","created_at" to "local time","before_details" to "","after_details" to "تفاصيل","transaction_id" to "0001"))
        "system_meta" -> listOf(row(t,"meta_key" to "dataset_kind","meta_value" to "production"),row(t,"meta_key" to "audit_deleted_sha256:"+"a".repeat(64),"meta_value" to "2"))
        else -> emptyList()
    } })
    val approval = G.approve(scope, source) {}
    fun preview(s: S.Snapshot=source) = F.preview(approval,s,snapshotId) {}
    fun replace(t:String, rows:List<S.Row>) = S.Snapshot(source.tables+(t to rows))
    fun change(t:String, key:String, value:Any?) = replace(t, source.tables.getValue(t).map { S.Row(it.fields+(key to value)) })
    fun reject(b:()->Unit) { val e=runCatching(b).exceptionOrNull(); check(e is F.Rejected && e.message=="Migration field projection rejected") }
    fun rejectNew(s:S.Snapshot) = reject { F.preview(G.approve(scope,s){},s,snapshotId){} }
    var n=0
    fun test(name:String, b:()->Unit){b();n++;println("PASS: $name")}
    test("all 19 source tables and every extracted column classified") {
        val c=F.coverage(); check(c.size==19 && c.map{it.sourceTable}.toSet()==columns.keys)
        for(x in c) check(x.candidateFields+x.unresolvedFields.size==columns.getValue(x.sourceTable).size)
        check(c.count{it.implemented}==5); check(c.single{it.sourceTable=="daily_attendance"}.unresolvedFields.contains("approved_at"))
    }
    test("six historical output tables and UUID references") {
        val p=preview(); check(p.tables.size==6 && p.projectedCount==7 && !p.readyForWrite)
        val period=p.tables.getValue("at_employee_membership_periods").first().fields
        val link=p.tables.getValue("at_grant_member_periods").single().fields
        val member=p.tables.getValue("at_leave_permission_members").single().fields
        val expected=approval.review.identity.resolve(M.Kind.EMPLOYEE,"0007").toString()
        check(period["employee_id"]==expected && link["employee_id"]==expected && member["employee_id"]==expected)
        check(period["start_date"]==link["period_start"] && link["grant_id"]==member["grant_id"])
        check(p.tables.values.flatten().all{it.fields["organization_id"]==scope.organization.toString()})
    }
    test("preserves historical identity and raw approval fields") {
        val a=preview().tables.getValue("at_excluded_attendance").single().fields
        check(a["source_id"]=="0009" && a["reason"]=="سبب عربي" && a["approved_by_user_id"]=="old-user" && a["approved_at"]=="original timestamp" && a["version"]==3L)
        check(a["pending_origin_type"]==null)
    }
    test("audit and deletion metadata preserve values and lineage") {
        val p=preview(); val a=p.tables.getValue("at_imported_audit_events").single().fields
        val d=p.tables.getValue("at_imported_audit_deletions").single().fields
        check(a["source_id"]==7L && a["before_details"]=="" && a["transaction_id"]=="0001" && a["created_at"]=="local time")
        check(d["event_digest"]=="a".repeat(64) && d["deleted_count"]==2L)
        check(a["source_snapshot_id"]==snapshotId.toString() && d["source_snapshot_id"]==snapshotId.toString())
    }
    test("changed approved content and zero snapshot ID rejected") {
        reject { preview(change("audit_logs","after_details","different")) }
        reject { F.preview(approval,source,UUID(0,0)) {} }
    }
    test("malformed history types and duplicate audit IDs rejected") {
        rejectNew(change("audit_logs","id",0L)); rejectNew(change("audit_logs","actor_name",null)); rejectNew(change("audit_logs","created_at","bad\u0000value"))
        val audit=source.tables.getValue("audit_logs"); rejectNew(replace("audit_logs",audit+audit))
    }
    test("malformed deletion markers rejected without normalization") {
        for(v in listOf("0","01","2147483648","-1")) rejectNew(replace("system_meta",listOf(row("system_meta","meta_key" to "audit_deleted_sha256:"+"a".repeat(64),"meta_value" to v))))
        rejectNew(replace("system_meta",listOf(row("system_meta","meta_key" to "unexpected","meta_value" to "2"))))
        val d=source.tables.getValue("system_meta").last(); rejectNew(replace("system_meta",listOf(d,d)))
    }
    test("empty source still not authorized and results redacted") {
        val empty=S.Snapshot(columns.keys.associateWith{emptyList()}); val p=F.preview(G.approve(scope,empty){},empty,snapshotId){}
        check(!p.readyForWrite && p.projectedCount==0 && p.tables.size==6)
        check(!preview().toString().contains("0007") && !preview().toString().contains("سبب"))
    }
    test("cancellation at every checkpoint") {
        var count=0; F.preview(approval,source,snapshotId){count++}
        for(stop in 1..count){var i=0; reject{F.preview(approval,source,snapshotId){if(++i==stop) error("private")}}}
        println("Cancellation checkpoints: $count")
    }
    println("$n migration field projection groups passed")
}
