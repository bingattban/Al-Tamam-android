import com.altamam.app.model.*
import com.altamam.app.ui.state.*

fun main() {
    val owner = "admin" to 1L
    val present = AttendanceStatus("present", "present", "موجود", "م", "#000000")
    val leave = AttendanceStatus("leave", "leave", "إجازة", "ج", "#000000")
    val permit = AttendanceStatus("permit", "permit", "إذن", "ن", "#000000")
    val pending = present.copy(id="pending", isSmartPending=true)
    val archived = present.copy(id="archived", isArchived=true)
    val a = Employee("a", "101", "رقيب", "أحمد علي سالم محمد", "s1", "الأول", "2026-01-01")
    val b = a.copy(id="b", employeeCode="102", fullName="سالم علي محمد سعيد")
    val c = a.copy(id="c", employeeCode="103", shiftId="s2", shiftName="الثاني")
    val data = Triple(listOf(a,b,c), listOf(present,leave,permit,pending,archived), listOf(Shift("s1","الأول"),Shift("s2","الثاني"),Shift("empty","فارغ")))
    var date = "2026-11-26"
    val vm = DailyAttendanceViewModel({ date }, "leave", "permit")
    var count = 0
    fun test(name: String, block: () -> Unit) { block(); count++; println("PASS $name") }
    fun reload() { vm.openView(); vm.finishLoad(vm.beginLoad()!!, Result.success(data)) }
    fun preview(req: DailyApprovalRequest) = DailyApprovalPreview(emptyList(), emptyList(), "signature", data.first.filter { it.id in req.ids }, data.second.first { it.id == req.statusId })
    test("load generation rejects stale and duplicate") {
        val old = vm.beginLoad()!!; val current = vm.beginLoad()!!
        vm.finishLoad(old,Result.success(data)); check(vm.state.value.dataLoading)
        vm.finishLoad(current,Result.success(data)); check(!vm.state.value.dataLoading)
        vm.selectEmployee("a",true); vm.finishLoad(current,Result.success(data)); check(vm.state.value.selectedEmployeeIds == setOf("a"))
    }
    test("options exclude system pending and archived") { check(vm.state.value.selectableStatuses == listOf(present,leave,permit)) }
    test("load error and retry") {
        vm.finishLoad(vm.beginLoad()!!,Result.failure(IllegalStateException("error"))); check(vm.state.value.dataError != null); check(vm.beginPreview(owner)==null)
        vm.finishLoad(vm.beginLoad()!!,Result.success(data)); check(vm.state.value.dataError == null)
    }
    test("normalized search and hidden selections") {
        reload(); vm.selectEmployee("a",true); vm.search("١٠٢"); check(vm.state.value.filtered==listOf(b)); vm.selectFullShift("s1"); check(vm.state.value.selectedEmployeeIds==setOf("a","b")); vm.selectFullShift(null); check(vm.state.value.selectedEmployeeIds.isEmpty())
    }
    test("empty search reuses the immutable snapshot and field searches preserve order") {
        reload(); vm.search(""); check(vm.state.value.filtered === vm.state.value.allEmployees)
        vm.search("الثاني"); check(vm.state.value.filtered == listOf(c))
        vm.search("١٠"); check(vm.state.value.filtered == listOf(a,b,c))
        vm.search("سالم علي"); check(vm.state.value.filtered == listOf(b))
        vm.search("غير موجود"); check(vm.state.value.filtered.isEmpty())
        vm.search(""); check(vm.state.value.filtered == listOf(a,b,c))
    }
    test("invalid ids and indices rejected") { vm.selectEmployee("unknown",true); vm.selectStatus(99); check(vm.state.value.selectedEmployeeIds.isEmpty()); check(vm.state.value.selectedStatusIndex==0) }
    test("group membership unaffected by search") {
        reload(); vm.selectEmployee("c",true); vm.selectStatus(1); vm.selectScope("s1"); vm.search("103"); vm.selectEmployee("c",true); vm.selectFullShift("s2"); check(vm.state.value.selectedEmployeeIds.isEmpty()); val req=vm.beginPreview(owner)!!; check(req.ids==listOf("a","b") && req.scopeShiftId=="s1"); vm.cancelPreview(req)
    }
    test("scope only for leave, switching status resets scope") { vm.selectStatus(2); vm.selectScope("s1"); check(vm.state.value.selectedLeaveScopeShiftId==null) }
    test("individual dates captured with official today") { reload(); vm.selectEmployee("a",true); vm.startDate("2026-11-01"); vm.endDate("2026-11-02"); date="2026-11-27"; val r=vm.beginPreview(owner)!!; check(r.start==date && r.end==date); vm.cancelPreview(r) }
    test("permission dates and trimmed reason") { vm.selectStatus(2); vm.startDate("2026-11-27"); vm.endDate("2026-11-29"); vm.reason("  سبب  "); val r=vm.beginPreview(owner)!!; check(r.start=="2026-11-27" && r.end=="2026-11-29" && r.reason=="سبب" && r.scopeShiftId==null); vm.cancelPreview(r) }
    test("preview locks form and blocks duplicate") { val r=vm.beginPreview(owner)!!; vm.selectEmployee("b",true); vm.reason("changed"); check(vm.beginPreview(owner)==null && vm.beginLoad()==null); check(vm.state.value.reasonText=="  سبب  "); check(vm.state.value.selectedEmployeeIds==setOf("a")); vm.cancelPreview(r); check(!vm.state.value.approvalBusy) }
    test("conflicts and mismatched preview cannot confirm") { val r=vm.beginPreview(owner)!!; check(!vm.acceptPreview(r,preview(r).copy(conflicts=listOf("conflict")))); check(!vm.acceptPreview(r,preview(r).copy(members=listOf(b)))); check(!vm.acceptPreview(r,preview(r).copy(signature=""))); check(!vm.beginCommit(r,"signature",owner)); vm.cancelPreview(r) }
    test("signature, owner and request identity protect commit") { val r=vm.beginPreview(owner)!!; check(vm.acceptPreview(r,preview(r))); check(!vm.beginCommit(r.copy(),"signature",owner)); check(!vm.beginCommit(r,"wrong",owner)); check(!vm.beginCommit(r,"signature","other" to 1L)); check(vm.beginCommit(r,"signature",owner)); check(!vm.beginCommit(r,"signature",owner)); vm.cancelPreview(r); check(vm.state.value.approvalBusy); check(vm.finishCommit(r,true)); check(vm.state.value.selectedEmployeeIds.isEmpty()); check(!vm.finishCommit(r,true)) }
    test("failed commit retains selection") { vm.selectEmployee("a",true); val r=vm.beginPreview(owner)!!; check(vm.acceptPreview(r,preview(r))); check(vm.beginCommit(r,"signature",owner)); check(vm.finishCommit(r,false)); check(vm.state.value.selectedEmployeeIds==setOf("a")) }
    test("closed view rejects old callbacks and clears sensitive data") { val r=vm.beginPreview(owner)!!; vm.clearView(); check(vm.state.value.allEmployees.isEmpty()); check(!vm.acceptPreview(r,preview(r))); reload(); check(!vm.beginCommit(r,"signature",owner)); check(vm.state.value.selectedEmployeeIds.isEmpty()) }
    test("no selection and empty group blocked") { check(vm.beginPreview(owner)==null); vm.selectStatus(1); vm.selectScope("bad"); check(vm.beginPreview(owner)==null) }
    test("whole shift replaces previous selection even with no search results") {
        reload(); vm.selectEmployee("c",true); vm.search("غير موجود"); vm.selectFullShift("s1")
        check(vm.state.value.selectedEmployeeIds == setOf("a","b") && vm.state.value.selectedFullShiftId == "s1")
        val r = vm.beginPreview(owner)!!; check(r.ids == listOf("a","b") && r.fullShiftId == "s1" && r.scopeShiftId == null)
        vm.selectFullShift("s2"); check(vm.state.value.selectedFullShiftId == "s1"); vm.cancelPreview(r)
        vm.selectFullShift("s2"); check(vm.state.value.selectedEmployeeIds == setOf("c"))
    }
    test("invalid and empty shift cannot accidentally approve other members") {
        reload(); vm.selectFullShift("s1"); vm.selectFullShift("unknown"); check(vm.state.value.selectedEmployeeIds == setOf("a","b"))
        vm.selectFullShift("empty"); check(vm.beginPreview(owner) == null && vm.state.value.selectedEmployeeIds.isEmpty())
    }
    test("manual selection exits shift mode, clear resets marker") {
        reload(); vm.selectFullShift("s1"); vm.selectEmployee("a",false); check(vm.state.value.selectedFullShiftId == null && vm.state.value.selectedEmployeeIds == setOf("b"))
        vm.selectFullShift("s2"); vm.clearSelection(); check(vm.state.value.selectedFullShiftId == null && vm.state.value.selectedEmployeeIds.isEmpty())
    }
    test("all selectable statuses retain whole shift; group leave remains distinct") {
        reload(); vm.selectFullShift("s1"); for (i in 0..2) { vm.selectStatus(i); val r=vm.beginPreview(owner)!!; check(r.fullShiftId=="s1" && r.scopeShiftId==null && r.ids==listOf("a","b")); vm.cancelPreview(r) }
        vm.selectStatus(1); vm.selectScope("s2"); val r=vm.beginPreview(owner)!!; check(r.fullShiftId==null && r.scopeShiftId=="s2" && r.ids==listOf("c")); vm.cancelPreview(r)
    }
    test("successful commit clears shift; failed commit retains it") {
        reload(); vm.selectFullShift("s1"); var r=vm.beginPreview(owner)!!; check(vm.acceptPreview(r,preview(r))); check(vm.beginCommit(r,"signature",owner)); check(vm.finishCommit(r,false)); check(vm.state.value.selectedFullShiftId=="s1")
        r=vm.beginPreview(owner)!!; check(vm.acceptPreview(r,preview(r))); check(vm.beginCommit(r,"signature",owner)); check(vm.finishCommit(r,true)); check(vm.state.value.selectedFullShiftId==null && vm.state.value.selectedEmployeeIds.isEmpty())
    }
    println("$count daily attendance ViewModel scenarios passed")
}
