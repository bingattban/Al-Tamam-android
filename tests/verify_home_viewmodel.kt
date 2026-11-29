import com.altamam.app.model.*
import com.altamam.app.ui.state.*
import java.time.LocalDate
import java.util.ArrayDeque
import java.util.concurrent.FutureTask

private class Harness {
    var date = LocalDate.of(2026, 11, 26)
    var account: UserAccount? = UserAccount("a", "admin", "admin@example.invalid", "Admin", UserRole.ADMIN, null, true, false, "", "", 1)
    var ownerOverride: Pair<String, Long>? = null
    var fail: Throwable? = null
    var calls = 0
    val total = HomeSummaryCard("total", "Total", "", 2, "#FFFFFF", "#000000")
    val present = HomeSummaryCard("present-id", "Present", "م", 1, "#0000FF", "#FFFFFF")
    val employee = Employee("e", "1", "R", "Name", "s", joinedDate = "2026-11-01")
    val rows = listOf(HomeEmployeeRow(employee, AttendanceStatus("present-id", "present", "Present", "م", "#0000FF"), null, null), HomeEmployeeRow(employee.copy(id="e2"), null, null, null))
    val jobs = ArrayDeque<FutureTask<Unit>>()
    val callbacks = ArrayDeque<Runnable>()
    val model = HomeViewModel(
        today = { date }, sessionOwner = { ownerOverride ?: account?.let { it.sessionOwnerId to it.authVersion } },
        requireActiveSession = { account ?: throw DomainException("No session") },
        readHome = { _ -> calls++; fail?.let { throw it }; listOf(total, present) to rows },
        submitRead = { r -> FutureTask<Unit>({r.run(); Unit}).also { jobs.add(it) } },
        postMain = { callbacks.add(it) }
    )
    fun work() { jobs.removeFirst().run() }
    fun deliver() { callbacks.removeFirst().run() }
    fun load() { model.refresh(); work(); deliver() }
}

fun main() {
    var passed = 0
    fun test(name: String, body: () -> Unit) { body(); println("PASS $name"); passed++ }
    test("loading and authoritative snapshot") { val h=Harness(); h.model.refresh(); check(h.model.state.value == HomeUiState()); h.work(); check(h.model.state.value.snapshot == null); h.deliver(); check(h.model.state.value.snapshot?.rows == h.rows) }
    test("total includes missing rows") { val h=Harness(); h.load(); h.model.selectCard(h.model.state.value.snapshot!!, h.total); check(h.model.state.value.selectedList?.rows == h.rows); check(h.model.state.value.selectedList!!.showStatusCol) }
    test("status filter and dismiss") { val h=Harness(); h.load(); h.model.selectCard(h.model.state.value.snapshot!!, h.present); check(h.model.state.value.selectedList!!.rows == h.rows.take(1)); check(!h.model.state.value.selectedList!!.showStatusCol); h.model.dismissSelection(); check(h.model.state.value.selectedList == null) }
    test("refresh rejects stale callback") { val h=Harness(); h.model.refresh(); h.work(); h.model.refresh(); h.deliver(); check(h.model.state.value == HomeUiState()); h.work(); h.deliver(); check(h.model.state.value.snapshot != null) }
    test("refresh rejects stale card") { val h=Harness(); h.load(); val old=h.model.state.value.snapshot!!; h.load(); h.model.selectCard(old, h.total); check(h.model.state.value.selectedList == null) }
    test("view destruction clears data and invalidates queued delivery") { val h=Harness(); h.model.refresh(); h.work(); h.model.clearView(); h.deliver(); check(h.model.state.value == HomeUiState()) }
    test("cancel pending work before start") { val h=Harness(); h.model.refresh(); h.model.clearView(); h.work(); check(h.calls == 0); check(h.callbacks.isEmpty()) }
    test("owner changed before read") { val h=Harness(); h.model.refresh(); h.account=h.account!!.copy(id="other"); h.work(); h.deliver(); check(h.calls == 0); check(h.model.state.value.snapshot == null); check(h.model.state.value.error != null) }
    test("auth version changed before delivery") { val h=Harness(); h.model.refresh(); h.work(); h.account=h.account!!.copy(authVersion=2); h.deliver(); check(h.model.state.value.snapshot == null); check(h.model.state.value.error != null) }
    test("logout before delivery") { val h=Harness(); h.model.refresh(); h.work(); h.account=null; h.deliver(); check(h.model.state.value.snapshot == null); check(h.model.state.value.error != null) }
    test("midnight triggers fresh day") { val h=Harness(); h.model.refresh(); h.work(); h.date=h.date.plusDays(1); h.deliver(); check(h.model.state.value.snapshot == null); h.work(); h.deliver(); check(h.model.state.value.snapshot!!.date == h.date) }
    test("safe error message and retry") { val h=Harness(); h.fail=IllegalStateException("private database path"); h.load(); check(h.model.state.value.error == "تعذر تحميل بيانات الرئيسية"); h.fail=null; h.load(); check(h.model.state.value.error == null && h.model.state.value.snapshot != null) }
    test("same account relogin before queued read") { val h=Harness(); h.account=h.account!!.copy(sessionId="first"); h.model.refresh(); h.account=h.account!!.copy(sessionId="second"); h.work(); h.deliver(); check(h.calls==0 && h.model.state.value.snapshot==null) }
    test("same account relogin before delivery") { val h=Harness(); h.account=h.account!!.copy(sessionId="first"); h.model.refresh(); h.work(); h.account=h.account!!.copy(sessionId="second"); h.deliver(); check(h.model.state.value.snapshot==null) }
    test("background clear discards old data and resume reloads") { val h=Harness(); h.load(); h.model.refresh(); h.work(); h.model.clearView(); h.model.refresh(); h.deliver(); check(h.model.state.value.snapshot==null); h.work(); h.deliver(); check(h.model.state.value.snapshot?.rows==h.rows && h.calls==3) }
    println("$passed HomeViewModel scenarios passed")
}
