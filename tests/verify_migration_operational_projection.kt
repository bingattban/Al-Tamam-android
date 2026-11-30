import com.altamam.app.data.local.MigrationFieldProjection as F
import com.altamam.app.data.local.MigrationIntegratedReview as G
import com.altamam.app.data.local.MigrationIdentityMap as M
import com.altamam.app.data.local.MigrationSourceSnapshot as S
import java.util.UUID

fun main() {
    val scope = M.Scope(UUID(1,2), UUID(3,4))
    val columns = S.projectionColumns()
    fun row(t:String,vararg fields:Pair<String,Any?>) = S.Row(columns.getValue(t).associateWith { null }+fields)
    val source = S.Snapshot(columns.keys.associateWith { t -> when(t) {
        "shifts" -> listOf(row(t,"id" to "sh","name" to "أ"))
        "statuses" -> listOf(row(t,"id" to "s","name" to "موجود","symbol" to "م","code_key" to "present","color_hex" to "#123AbC","is_archived" to 0L))
        "employees" -> listOf(row(t,"id" to "0007","employee_code" to "0007","rank" to "رتبة","full_name" to "اسم فرد","shift_id" to "sh","joined_date" to "2024-01-01","is_active" to 1L))
        "employee_membership_periods" -> listOf(row(t,"employee_id" to "0007","start_date" to "2024-01-01"))
        "employee_code_registry" -> listOf(row(t,"employee_id" to "0007","employee_code" to "0006","registered_at" to "2024-01-01 03:00:00"),row(t,"employee_id" to "0007","employee_code" to "0007","registered_at" to "2024-01-02 03:00:00+03:00"))
        "employee_history" -> listOf(row(t,"id" to "h1","employee_id" to "0007","employee_code" to "0006","effective_date" to "2024-01-01","full_name" to "اسم فرد","rank" to "رتبة","shift_id" to "sh","source_rowid" to 2L),row(t,"id" to "h2","employee_id" to "0007","employee_code" to "0007","effective_date" to "2024-01-01","full_name" to "اسم فرد","rank" to "رتبة","shift_id" to "sh","source_rowid" to 5L))
        "status_definition_history" -> listOf(row(t,"id" to "s1","status_id" to "s","effective_date" to "0001-01-01","name" to "موجود","symbol" to "م","color_hex" to "#123AbC","source_rowid" to 4L))
        "daily_attendance" -> listOf(row(t,"id" to "day","employee_id" to "0007","attendance_date" to "2024-01-02","status_id" to "s","version" to 3L,"reason" to "unmapped original"))
        else -> emptyList()
    } })
    val approval=G.approve(scope,source){}
    fun preview(s:S.Snapshot=source)=F.operationalPreview(approval,s){}
    fun replace(t:String,rows:List<S.Row>)=S.Snapshot(source.tables+(t to rows))
    fun change(t:String,k:String,v:Any?,i:Int=0)=replace(t,source.tables.getValue(t).mapIndexed{j,r->if(i==j) S.Row(r.fields+(k to v)) else r})
    fun reject(b:()->Unit){val e=runCatching(b).exceptionOrNull(); check(e is F.Rejected && e.message=="Migration field projection rejected")}
    fun rejectNew(s:S.Snapshot)=reject{F.operationalPreview(G.approve(scope,s){},s){}}
    var n=0
    fun test(name:String,b:()->Unit){b();n++;println("PASS: $name")}
    test("seven target tables, references and strict flags") {
        val p=preview();check(p.tables.size==7 && p.projectedCount==9 && !p.readyForWrite)
        val emp=p.tables.getValue("at_employees").single().fields
        val sh=p.tables.getValue("at_shifts").single().fields
        val st=p.tables.getValue("at_statuses").single().fields
        val day=p.tables.getValue("at_attendance").single().fields
        check(emp["id"]==day["employee_id"] && emp["shift_id"]==sh["id"] && st["id"]==day["status_id"])
        check(emp["employee_code"]=="0007" && emp["active"]==true && st["archived"]==false)
        check(day["revision"]==3L && !day.containsKey("reason"))
        check(F.coverage().single{it.sourceTable=="daily_attendance"}.unresolvedFields.contains("reason"))
        check(p.tables.values.flatten().all{it.fields["organization_id"]==scope.organization.toString()})
    }
    test("history keeps source row order and positive revisions") {
        val p=preview(); check(p.tables.getValue("at_employee_history").map{it.fields["revision"]}==listOf(2L,5L))
        check(p.tables.getValue("at_status_history").single().fields["effective_date"]=="0001-01-01")
        rejectNew(change("employee_history","source_rowid",2L,1));rejectNew(change("status_definition_history","source_rowid",0L))
    }
    test("registry preserves owners and converts timestamps to UTC") {
        val r=preview().tables.getValue("at_employee_code_registry");check(r.map{it.fields["employee_code"]}==listOf("0006","0007"))
        check(r.map{it.fields["registered_at"]}==listOf("2024-01-01T00:00:00Z","2024-01-02T00:00:00Z"))
        rejectNew(replace("employee_code_registry",source.tables.getValue("employee_code_registry").drop(1)))
        rejectNew(change("employee_code_registry","employee_id","unknown"))
        rejectNew(replace("employee_code_registry",source.tables.getValue("employee_code_registry")+source.tables.getValue("employee_code_registry").first()))
    }
    test("invalid legacy timestamps and types rejected") {
        for(v in listOf("2024-02-30 03:00:00","2024-01-01 03:00:00+30:00","now","2024-01-01T03:00:00",null,1L)) rejectNew(change("employee_code_registry","registered_at",v))
        rejectNew(change("statuses","is_archived",2L));rejectNew(change("statuses","color_hex","red"));rejectNew(change("shifts","name"," "))
    }
    test("target uniqueness and reference checks") {
        val status=source.tables.getValue("statuses").single();rejectNew(replace("statuses",listOf(status,S.Row(status.fields+("id" to "s2")))))
        rejectNew(change("employee_history","shift_id","missing"));rejectNew(change("status_definition_history","status_id","missing"))
    }
    test("approved unmapped field changes rejected and output redacted") {
        reject{preview(change("daily_attendance","reason","different"))};check(!preview().toString().contains("0007"))
    }
    test("cancel at every checkpoint") {
        var count=0;F.operationalPreview(approval,source){count++}
        for(stop in 1..count){var i=0;reject{F.operationalPreview(approval,source){if(++i==stop) error("private")}}}
        println("Cancellation checkpoints: $count")
    }
    val evidenceId = UUID(5,6)
    val original = S.Snapshot(source.tables + ("daily_attendance" to source.tables.getValue("daily_attendance").map {
        S.Row(it.fields + mapOf("id" to "0009", "source_type" to "manual", "reason" to "سبب أصلي", "approved_by_user_id" to "old-user", "approved_by_name" to "اسم", "approved_at" to "original timestamp"))
    }))
    val originalApproval = G.approve(scope,original){}
    fun evidence(s:S.Snapshot=original, snapshotId:UUID=evidenceId)=F.activeAttendanceEvidencePreview(originalApproval,s,snapshotId){}
    fun changedOriginal(key:String,value:Any?)=S.Snapshot(original.tables+ ("daily_attendance" to original.tables.getValue("daily_attendance").map{S.Row(it.fields+(key to value))}))
    test("active attendance original evidence preserves every field without writing") {
        val p=evidence();val a=p.tables.getValue("at_imported_active_attendance").single().fields
        val live=F.operationalPreview(originalApproval,original){}.tables.getValue("at_attendance").single().fields
        check(a.size==14 && p.projectedCount==1 && !p.readyForWrite)
        check(a["source_id"]=="0009" && a["source_snapshot_id"]==evidenceId.toString() && a["reason"]=="سبب أصلي")
        check(a["approved_by_user_id"]=="old-user" && a["approved_by_name"]=="اسم" && a["approved_at"]=="original timestamp")
        check(a["source_type"]=="manual" && a["grant_id"]==null && a["pending_origin_type"]==null)
        check(a["employee_id"]==live["employee_id"] && a["status_id"]==live["status_id"] && a["attendance_date"]==live["official_date"] && a["version"]==live["revision"])
        check(!p.toString().contains("سبب أصلي"))
    }
    test("active evidence rejects changed snapshot, null mandatory values and invalid lineage") {
        reject{evidence(changedOriginal("reason","changed"))};reject{evidence(snapshotId=UUID(0,0))}
        for((k,v) in listOf("approved_at" to null,"source_type" to null,"approved_by_name" to "bad\u0000text")) {
            val bad=changedOriginal(k,v);reject{F.activeAttendanceEvidencePreview(G.approve(scope,bad){},bad,evidenceId){}}
        }
    }
    test("active evidence cancellation at every checkpoint") {
        var count=0;F.activeAttendanceEvidencePreview(originalApproval,original,evidenceId){count++}
        for(stop in 1..count){var i=0;reject{F.activeAttendanceEvidencePreview(originalApproval,original,evidenceId){if(++i==stop) error("private")}}}
        println("Active evidence cancellation checkpoints: $count")
    }
    val historic = S.Snapshot(source.tables + mapOf(
        "employee_history" to source.tables.getValue("employee_history").map { S.Row(it.fields + mapOf("changed_by_name" to "اسم قديم", "changed_by_user_id" to "legacy", "shift_name_snapshot" to "قديم", "created_at" to "original time")) },
        "status_definition_history" to source.tables.getValue("status_definition_history").map { S.Row(it.fields + mapOf("text_color_hex" to "#000001", "created_at" to "original time")) }
    ))
    val historicApproval = G.approve(scope,historic){}
    fun historical(s:S.Snapshot=historic)=F.originalHistoryPreview(historicApproval,s,evidenceId){}
    test("original history keeps IDs, row order, raw metadata and UUID references") {
        val p=historical(); check(p.projectedCount==3 && !p.readyForWrite)
        val e=p.tables.getValue("at_imported_employee_history"); val st=p.tables.getValue("at_imported_status_history").single().fields
        check(e.map{it.fields["source_id"]}==listOf("h1","h2") && e.map{it.fields["source_rowid"]}==listOf(2L,5L))
        check(e.first().fields["changed_by_name"]=="اسم قديم" && e.first().fields["shift_name_snapshot"]=="قديم" && e.first().fields["changed_by_user_id"]=="legacy")
        check(st["text_color_hex"]=="#000001" && st["created_at"]=="original time")
        check(e.first().fields["employee_id"]==preview().tables.getValue("at_employees").single().fields["id"])
        check(p.tables.values.flatten().all{it.fields["source_snapshot_id"]==evidenceId.toString()})
        check(!p.toString().contains("اسم قديم"))
    }
    test("original history refuses changed evidence and duplicate source identity") {
        fun modify(k:String,v:Any?)=S.Snapshot(historic.tables+ ("employee_history" to historic.tables.getValue("employee_history").mapIndexed{i,r->if(i==1) S.Row(r.fields+(k to v)) else r}))
        reject{historical(modify("changed_by_name","different"))}
        for ((k,v) in listOf("id" to "h1", "source_rowid" to 2L, "changed_by_name" to null)) {
            val bad=modify(k,v); reject{F.originalHistoryPreview(G.approve(scope,bad){},bad,evidenceId){}}
        }
        reject{F.originalHistoryPreview(historicApproval,historic,UUID(0,0)){}}
    }
    test("original history rejects cancellation at every checkpoint") {
        var count=0;F.originalHistoryPreview(historicApproval,historic,evidenceId){count++}
        for(stop in 1..count){var i=0;reject{F.originalHistoryPreview(historicApproval,historic,evidenceId){if(++i==stop) error("private")}}}
        println("Original history cancellation checkpoints: $count")
    }
    println("$n migration operational projection groups passed")
}
