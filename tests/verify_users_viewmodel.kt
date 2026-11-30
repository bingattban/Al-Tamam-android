import com.altamam.app.model.*
import com.altamam.app.ui.state.*

fun main() {
    val root = UserAccount("root", "root", "root@example.invalid", "الإدارة العامة", UserRole.SUPER_ADMIN, null, true, true, "", "", 1L)
    val admin = root.copy(id="admin", username="admin", role=UserRole.ADMIN, isProtectedRoot=false)
    val supervisor = admin.copy(id="supervisor", username="supervisor", role=UserRole.SUPERVISOR, linkedEmployeeId="p")
    val otherRoot = root.copy(id="other-root", isProtectedRoot=false)
    val protected = supervisor.copy(id="protected", isProtectedRoot=true)
    val person = Employee("p", "001", "رقيب", "أحمد محمد علي سالم", "s", joinedDate="2026-01-01")
    val people = mapOf(person.id to person)
    val data = listOf(root,admin,supervisor,otherRoot,protected) to people
    val vm = UsersViewModel()
    val rootOwner = root.id to root.authVersion
    val adminOwner = admin.id to admin.authVersion
    var count = 0
    fun test(name: String, block: () -> Unit) { block(); count++; println("PASS $name") }
    fun load(actor: UserAccount = root) { vm.openView(actor); check(vm.finishLoad(vm.beginLoad()!!,Result.success(data))) }
    fun open(target: UserAccount? = null, reset: Boolean = false, owner: Pair<String,Long> = rootOwner): UserEditor {
        val request=vm.beginEditor(target,reset,owner)!!
        check(vm.finishEditor(request,Result.success(if(reset) emptyList() else listOf(person))))
        return vm.state.value.editor!!
    }
    test("load accounts and linked employees") { load(); check(vm.state.value.users==data.first && vm.state.value.activeEmps==people && !vm.state.value.loading) }
    test("stale and duplicate loads rejected") { val a=vm.beginLoad()!!; val b=vm.beginLoad()!!; check(!vm.finishLoad(a,Result.success(data))); check(vm.finishLoad(b,Result.success(data))); check(!vm.finishLoad(b,Result.success(data))) }
    test("load failure clears sensitive account list and employee map") { check(vm.finishLoad(vm.beginLoad()!!,Result.failure(Exception()))); check(vm.state.value.users.isEmpty() && vm.state.value.activeEmps.isEmpty()); load() }
    test("only active admin roles can open") { for(a in listOf(supervisor,root.copy(isActive=false))) { vm.openView(a); check(vm.beginLoad()==null); check(vm.beginEditor(null,false,a.id to a.authVersion)==null) }; load() }
    test("root can manage admin and supervisor but not protected accounts") { check(vm.canManage(admin)&&vm.canManage(supervisor)); for(u in listOf(root,otherRoot,protected)) { check(!vm.canManage(u)); check(vm.beginEditor(u,false,rootOwner)==null); check(vm.beginEditor(u,true,rootOwner)==null); check(vm.beginToggle(u,rootOwner)==null); check(vm.beginDeleteConfirmation(u,rootOwner)==null) } }
    test("admin can manage supervisors only and create admin") { load(admin); check(!vm.canManage(admin)&&vm.canManage(supervisor)); check(vm.beginEditor(admin,false,adminOwner)==null); check(vm.beginToggle(root,adminOwner)==null); val e=open(owner=adminOwner); check(vm.beginSave(e,UserRole.SUPER_ADMIN,adminOwner)==null); val t=vm.beginSave(e,UserRole.ADMIN,adminOwner)!!; check(vm.finishMutation(t,true)); load() }
    test("unknown or changed account snapshot rejected") { val stale=supervisor.copy(authVersion=2); check(vm.beginEditor(stale,false,rootOwner)==null); check(vm.beginToggle(stale,rootOwner)==null); check(vm.beginDeleteConfirmation(stale,rootOwner)==null) }
    test("editor loading serialized and stale response rejected") { val r=vm.beginEditor(supervisor,false,rootOwner)!!; check(vm.beginEditor(null,false,rootOwner)==null && vm.beginLoad()==null); check(vm.finishEditor(r,Result.failure(Exception()))); check(!vm.state.value.busy && vm.state.value.editor==null); check(!vm.finishEditor(r,Result.success(listOf(person)))) }
    test("password reset requires target and has no employee list") { check(vm.beginEditor(null,true,rootOwner)==null); val e=open(supervisor,true); check(e.reset && e.people.isEmpty() && e.target==supervisor); vm.closeEditor(e) }
    test("existing account role cannot change through save") { val e=open(supervisor); check(vm.beginSave(e,UserRole.ADMIN,rootOwner)==null); vm.closeEditor(e) }
    test("save token prevents duplicates and retains dialog on failure") { val e=open(supervisor); val t=vm.beginSave(e,UserRole.SUPERVISOR,rootOwner)!!; check(vm.beginSave(e,UserRole.SUPERVISOR,rootOwner)==null); check(vm.beginToggle(supervisor,rootOwner)==null); vm.closeEditor(e); check(vm.state.value.editor===e); check(vm.finishMutation(t,false)); check(!vm.finishMutation(t,true)); check(vm.state.value.editor===e && !vm.state.value.busy); vm.closeEditor(e) }
    test("save success requires reload and invalidates editor") { val e=open(); val t=vm.beginSave(e,UserRole.SUPERVISOR,rootOwner)!!; check(vm.finishMutation(t,true)); check(vm.state.value.editor==null && vm.state.value.loading); check(vm.beginEditor(null,false,rootOwner)==null); check(vm.finishLoad(vm.beginLoad()!!,Result.success(data))); check(vm.beginSave(e,UserRole.SUPERVISOR,rootOwner)==null) }
    test("delete confirmation blocks other actions and cancellation is exact") { val d=vm.beginDeleteConfirmation(supervisor,rootOwner)!!; check(vm.beginToggle(supervisor,rootOwner)==null && vm.beginLoad()==null); vm.cancelDeletion(d); check(vm.beginDelete(d,rootOwner)==null); val n=vm.beginDeleteConfirmation(supervisor,rootOwner)!!; vm.cancelDeletion(d); check(vm.state.value.deletion===n); val t=vm.beginDelete(n,rootOwner)!!; check(vm.beginDelete(n,rootOwner)==null); check(vm.finishMutation(t,true)); load() }
    test("toggle completion only accepted once") { val t=vm.beginToggle(supervisor,rootOwner)!!; check(vm.beginToggle(supervisor,rootOwner)==null); check(vm.finishMutation(t,false)); check(!vm.finishMutation(t,true)); check(!vm.state.value.busy) }
    test("wrong owner and view destruction invalidate pending actions") { check(vm.beginEditor(null,false,adminOwner)==null); val d=vm.beginDeleteConfirmation(supervisor,rootOwner)!!; check(vm.beginDelete(d,adminOwner)==null); vm.cancelDeletion(d); val t=vm.beginToggle(supervisor,rootOwner)!!; load(admin); check(!vm.finishMutation(t,true)); val r=vm.beginEditor(supervisor,false,adminOwner)!!; vm.clearView(); check(!vm.finishEditor(r,Result.success(listOf(person)))); check(vm.state.value.users.isEmpty() && vm.state.value.editor==null && vm.beginLoad()==null) }
    println("$count users ViewModel scenarios passed")
}
