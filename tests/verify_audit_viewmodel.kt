import com.altamam.app.model.*
import com.altamam.app.ui.state.*
fun main() {
    val root = UserAccount("root", "root", "root@example.invalid", "Root", UserRole.SUPER_ADMIN, null, true, true, "", "", 1L)
    val admin = root.copy(id="admin", role=UserRole.ADMIN, isProtectedRoot=false)
    val supervisor = admin.copy(id="supervisor", role=UserRole.SUPERVISOR)
    val e = AuditLogEntry(1,"action",root.id,"Root","person","2026-11-26","before","after","t1")
    val f = e.copy(id=2, transactionId="t2")
    val vm = AuditLogViewModel(); val owner = root.id to root.authVersion
    var count=0
    fun test(name:String, block:()->Unit) { block(); count++; println("PASS $name") }
    fun open(actor:UserAccount=root) { vm.openView(actor); val r=vm.search("",actor.id to actor.authVersion)!!; vm.finishLoad(r,Result.success(listOf(e,f))) }
    fun deletion()=vm.requestDeletion(e,owner)!!
    test("initial read") { open(); check(vm.state.value.logs==listOf(e,f) && vm.state.value.canDelete && !vm.state.value.loading) }
    test("other roles cannot delete") { for(u in listOf(admin,supervisor,root.copy(isProtectedRoot=false))) { open(u); check(!vm.state.value.canDelete && vm.requestDeletion(e,u.id to u.authVersion)==null) }; open() }
    test("inactive user") { vm.openView(root.copy(isActive=false)); check(vm.search("",owner)==null); open() }
    test("coalesced searches") { val a=vm.search("a",owner)!!; check(vm.search("ab",owner)==null); check(vm.search("abc",owner)==null); val b=vm.finishLoad(a,Result.success(listOf(e)))!!; check(b.query=="abc" && vm.state.value.loading); vm.finishLoad(b,Result.success(listOf(f))); check(vm.state.value.logs==listOf(f)); open() }
    test("old error ignored") { val a=vm.search("a",owner)!!; vm.search("b",owner); val b=vm.finishLoad(a,Result.failure(Exception("secret")))!!; check(vm.state.value.error==null); vm.finishLoad(b,Result.success(listOf(e))); check(vm.state.value.logs==listOf(e)); open() }
    test("duplicate result ignored") { val a=vm.search("a",owner)!!; vm.finishLoad(a,Result.success(listOf(f))); vm.finishLoad(a,Result.success(listOf(e))); check(vm.state.value.logs==listOf(f)); open() }
    test("failed read redacts error") { val a=vm.search("a",owner)!!; vm.finishLoad(a,Result.failure(Exception("secret"))); check(vm.state.value.logs.isEmpty() && vm.state.value.error=="تعذر تحميل سجل العمليات"); open() }
    test("wrong owner and loading block deletion") { check(vm.requestDeletion(e,admin.id to admin.authVersion)==null); val a=vm.search("a",owner)!!; check(vm.requestDeletion(e,owner)==null); vm.finishLoad(a,Result.success(listOf(e))); check(vm.requestDeletion(f,owner)==null); open() }
    test("changed snapshot rejected") { check(vm.requestDeletion(e.copy(afterDetails="changed"),owner)==null) }
    test("confirmation blocks search") { val d=deletion(); check(vm.search("b",owner)==null && vm.requestDeletion(f,owner)==null); vm.cancelDeletion(d); check(vm.state.value.deletion==null) }
    test("cancelled confirmation cannot be reused") { val a=deletion(); vm.cancelDeletion(a); val b=deletion(); vm.cancelDeletion(a); check(vm.state.value.deletion===b && vm.beginDeletion(a,owner,true)==null); vm.cancelDeletion(b) }
    test("password presence and owner required") { val d=deletion(); check(vm.beginDeletion(d,owner,false)==null); check(vm.beginDeletion(d,admin.id to admin.authVersion,true)==null); vm.cancelDeletion(d) }
    test("double submit blocked and failure retains dialog") { val d=deletion(); val t=vm.beginDeletion(d,owner,true)!!; check(vm.beginDeletion(d,owner,true)==null); vm.cancelDeletion(d); check(vm.state.value.deletion===d && vm.state.value.deleting); vm.finishDeletion(t,Result.failure(Exception())); check(vm.state.value.deletion===d && !vm.state.value.deleting && vm.state.value.deletionError!=null); vm.cancelDeletion(d) }
    test("success reloads current filter") { val r=vm.search("filter",owner)!!; vm.finishLoad(r,Result.success(listOf(e,f))); val d=deletion(); val t=vm.beginDeletion(d,owner,true)!!; val next=vm.finishDeletion(t,Result.success(Unit))!!; check(next.query=="filter" && vm.state.value.logs==listOf(f) && vm.state.value.deletion==null && vm.state.value.loading); check(vm.finishDeletion(t,Result.success(Unit))==null); vm.finishLoad(next,Result.success(listOf(f))); open() }
    test("session replacement rejects old read and deletion") { val a=vm.search("a",owner)!!; open(admin); vm.finishLoad(a,Result.success(listOf(e))); check(vm.state.value.logs==listOf(e,f) && !vm.state.value.canDelete); open(); val d=deletion(); val t=vm.beginDeletion(d,owner,true)!!; open(root.copy(authVersion=2)); check(vm.finishDeletion(t,Result.success(Unit))==null && vm.state.value.logs==listOf(e,f)) }
    test("clear view drops sensitive state") { open(); val r=vm.search("secret",owner)!!; vm.clearView(); check(vm.finishLoad(r,Result.success(listOf(e)))==null && vm.state.value.logs.isEmpty() && vm.state.value.searchQuery.isEmpty() && !vm.state.value.canDelete); check(vm.search("a",owner)==null) }
    println("$count audit ViewModel scenarios passed")
}
