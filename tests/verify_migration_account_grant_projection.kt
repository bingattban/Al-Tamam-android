import com.altamam.app.data.local.MigrationFieldProjection as F
import com.altamam.app.data.local.MigrationIntegratedReview as G
import com.altamam.app.data.local.MigrationIdentityMap as M
import com.altamam.app.data.local.MigrationSourceSnapshot as S
import java.util.UUID

fun main() {
    val scope=M.Scope(UUID(1,2),UUID(3,4)); val root=UUID(5,6); val supervisor=UUID(7,8)
    val columns=S.projectionColumns()
    fun row(t:String,vararg f:Pair<String,Any?>)=S.Row(columns.getValue(t).associateWith{null}+f)
    val source=S.Snapshot(columns.keys.associateWith{t->when(t){
        "shifts"->listOf(row(t,"id" to "sh"))
        "employees"->listOf(row(t,"id" to "emp","shift_id" to "sh","joined_date" to "2024-01-01","is_active" to 1L))
        "employee_membership_periods"->listOf(row(t,"employee_id" to "emp","start_date" to "2024-01-01"))
        "users"->listOf(row(t,"id" to "root","role" to "super_admin","is_active" to 1L,"is_protected_root" to 1L),row(t,"id" to "sup","role" to "supervisor","is_active" to 1L,"is_protected_root" to 0L,"linked_employee_id" to "emp"))
        "leave_permission_grants"->listOf(row(t,"id" to "g","grant_type" to "leave","scope_type" to "shift_group","source_shift_id" to "sh","source_shift_name_snapshot" to "اسم","start_date" to "2024-01-01","end_date" to "2024-01-02","reason" to "سبب","created_by_user_id" to "root","created_at" to "2024-01-01 03:00:00+03:00","is_frozen" to 1L))
        "reminder_notes"->listOf(row(t,"id" to "n","title" to "عنوان","message" to "رسالة","author" to "اسم سابق","created_at" to "2024-01-01 03:00:00","reminder_date" to "2024-01-02","reminder_time" to "12:30","repeat_count" to 2L,"interval_minutes" to 15L,"stopped" to 1L,"deleted" to 0L,"legacy_single" to 0L))
        else->emptyList()
    }})
    val bindings=listOf(F.AccountBinding("root",root,"super_admin",true,null,null),F.AccountBinding("sup",supervisor,"supervisor",true,"emp",listOf("emp")))
    val authors=mapOf("n" to "root"); val approved=G.approve(scope,source){}
    fun preview(s:S.Snapshot=source,b:List<F.AccountBinding> = bindings,a:Map<String,String> = authors)=F.accountGrantPreview(approved,s,b,a){}
    fun change(t:String,k:String,v:Any?)=S.Snapshot(source.tables+(t to source.tables.getValue(t).mapIndexed{i,r->if(i==0) S.Row(r.fields+(k to v)) else r}))
    fun reject(b:()->Unit){val e=runCatching(b).exceptionOrNull();check(e is F.Rejected && e.message=="Migration field projection rejected")}
    fun rejectNew(s:S.Snapshot)=reject{F.accountGrantPreview(G.approve(scope,s){},s,bindings,authors){}}
    var n=0;fun test(name:String,b:()->Unit){b();n++;println("PASS: $name")}
    test("exact Auth bindings and source roles") {val p=preview();check(!p.readyForWrite && p.tables.size==4 && p.projectedCount==5);check(p.tables.getValue("at_memberships").first().fields["user_id"]==root.toString());check(p.tables.getValue("at_supervisor_scope").single().fields["employee_id"]==approved.review.identity.resolve(M.Kind.EMPLOYEE,"emp").toString())}
    test("role, activity and protected root cannot change") {reject{preview(b=bindings.map{it.copy(role="admin")})};reject{preview(b=bindings.map{it.copy(active=false)})};rejectNew(change("users","is_protected_root",0L));rejectNew(change("users","linked_employee_id","emp"))}
    test("duplicate missing nil Auth bindings rejected") {reject{preview(b=bindings.dropLast(1))};reject{preview(b=bindings.map{it.copy(authId=root)})};reject{preview(b=bindings.map{it.copy(authId=UUID(0,0))})};reject{preview(b=listOf(bindings.first(),bindings.first()))}}
    test("scope is explicit, no implicit access") {reject{preview(b=listOf(bindings.first(),bindings.last().copy(scope=null)))};reject{preview(b=listOf(bindings.first(),bindings.last().copy(scope=listOf("emp","emp"))))};reject{preview(b=listOf(bindings.first().copy(scope=listOf("emp")),bindings.last()))};check(preview(b=listOf(bindings.first(),bindings.last().copy(scope=emptyList()))).tables.getValue("at_supervisor_scope").isEmpty())}
    test("grant preserves actor, date, reason, freeze and shift") {val f=preview().tables.getValue("at_leave_permission_grants").single().fields;check(f["created_by_user_id"]==root.toString() && f["created_at"]=="2024-01-01T00:00:00Z" && f["reason"]=="سبب" && f["is_frozen"]==true);rejectNew(change("leave_permission_grants","created_by_user_id","missing"));rejectNew(change("leave_permission_grants","grant_type","permission"));rejectNew(change("leave_permission_grants","is_frozen",2L))}
    test("note author explicitly reviewed, never inferred by name") {val f=preview().tables.getValue("at_reminder_notes").single().fields;check(f["author_user_id"]==root.toString() && f["created_at"]=="2024-01-01T00:00:00Z" && f["reminder_time"]=="12:30");reject{preview(a=emptyMap())};reject{preview(a=mapOf("n" to "اسم سابق"))};reject{preview(a=authors+("extra" to "root"))}}
    test("unsupported note schedule and state fail closed") {rejectNew(change("reminder_notes","reminder_date",null));rejectNew(change("reminder_notes","reminder_time","24:00"));rejectNew(change("reminder_notes","stopped",0L)); val invalidDeleted=change("reminder_notes","stopped",0L); rejectNew(S.Snapshot(invalidDeleted.tables+("reminder_notes" to listOf(S.Row(invalidDeleted.tables.getValue("reminder_notes").single().fields+("deleted" to 1L))))));rejectNew(change("reminder_notes","legacy_single",1L));rejectNew(change("reminder_notes","repeat_count",101L));rejectNew(change("reminder_notes","interval_minutes",6L))}
    test("direct preview requires explicit archive for active notes and captures caller choices before callbacks") {
        val active=change("reminder_notes","stopped",0L);val a=G.approve(scope,active){}
        reject{F.accountGrantPreview(a,active,bindings,authors){}}
        val archive=mutableSetOf("n"); val mutableBindings=bindings.toMutableList()
        val p=F.accountGrantPreview(a,active,mutableBindings,emptyMap(),archive){archive.clear();mutableBindings.clear()}
        check(p.tables.getValue("at_reminder_notes").isEmpty() && !p.readyForWrite)
        reject{F.accountGrantPreview(a,active,bindings,emptyMap(),setOf("missing")){}}
    }
    test("approved source and redacted output") {reject{preview(s=change("reminder_notes","author","changed"))};check(!preview().toString().contains("اسم سابق"));check(!bindings.first().toString().contains(root.toString()));check(!preview().tables.containsKey("at_reminder_reads"))}
    test("cancellation at each checkpoint") {var count=0;F.accountGrantPreview(approved,source,bindings,authors){count++};for(stop in 1..count){var i=0;reject{F.accountGrantPreview(approved,source,bindings,authors){if(++i==stop)error("private")}}};println("Cancellation checkpoints: $count")}
    println("$n migration account grant projection groups passed")
}
