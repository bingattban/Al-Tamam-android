import com.altamam.app.data.local.MigrationFieldProjection as F
import com.altamam.app.data.local.MigrationIntegratedReview as G
import com.altamam.app.data.local.MigrationIdentityMap as M
import com.altamam.app.data.local.MigrationSourceSnapshot as S
import java.util.UUID
import com.altamam.app.data.local.MigrationReminderDisposition as D

fun main() {
    val scope = M.Scope(UUID(1,2), UUID(3,4)); val sid = UUID(5,6)
    val columns = S.projectionColumns()
    fun row(t:String,vararg f:Pair<String,Any?>)=S.Row(columns.getValue(t).associateWith{null}+f)
    val source=S.Snapshot(columns.keys.associateWith{t->when(t){
        "reminder_notes"->listOf(row(t,"id" to "legacy","title" to "عنوان","message" to "رسالة","author" to "اسم قديم","created_at" to "original timestamp","reminder_date" to null,"reminder_time" to "00:00","repeat_count" to 1L,"interval_minutes" to 5L,"stopped" to 1L,"deleted" to 1L,"legacy_single" to 1L,"source_rowid" to 3L),row(t,"id" to "scheduled","title" to "عنوان","message" to "نص","author" to "اسم","created_at" to "2024-01-01 03:00:00","reminder_date" to "2024-01-02","reminder_time" to "23:59","repeat_count" to 3L,"interval_minutes" to 60L,"stopped" to 0L,"deleted" to 0L,"legacy_single" to 0L,"source_rowid" to 7L))
        "reminder_deliveries"->listOf(row(t,"note_id" to "legacy","user_id" to "deleted-user","shown_count" to 1L,"next_at" to 0L),row(t,"note_id" to "scheduled","user_id" to "other","shown_count" to 2L,"next_at" to 1704153600123L))
        else->emptyList()
    }})
    val approved=G.approve(scope,source){}
    fun preview(s:S.Snapshot=source,id:UUID=sid)=F.reminderEvidencePreview(approved,s,id){}
    fun replace(t:String,rows:List<S.Row>)=S.Snapshot(source.tables+(t to rows))
    fun change(t:String,k:String,v:Any?,index:Int=0)=replace(t,source.tables.getValue(t).mapIndexed{i,r->if(i==index) S.Row(r.fields+(k to v)) else r})
    fun reject(b:()->Unit){val e=runCatching(b).exceptionOrNull();check(e is F.Rejected && e.message=="Migration field projection rejected")}
    fun rejectNew(s:S.Snapshot)=reject{F.reminderEvidencePreview(G.approve(scope,s){},s,sid){}}
    var n=0;fun test(name:String,b:()->Unit){b();n++;println("PASS: $name")}
    test("preserve all original note fields, including undated legacy tombstone") {
        val p=preview();check(p.projectedCount==4 && !p.readyForWrite && p.tables.size==2)
        val notes=p.tables.getValue("at_imported_reminder_notes");val f=notes.first().fields
        check(f["source_id"]=="legacy" && f["author"]=="اسم قديم" && f["created_at"]=="original timestamp" && f["reminder_date"]==null && f["legacy_single"]==true && f["deleted"]==true && f["source_rowid"]==3L)
        check(notes.last().fields["reminder_time"]=="23:59" && notes.last().fields["repeat_count"]==3L)
        check(p.tables.values.flatten().all{it.fields["source_snapshot_id"]==sid.toString() && it.fields["organization_id"]==scope.organization.toString()})
    }
    test("preserve raw deleted account IDs and epoch milliseconds without live receipt") {
        val p=preview();val r=p.tables.getValue("at_imported_reminder_deliveries")
        check(r.first().fields["source_user_id"]=="deleted-user" && r.first().fields["next_at_millis"]==0L)
        check(r.last().fields["next_at_millis"]==1704153600123L && r.last().fields["shown_count"]==2L)
        check(r.all{!it.fields.containsKey("read_at")});check(!p.tables.containsKey("at_reminder_reads"));check(!p.toString().contains("deleted-user"))
    }
    test("reject inconsistent schedule, state and row order") {
        for((k,v) in listOf("reminder_date" to "2024-02-30","reminder_time" to "24:00","repeat_count" to 2L,"interval_minutes" to 6L,"stopped" to 0L,"legacy_single" to 2L,"source_rowid" to 0L,"author" to "\u0000")) rejectNew(change("reminder_notes",k,v))
        rejectNew(change("reminder_notes","source_rowid",3L,1))
    }
    test("reject orphan, duplicate or invalid delivery") {
        for((k,v) in listOf("note_id" to "missing","user_id" to " ","shown_count" to 2L,"next_at" to -1L,"next_at" to "0")) rejectNew(change("reminder_deliveries",k,v))
        rejectNew(replace("reminder_deliveries",source.tables.getValue("reminder_deliveries").let{it+it.first()}))
    }
    test("source commitment and snapshot ID required") {reject{preview(change("reminder_notes","message","changed"))};reject{preview(change("reminder_deliveries","next_at",5L))};reject{preview(id=UUID(0,0))}}
    test("cancellation at each checkpoint") {var count=0;F.reminderEvidencePreview(approved,source,sid){count++};for(stop in 1..count){var i=0;reject{F.reminderEvidencePreview(approved,source,sid){if(++i==stop)error("private")}}};println("Cancellation checkpoints: $count")}
    test("explicit archive choices cover active and undated notes") {
        val r=D.inspect(approved,source,sid){};check(!r.readyForWrite)
        check(r.notes.map{it.reason}==listOf(D.Reason.UNDATED,D.Reason.ACTIVE_REPLAY_RISK))
        r.requireArchiveChoices(setOf("legacy","scheduled"))
        for(a in listOf(emptySet(),setOf("legacy"),setOf("scheduled"),setOf("legacy","scheduled","unknown"))) check(runCatching{r.requireArchiveChoices(a)}.exceptionOrNull() is D.Rejected)
    }
    test("delivery evidence for missing users never becomes a read receipt") {
        val r=D.inspect(approved,source,sid){};check(r.deliveries.all{it.account==D.Account.MISSING});check(r.deliveries.map{it.completed}==listOf(true,false));check(!r.toString().contains("deleted-user"))
    }
    test("stopped dated note does not require archive; choices remain explicit") {
        val s=change("reminder_notes","stopped",1L,1);val r=D.inspect(G.approve(scope,s){},s,sid){}
        check(r.notes.last().reason==D.Reason.INACTIVE);r.requireArchiveChoices(setOf("legacy"))
    }
    test("disposition rejects changed source and cancellation") {
        check(runCatching{D.inspect(approved,change("reminder_notes","message","changed"),sid){}}.exceptionOrNull() is D.Rejected)
        check(runCatching{D.inspect(approved,source,sid){error("private")}}.exceptionOrNull() is D.Rejected)
    }
    println("$n migration reminder evidence groups passed")
}
