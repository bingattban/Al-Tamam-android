import com.altamam.app.model.*
import com.altamam.app.ui.state.*
fun main() {
    val user = UserAccount("root", "root", "root@example.invalid", "الإدارة العامة", UserRole.SUPER_ADMIN, null, true, true, "", "", 1L)
    val owner = user.id to user.authVersion
    val custom = AttendanceStatus("c", "custom", "مهمة", "هـ", "#6A1B9A")
    val system = custom.copy(id="system", isSystem=true)
    val pending = custom.copy(id="pending", isSmartPending=true)
    val archived = custom.copy(id="archived", isArchived=true)
    val shift = Shift("s", "الأول")
    val unassigned = Shift("u", "غير محدد", true, 2)
    val data = listOf(custom,system,pending,archived) to listOf(shift,unassigned)
    val vm = CatalogViewModel()
    var count = 0
    fun test(name: String, block: () -> Unit) { block(); count++; println("PASS $name") }
    fun load() { vm.openView(user); check(vm.finishLoad(vm.beginLoad()!!,Result.success(data))) }
    test("loads both catalogs") { load(); check(vm.state.value.statuses == data.first && vm.state.value.shifts == data.second && !vm.state.value.loading) }
    test("stale and repeated load results ignored") { val a=vm.beginLoad()!!; val b=vm.beginLoad()!!; check(!vm.finishLoad(a,Result.success(data))); check(vm.finishLoad(b,Result.success(data))); check(!vm.finishLoad(b,Result.success(data))) }
    test("failed load clears previous catalogs") { check(vm.finishLoad(vm.beginLoad()!!,Result.failure(Exception()))); check(vm.state.value.statuses.isEmpty() && vm.state.value.shifts.isEmpty() && !vm.state.value.loading); load() }
    test("core smart and archived status cannot be edited or archived") { for(st in listOf(system,pending,archived)) { check(!vm.openStatus(st,owner)); check(vm.beginArchive(st,owner)==null) } }
    test("stale or unknown catalog records rejected") { check(!vm.openStatus(custom.copy(name="old"),owner)); check(vm.beginArchive(custom.copy(id="unknown"),owner)==null); check(!vm.openShift(shift.copy(name="old"),owner)) }
    test("default shift cannot be renamed; new shift allowed") { check(!vm.openShift(unassigned,owner)); check(vm.openShift(null,owner)); vm.closeShift() }
    test("dialogs mutually exclusive and stale handles rejected") { check(vm.openStatus(null,owner)); val old=vm.state.value.statusEdit!!; check(!vm.openShift(shift,owner)); check(vm.beginLoad()==null); vm.closeStatus(); check(vm.openStatus(custom,owner)); check(vm.beginStatusSave(old,owner)==null); vm.closeStatus() }
    test("status save locks operation and keeps editor after failure") { check(vm.openStatus(custom,owner)); val e=vm.state.value.statusEdit!!; val op=vm.beginStatusSave(e,owner)!!; check(vm.beginStatusSave(e,owner)==null); check(vm.beginArchive(custom,owner)==null); vm.closeStatus(); check(vm.state.value.statusEdit===e); check(vm.finishMutation(op,false)); check(!vm.finishMutation(op,true)); check(vm.state.value.statusEdit===e && !vm.state.value.busy); vm.closeStatus() }
    test("successful status save closes editor and blocks actions until reload") { check(vm.openStatus(null,owner)); val t=vm.beginStatusSave(vm.state.value.statusEdit!!,owner)!!; check(vm.finishMutation(t,true)); check(vm.state.value.statusEdit==null && vm.state.value.loading); check(!vm.openShift(shift,owner)); check(vm.finishLoad(vm.beginLoad()!!,Result.success(data))) }
    test("shift rename locks save and retains old snapshot") { check(vm.openShift(shift,owner)); val e=vm.state.value.shiftEdit!!; check(e.existing==shift); val t=vm.beginShiftSave(e,owner)!!; check(vm.beginShiftSave(e,owner)==null); vm.closeShift(); check(vm.state.value.shiftEdit===e); check(vm.finishMutation(t,true)); check(vm.state.value.shiftEdit==null); check(vm.finishLoad(vm.beginLoad()!!,Result.success(data))) }
    test("archive serialized and refresh required") { val t=vm.beginArchive(custom,owner)!!; check(vm.beginArchive(custom,owner)==null && vm.beginHistory(custom,owner)==null); check(vm.finishMutation(t,true)); check(vm.state.value.loading); check(vm.finishLoad(vm.beginLoad()!!,Result.success(data))) }
    test("archived history still available and wrong completion rejected") { val t=vm.beginHistory(archived,owner)!!; check(!vm.finishMutation(t,true)); val h=StatusHistoryRecord("h",archived.id,"2026-01-01","قديم","ق","#123456", ""); check(vm.finishHistory(t,archived,Result.success(listOf(h)))); check(vm.state.value.historyText!!.second.contains("2026-01-01: قديم (ق) — #123456")); check(!vm.openStatus(null,owner)); vm.closeHistory() }
    test("history empty and failure paths") { val a=vm.beginHistory(custom,owner)!!; check(vm.finishHistory(a,custom,Result.success(emptyList()))); check(vm.state.value.historyText!!.second=="لا توجد تعديلات مسجلة بعد."); vm.closeHistory(); val b=vm.beginHistory(custom,owner)!!; check(vm.finishHistory(b,custom,Result.failure(Exception()))); check(vm.state.value.historyText==null && !vm.state.value.busy) }
    test("wrong session and destroyed view invalidate operations") { check(!vm.openStatus(null,"other" to 1L)); val t=vm.beginArchive(custom,owner)!!; vm.openView(user.copy(authVersion=2)); check(!vm.finishMutation(t,true)); val old=vm.beginLoad()!!; vm.clearView(); check(!vm.finishLoad(old,Result.success(data))); check(vm.state.value.statuses.isEmpty()); vm.openView(user.copy(isActive=false)); check(vm.beginLoad()==null) }
    println("$count catalog ViewModel scenarios passed")
}
