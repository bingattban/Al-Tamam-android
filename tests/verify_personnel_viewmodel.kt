import com.altamam.app.model.*
import com.altamam.app.ui.state.*
fun main() {
    val root = UserAccount("root", "root", "root@example.invalid", "الإدارة العامة", UserRole.SUPER_ADMIN, null, true, true, "", "", 1L)
    val owner = root.id to root.authVersion
    val a = Employee("a", "101", "رقيب", "أحمد علي سالم محمد", "s1", "الأول", "2026-01-01")
    val b = a.copy(id="b", employeeCode="102", version=3)
    val unassigned = a.copy(id="c", employeeCode="103", shiftId="u")
    val shifts = listOf(Shift("s1","الأول"), Shift("u","غير محدد",true))
    val data = shifts to listOf(a,b,unassigned)
    val vm = PersonnelViewModel()
    var count = 0
    fun test(name: String, block: () -> Unit) { block(); count++; println("PASS $name") }
    fun load() { vm.openView(root); check(vm.finishLoad(vm.beginLoad()!!, Result.success(data))) }
    fun selection(rejoin: Boolean): Selection { val t=vm.beginSelectionLoad(owner)!!; check(vm.finishSelectionLoad(t,listOf(a,b),rejoin)); return vm.state.value.selection!! }
    test("initial load") { load(); check(vm.state.value.employees == data.second && !vm.state.value.loading) }
    test("stale search and duplicate responses ignored") { val first=vm.beginLoad()!!; check(vm.search("102")); val next=vm.beginLoad()!!; check(next.query=="102"); check(!vm.finishLoad(first,Result.success(data))); check(vm.finishLoad(next,Result.success(shifts to listOf(b)))); check(!vm.finishLoad(next,Result.success(data))); check(vm.state.value.employees==listOf(b)) }
    test("load failure clears previous rows and shifts") { check(vm.finishLoad(vm.beginLoad()!!,Result.failure(Exception()))); check(vm.state.value.employees.isEmpty() && vm.state.value.shifts.isEmpty() && !vm.state.value.loading); load() }
    test("add excludes default unassigned shift") { check(vm.openEditor(null,owner)); check(vm.state.value.editor!!.options==listOf(shifts.first())); vm.closeEditor() }
    test("edit retains current unassigned shift and optimistic version") { check(!vm.openEditor(b.copy(version=1),owner)); check(vm.openEditor(unassigned,owner)); check(vm.state.value.editor!!.options==shifts); vm.closeEditor() }
    test("editor review locks search and mutations until confirmation") { check(vm.openEditor(b,owner)); val e=vm.state.value.editor!!; val t=vm.beginEditorReview(e,owner)!!; check(!vm.search("x")); check(vm.beginLoad()==null && vm.beginEditorReview(e,owner)==null); vm.closeEditor(); check(vm.state.value.editor===e); check(!vm.beginCommit(t,owner)); check(vm.acceptEditorReview(t,e)); check(!vm.beginCommit(t,"root" to 2L)); check(vm.beginCommit(t,owner)); check(!vm.beginCommit(t,owner)); vm.cancelOperation(t); check(vm.state.value.mutationBusy); check(vm.finishCommit(t)); check(!vm.finishCommit(t)) }
    test("cancelled duplicate review cannot replay") { check(vm.openEditor(a,owner)); val e=vm.state.value.editor!!; val t=vm.beginEditorReview(e,owner)!!; check(vm.acceptEditorReview(t,e)); vm.cancelOperation(t); check(!vm.beginCommit(t,owner)); check(!vm.state.value.mutationBusy) }
    test("failed duplicate check keeps editor available") { check(vm.openEditor(a,owner)); val e=vm.state.value.editor!!; val t=vm.beginEditorReview(e,owner)!!; vm.cancelOperation(t); check(vm.state.value.editor===e); vm.closeEditor() }
    test("selection requests cannot overlap and old result is ignored") { val t=vm.beginSelectionLoad(owner)!!; check(vm.beginSelectionLoad(owner)==null); vm.cancelOperation(t); val t2=vm.beginSelectionLoad(owner)!!; check(!vm.finishSelectionLoad(t,listOf(a),false)); check(vm.finishSelectionLoad(t2,listOf(b),true)); check(vm.state.value.selection!!.people==listOf(b)); vm.closeSelection() }
    test("rejoin single only and membership versions checked") { val s=selection(true); check(vm.beginMembership(s,listOf(a,b),owner)==null); check(vm.beginMembership(s,listOf(b.copy(version=1)),owner)==null); val t=vm.beginMembership(s,listOf(b),owner)!!; check(vm.beginCommit(t,owner)); check(vm.finishCommit(t)) }
    test("group removal rejects duplicate and foreign selections") { val s=selection(false); check(vm.beginMembership(s,listOf(a,a),owner)==null); check(vm.beginMembership(s,listOf(unassigned),owner)==null); val t=vm.beginMembership(s,listOf(a,b),owner)!!; check(vm.state.value.selection==null); vm.cancelOperation(t); check(!vm.beginCommit(t,owner)) }
    test("session changes invalidate previous loads and commits") { val old=vm.beginLoad()!!; vm.openView(root.copy(authVersion=2)); check(!vm.finishLoad(old,Result.success(data))); load(); val s=selection(false); val t=vm.beginMembership(s,listOf(a),owner)!!; vm.clearView(); check(vm.state.value.employees.isEmpty()); check(!vm.beginCommit(t,owner)); load(); check(!vm.beginCommit(t,owner)); check(!vm.finishCommit(t)) }
    test("inactive and mismatched owners blocked") { check(!vm.openEditor(null,"other" to 1L)); check(vm.beginSelectionLoad(null)==null); vm.openView(root.copy(isActive=false)); check(vm.beginLoad()==null && vm.beginSelectionLoad(owner)==null) }
    println("$count personnel ViewModel scenarios passed")
}
