import com.altamam.app.model.*
import com.altamam.app.ui.state.*

fun main() {
    val root = UserAccount("root", "root", "root@example.invalid", "Root", UserRole.SUPER_ADMIN, null, true, true, "", "", 1L)
    val admin = root.copy(id="admin", role=UserRole.ADMIN, isProtectedRoot=false)
    val supervisor = admin.copy(id="supervisor", role=UserRole.SUPERVISOR)
    val owner = root.id to root.authVersion
    val other = admin.id to admin.authVersion
    val vm = BackupViewModel()
    var bytes = byteArrayOf(1,2,3)
    var count=0
    fun test(name:String, block:()->Unit) { vm.openView(root); bytes = byteArrayOf(1,2,3); block(); count++; println("PASS $name") }
    fun start(action:BackupAction=BackupAction.RESTORE, pass:String="secret123456"): BackupWork {
        val r=vm.begin(action,owner)!!; check(vm.acceptPass(r,pass,owner)); return vm.takeWork(r,owner)!!
    }
    fun preview(pass:String="secret123456"): BackupRequest {
        val work=start(pass=pass); check(vm.previewRestore(work,bytes,"verified",owner)); return work.request
    }
    test("supervisor and inactive blocked") { for(u in listOf(supervisor, root.copy(isActive=false))) { vm.openView(u); check(vm.begin(BackupAction.RESTORE,u.id to u.authVersion)==null) } }
    test("admin only verify and restore") { vm.openView(admin); for(a in BackupAction.entries.filterNot { it==BackupAction.RESTORE || it==BackupAction.VERIFY }) check(vm.begin(a,other)==null); for(a in listOf(BackupAction.VERIFY,BackupAction.RESTORE)) { val r=vm.begin(a,other)!!; vm.cancel(r) } }
    test("one request at a time") { val r=vm.begin(BackupAction.CREATE,owner)!!; check(vm.begin(BackupAction.RESTORE,owner)==null); vm.cancel(r); check(!vm.state.value.busy) }
    test("daily and safety index limits") { check(vm.begin(BackupAction.DAILY_EXPORT,owner,7)==null); check(vm.begin(BackupAction.SAFETY_EXPORT,owner,3)==null); for((a,i) in listOf(BackupAction.DAILY_EXPORT to 6, BackupAction.SAFETY_EXPORT to 2)) { val r=vm.begin(a,owner,i)!!; check(vm.takeWork(r,owner)!!.request.index==i); check(vm.finish(r,owner)) } }
    test("new passwords at least twelve") { for(a in listOf(BackupAction.CREATE,BackupAction.DAILY_CONFIGURE)) { val r=vm.begin(a,owner)!!; check(!vm.acceptPass(r,"12345678901",owner)); check(vm.acceptPass(r,"123456789012",owner)); check(vm.takeWork(r,owner)!!.pass.length==12); check(vm.takeWork(r,owner)==null); check(vm.finish(r,owner)) } }
    test("legacy verification password not blank") { val r=vm.begin(BackupAction.VERIFY,owner)!!; check(!vm.acceptPass(r,"",owner)); check(vm.acceptPass(r,"abc",owner)); check(vm.takeWork(r,owner)!!.pass=="abc"); check(vm.finish(r,owner)) }
    test("canceled picker does not reuse secret") { val r=vm.begin(BackupAction.CREATE,owner)!!; vm.acceptPass(r,"secret123456",owner); vm.cancel(r); check(vm.takeWork(r,owner)==null); val n=vm.begin(BackupAction.DAILY_EXPORT,owner)!!; check(vm.takeWork(n,owner)!!.pass.isEmpty()) }
    test("old picker cannot consume newer request") { val old=vm.begin(BackupAction.VERIFY,owner)!!; vm.cancel(old); val n=vm.begin(BackupAction.VERIFY,owner)!!; vm.acceptPass(n,"abc",owner); vm.cancel(old); check(vm.takeWork(old,owner)==null && vm.takeWork(n,owner)!=null) }
    test("owner mismatch blocked") { check(vm.begin(BackupAction.VERIFY,other)==null); val r=vm.begin(BackupAction.VERIFY,owner)!!; check(!vm.acceptPass(r,"abc",other)); check(vm.acceptPass(r,"abc",owner)); check(vm.takeWork(r,other)==null); check(vm.takeWork(r,owner)!=null); check(!vm.finish(r,other)) }
    test("restore preview only from restore action") { val w=start(BackupAction.VERIFY); check(!vm.previewRestore(w,bytes,"verified",owner)); check(vm.finish(w.request,owner)) }
    test("restore requires verified preview") { val w=start(); check(vm.beginRestore(w.request,owner,"استعادة",true,"")==null); check(vm.previewRestore(w,bytes,"verified",owner)); check(vm.state.value.summary=="verified") }
    test("restore phrase and password required") { val r=preview(); check(vm.beginRestore(r,owner,"wrong",true,"")==null); check(vm.beginRestore(r,owner,"استعادة",false,"")==null); check(vm.beginRestore(r,other,"استعادة",true,"")==null); check(vm.state.value.phase==BackupPhase.CONFIRM_RESTORE) }
    test("legacy restore requires new six character safety pass") { val r=preview("abc"); check(vm.state.value.needsSeparatePass); check(vm.beginRestore(r,owner,"استعادة",true,"12345")==null); val w=vm.beginRestore(r,owner,"استعادة",true,"123456")!!; check(w.backupPass=="abc" && w.safetyPass=="123456") }
    test("double restore and cancel blocked after commit starts") { val r=preview(); val w=vm.beginRestore(r,owner,"استعادة",true,"")!!; check(w.bytes.contentEquals(bytes)); vm.cancel(r); check(vm.state.value.restoring); check(vm.beginRestore(r,owner,"استعادة",true,"")==null && vm.begin(BackupAction.RESTORE,owner)==null); check(vm.finishRestore(r)); check(!vm.finishRestore(r) && !vm.state.value.busy) }
    test("session replacement ignores stale preview") { val w=start(); vm.openView(admin); check(!vm.previewRestore(w,bytes,"old",owner)); check(vm.state.value.summary.isEmpty() && !vm.state.value.canExportFullBackup) }
    test("clear view invalidates results and drops state") { val r=preview(); vm.clearView(); check(vm.state.value==BackupUiState()); check(vm.beginRestore(r,owner,"استعادة",true,"")==null); check(!vm.finishRestore(r)) }
    test("old completion does not finish another request") { val r=preview(); vm.beginRestore(r,owner,"استعادة",true,"")!!; vm.openView(root.copy(authVersion=2)); val n=vm.begin(BackupAction.VERIFY,root.id to 2L)!!; check(!vm.finishRestore(r) && vm.state.value.request===n) }
    test("daily status starts once and completes") { val r=vm.begin(BackupAction.DAILY_STATUS,owner)!!; check(vm.state.value.operationBusy && vm.takeWork(r,owner)==null); check(vm.begin(BackupAction.DAILY_STATUS,owner)==null); check(vm.finish(r,owner)) }
    test("cancel verified restore wipes owned buffer") { val r=preview(); vm.cancel(r); check(bytes.all { it == 0.toByte() }); check(!vm.state.value.busy) }
    test("closing verified restore wipes owned buffer") { preview(); vm.clearView(); check(bytes.all { it == 0.toByte() }) }
    test("replacing session wipes verified restore buffer") { preview(); vm.openView(admin); check(bytes.all { it == 0.toByte() }) }
    test("committed restore transfers buffer ownership") { val r=preview(); val w=vm.beginRestore(r,owner,"استعادة",true,"")!!; vm.clearView(); check(w.bytes.contentEquals(byteArrayOf(1,2,3))) }
    println("$count backup ViewModel scenarios passed")
}
