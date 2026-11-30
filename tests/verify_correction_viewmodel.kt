import com.altamam.app.model.*
import com.altamam.app.ui.state.*
import java.time.LocalDate

fun main() {
    val root = UserAccount("root", "root", "root@example.invalid", "الإدارة العامة", UserRole.SUPER_ADMIN, null, true, true, "", "", 1L)
    val admin = root.copy(id="admin", role=UserRole.ADMIN, isProtectedRoot=false)
    val supervisor = admin.copy(id="supervisor", role=UserRole.SUPERVISOR)
    val a = Employee("a", "101", "رقيب", "أحمد علي سالم محمد", "s1", "الأول", "2026-01-01")
    val b = a.copy(id="b", employeeCode="102")
    val present = AttendanceStatus("present","present","موجود","م","#000000")
    val leave = present.copy(id="leave", name="إجازة", symbol="ج")
    val permission = present.copy(id="permit", name="إذن", symbol="ن")
    val data = listOf(a,b) to listOf(present,leave,permission,present.copy(id="pending",isSmartPending=true),present.copy(id="archived",isArchived=true))
    val vm = CorrectionViewModel { LocalDate.parse("2026-11-26") }
    val owner = root.id to root.authVersion
    val impact = CorrectionImpactPreview(2,3,1,"2026-11-23","2026-11-25","2026-11-26","sig")
    val record = DailyAttendance("id","a","2026-11-24","present","manual",null,null,null,null,null,"admin","")
    var count=0
    fun test(name:String, action:()->Unit) { action(); count++; println("PASS $name") }
    fun load(user:UserAccount=root) { vm.openView(user); check(vm.finishLoad(vm.beginLoad()!!,Result.success(data))) }
    test("official default dates and filtered options") { load(); check(vm.state.value.startDateStr=="2026-11-24" && vm.state.value.endDateStr=="2026-11-26"); check(vm.state.value.statuses==listOf(present,leave,permission)) }
    test("stale and duplicate options ignored") { val old=vm.beginLoad()!!; val current=vm.beginLoad()!!; check(!vm.finishLoad(old,Result.success(data))); check(vm.finishLoad(current,Result.success(data))); vm.selectEmployee(1); check(!vm.finishLoad(current,Result.success(data))); check(vm.state.value.selectedEmployeeIndex==1) }
    test("load failure exposes safe error and can retry") { check(!vm.finishLoad(vm.beginLoad()!!,Result.failure(IllegalStateException("private SQL")))); check(vm.state.value.existingRecords=="تعذر تحميل الخيارات"); check(vm.beginPreview(owner)==null); check(vm.finishLoad(vm.beginLoad()!!,Result.success(data))) }
    test("range tokens reject stale and duplicate responses") { val first=vm.beginRange()!!; check(vm.selectEmployee(1)); val second=vm.beginRange()!!; check(second.employeeId=="b"); check(!vm.finishRange(first,Result.success(listOf(record to present)))); check(vm.finishRange(second,Result.success(emptyList()))); check(!vm.finishRange(second,Result.failure(Exception()))); check(vm.state.value.existingRecords.contains("لا توجد")) }
    test("range display uses actual saved status and actor") { load(); val r=vm.beginRange()!!; check(vm.finishRange(r,Result.success(listOf(record to present)))); check(vm.state.value.existingRecords=="• 2026-11-24: موجود (م) — admin") }
    test("changing dates immediately invalidates previous range") { val r=vm.beginRange()!!; check(vm.startDate("2026-10-01")); check(!vm.finishRange(r,Result.success(emptyList()))); check(vm.beginRange()!!.start=="2026-10-01") }
    test("exceptional mode reserved for protected root") { for(u in listOf(admin,supervisor,root.copy(isProtectedRoot=false))) { load(u); vm.exceptional(true); check(!vm.state.value.canExceptional && !vm.state.value.exceptionalMode) }; load(); vm.exceptional(true); check(vm.state.value.exceptionalMode) }
    test("leave and permission remain selectable without grant in UI") { load(); for(i in 1..2) { vm.selectStatus(i); val r=vm.beginPreview(owner)!!; check(r.statusId==data.second[i].id); vm.cancelPreview(r) } }
    test("request captures single employee and immutable form") { load(); vm.selectEmployee(1); vm.selectStatus(1); vm.reason("سبب"); vm.exceptional(true); val r=vm.beginPreview(owner)!!; check(r.employeeId=="b" && r.statusId=="leave" && r.reason=="سبب" && r.exceptional); check(!vm.selectEmployee(0)); vm.reason("changed"); vm.exceptional(false); check(vm.state.value.reason=="سبب" && vm.state.value.exceptionalMode); check(vm.beginPreview(owner)==null && vm.beginLoad()==null); vm.cancelPreview(r) }
    test("preview details preserve counts and protected cutoff") { load(); vm.exceptional(true); vm.reason("سبب موثق"); vm.startDate("2026-10-01"); vm.endDate("2026-10-02"); val r=vm.beginPreview(owner)!!; val details=vm.acceptPreview(r,impact)!!; check(details.contains("مغلق نهائياً") && details.contains("سبب موثق") && details.contains("الأيام المحددة: 2") && details.contains("2026-11-26")); check(vm.acceptPreview(r,impact)==null); vm.cancelPreview(r) }
    test("commit requires accepted signature and bound owner") { load(); check(vm.beginPreview("other" to 1L)==null); val r=vm.beginPreview(owner)!!; check(!vm.beginCommit(r,"sig",owner)); check(vm.acceptPreview(r,impact.copy(signature=""))==null); check(vm.acceptPreview(r,impact)!=null); check(!vm.beginCommit(r.copy(),"sig",owner)); check(!vm.beginCommit(r,"wrong",owner)); check(!vm.beginCommit(r,"sig",root.id to 2L)); check(vm.beginCommit(r,"sig",owner)); check(!vm.beginCommit(r,"sig",owner)); vm.cancelPreview(r); check(vm.state.value.approvalBusy); check(vm.finishCommit(r)); check(!vm.finishCommit(r)); check(!vm.state.value.busy) }
    test("cancel releases form and old request cannot be replayed") { val r=vm.beginPreview(owner)!!; vm.cancelPreview(r); val next=vm.beginPreview(owner)!!; check(vm.acceptPreview(r,impact)==null); check(vm.acceptPreview(next,impact)!=null); vm.cancelPreview(next); check(!vm.state.value.busy) }
    test("closing and switching session clear old data and pending callbacks") { val range=vm.beginRange()!!; val r=vm.beginPreview(owner)!!; vm.clearView(); check(vm.state.value.employees.isEmpty()); check(!vm.finishRange(range,Result.success(listOf(record to present)))); load(admin); check(vm.acceptPreview(r,impact)==null); check(!vm.beginCommit(r,"sig",owner)); check(!vm.state.value.canExceptional) }
    test("invalid selection and inactive account blocked") { load(); check(!vm.selectEmployee(99)); vm.selectStatus(99); check(vm.state.value.statusIndex==0); vm.openView(root.copy(isActive=false)); check(vm.beginLoad()==null && vm.beginPreview(owner)==null) }
    println("$count correction ViewModel scenarios passed")
}
