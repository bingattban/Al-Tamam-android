import com.altamam.app.data.local.MigrationFieldProjection as F
import com.altamam.app.data.local.MigrationIntegratedReview as G
import com.altamam.app.data.local.MigrationIdentityMap as M
import com.altamam.app.data.local.MigrationSourceSnapshot as S
import java.util.UUID

fun main() {
    val scope=M.Scope(UUID(1,2),UUID(3,4)); val sid=UUID(5,6)
    val columns=S.projectionColumns()
    fun row(t:String,vararg f:Pair<String,Any?>)=S.Row(columns.getValue(t).associateWith{null}+f)
    val source=S.Snapshot(columns.keys.associateWith{t->when(t){
        "shifts"->listOf(row(t,"id" to "sh"))
        "employees"->listOf(row(t,"id" to "0007","shift_id" to "sh","joined_date" to "2024-01-01","is_active" to 1L))
        "employee_membership_periods"->listOf(row(t,"employee_id" to "0007","start_date" to "2024-01-01"))
        "import_runs"->listOf(row(t,"id" to "0001","actor_user_id" to "deleted-local-user","created_at" to "original time","total_rows" to 2L,"imported_count" to 1L,"rejected_count" to 1L))
        "import_row_results"->listOf(row(t,"run_id" to "0001","excel_row_number" to 2L,"outcome" to "imported","employee_id" to "0007","details" to "مستورد؛ الشفت الأصلي: أ"),row(t,"run_id" to "0001","excel_row_number" to 1048576L,"outcome" to "rejected","employee_id" to null,"details" to "مرفوض"))
        else->emptyList()
    }})
    val approved=G.approve(scope,source){}
    fun preview(s:S.Snapshot=source,id:UUID=sid)=F.importEvidencePreview(approved,s,id){}
    fun replace(t:String,rows:List<S.Row>)=S.Snapshot(source.tables+(t to rows))
    fun change(t:String,k:String,v:Any?,index:Int=0)=replace(t,source.tables.getValue(t).mapIndexed{i,r->if(i==index) S.Row(r.fields+(k to v)) else r})
    fun reject(b:()->Unit){val e=runCatching(b).exceptionOrNull();check(e is F.Rejected && e.message=="Migration field projection rejected")}
    fun rejectNew(s:S.Snapshot)=reject{F.importEvidencePreview(G.approve(scope,s){},s,sid){}}
    var n=0;fun test(name:String,b:()->Unit){b();n++;println("PASS: $name")}
    test("original run and results preserved without replay or Auth binding") {
        val p=preview();check(p.projectedCount==3 && !p.readyForWrite && p.tables.size==2)
        val run=p.tables.getValue("at_imported_excel_runs").single().fields
        check(run["source_id"]=="0001" && run["source_actor_user_id"]=="deleted-local-user" && run["created_at"]=="original time" && run["total_rows"]==2L)
        val rows=p.tables.getValue("at_imported_excel_rows");check(rows.first().fields["source_employee_id"]=="0007" && rows.last().fields["source_employee_id"]==null)
        check(rows.first().fields["details"]=="مستورد؛ الشفت الأصلي: أ" && rows.last().fields["excel_row_number"]==1048576L)
        check(p.tables.values.flatten().all{it.fields["source_snapshot_id"]==sid.toString() && it.fields["organization_id"]==scope.organization.toString()})
        check(!p.toString().contains("deleted-local-user"))
    }
    test("reject inconsistent counts and duplicates") {
        for((k,v) in listOf("total_rows" to 0L,"total_rows" to 3L,"imported_count" to -1L,"rejected_count" to 2147483648L,"total_rows" to "2")) rejectNew(change("import_runs",k,v))
        rejectNew(replace("import_runs",source.tables.getValue("import_runs").let{it+it.first()}))
        rejectNew(replace("import_row_results",source.tables.getValue("import_row_results").dropLast(1)))
        val runs=source.tables.getValue("import_runs").map{S.Row(it.fields+mapOf("total_rows" to 3L,"imported_count" to 2L))}
        rejectNew(replace("import_runs",runs))
    }
    test("reject orphan, invalid outcome, employee and Excel row") {
        for((k,v) in listOf("run_id" to "missing","excel_row_number" to 0L,"excel_row_number" to 1048577L,"outcome" to "unknown","employee_id" to null,"employee_id" to "missing","details" to "\u0000")) rejectNew(change("import_row_results",k,v))
        rejectNew(change("import_row_results","employee_id","0007",1))
        rejectNew(change("import_row_results","excel_row_number",2L,1))
    }
    test("reject changed commitment and zero snapshot ID") {reject{preview(change("import_row_results","details","changed"))};reject{preview(id=UUID(0,0))}}
    test("empty imports retain both empty target tables") {
        val s=S.Snapshot(source.tables+mapOf("import_runs" to emptyList(),"import_row_results" to emptyList()))
        val p=F.importEvidencePreview(G.approve(scope,s){},s,sid){};check(p.projectedCount==0 && p.tables.size==2 && !p.readyForWrite)
    }
    test("cancellation at each checkpoint") {var count=0;F.importEvidencePreview(approved,source,sid){count++};for(stop in 1..count){var i=0;reject{F.importEvidencePreview(approved,source,sid){if(++i==stop)error("private")}}};println("Cancellation checkpoints: $count")}
    println("$n migration Excel evidence groups passed")
}
