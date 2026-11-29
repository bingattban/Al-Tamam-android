import com.altamam.app.model.*
import com.altamam.app.ui.state.*
import java.time.YearMonth
import java.util.ArrayDeque
import java.util.concurrent.FutureTask

private class MonthlyHarness {
    var user: UserAccount? = UserAccount("a", "admin", "admin@example.invalid", "Admin", UserRole.ADMIN, null, true, false, "", "", 1)
    val store = TabStateStore()
    val delayed = ArrayDeque<Runnable>()
    val jobs = ArrayDeque<FutureTask<Unit>>()
    val callbacks = ArrayDeque<Runnable>()
    var count = 101
    var reads = 0
    var fail: Throwable? = null
    var lastQuery: Triple<YearMonth, String?, String>? = null
    val shift = Shift("s", "الأول")
    val owner get() = user?.let { it.sessionOwnerId to it.authVersion }
    val model = MonthlyRosterViewModel(
        { owner }, { user ?: throw DomainException("No session") }, store,
        { listOf(shift) }, { m, s, q, requested, size ->
            reads++; lastQuery = Triple(m, s, q); fail?.let { throw it }
            val page = requested.coerceIn(0, (count - 1).coerceAtLeast(0) / size)
            val rows = (1..count).drop(page * size).take(size).map { MonthlyEmployeeRow("e$it", "$it", "Rank", "Name $it", "s", "الأول", "2026-01-01", null, emptyMap(), emptyMap()) }
            MonthlyRosterPage(page, count, rows)
        }, { r -> FutureTask<Unit>({r.run(); Unit}).also { jobs.add(it) } }, { callbacks.add(it) },
        { r, ms -> check(ms == 180L); delayed.add(r) }, { delayed.remove(it) }
    )
    val state get() = model.state.value
    fun start() { delayed.removeFirst().run() }
    fun work() { jobs.removeFirst().run() }
    fun deliver() { callbacks.removeFirst().run() }
    fun complete() { start(); work(); deliver() }
    fun load() { model.refresh(); complete() }
    fun turn(delta: Int) { model.changePage(delta); if (delayed.isNotEmpty()) complete() }
}
fun main() {
    var passed = 0
    fun test(name: String, body: () -> Unit) { body(); println("PASS $name"); passed++ }
    test("fresh load and page bounds") { val h=MonthlyHarness(); h.load(); check(h.state.loaded && h.state.rows.size==50 && h.state.totalCount==101); h.turn(1); check(h.state.filters.page==1); h.turn(1); h.turn(1); check(h.state.filters.page==2); repeat(4){ h.turn(-1) }; check(h.state.filters.page==0); check(MONTHLY_PAGE_SIZE==50) }
    test("debounce only submits last filter") { val h=MonthlyHarness(); h.model.changeSearch("a"); h.model.changeSearch("ab"); h.model.changeSearch("abc"); check(h.delayed.size==1); h.complete(); check(h.reads==1 && h.lastQuery!!.third=="abc") }
    test("month shift search and page reset") { val h=MonthlyHarness(); h.load(); val month=h.state.filters.selectedMonth; h.turn(1); h.model.changeMonth(-1); check(h.state.filters.page==0 && !h.state.loaded); h.complete(); h.model.changeShift("s"); h.complete(); h.model.changeSearch("23"); h.complete(); check(h.lastQuery==Triple(month.minusMonths(1),"s","23")) }
    test("persist filters and clamp page after shrink") { val h=MonthlyHarness(); h.load(); h.turn(2); h.model.clearView(); h.model.bindView(); check(h.state.filters.page==2); h.count=51; h.model.refresh(false); h.complete(); check(h.state.filters.page==1 && h.state.loaded) }
    test("empty roster page zero") { val h=MonthlyHarness(); h.count=0; h.load(); h.turn(1); check(h.state.loaded && h.state.rows.isEmpty() && h.state.filters.page==0) }
    test("stale delivered results ignored") { val h=MonthlyHarness(); h.model.refresh(); h.start(); h.work(); h.model.changeSearch("new"); h.deliver(); check(!h.state.loaded && h.state.rows.isEmpty()); h.complete(); check(h.state.loaded && h.lastQuery!!.third=="new") }
    test("pending work cancelled on view destruction") { val h=MonthlyHarness(); h.model.refresh(); h.start(); h.model.clearView(); h.work(); check(h.reads==0 && h.callbacks.isEmpty() && !h.state.loaded) }
    test("queued delivery discarded on view destruction") { val h=MonthlyHarness(); h.model.refresh(); h.start(); h.work(); h.model.clearView(); h.deliver(); check(h.state.rows.isEmpty() && !h.state.loaded) }
    test("queued debounce cancelled on view destruction") { val h=MonthlyHarness(); h.model.refresh(); h.model.clearView(); check(h.delayed.isEmpty() && h.jobs.isEmpty()) }
    test("owner change before read") { val h=MonthlyHarness(); h.model.refresh(); h.user=h.user!!.copy(id="b"); h.complete(); check(h.reads==0 && !h.state.loaded && h.state.failure!=null) }
    test("auth revision change before delivery") { val h=MonthlyHarness(); h.model.refresh(); h.start(); h.work(); h.user=h.user!!.copy(authVersion=2); h.deliver(); check(!h.state.loaded && h.state.rows.isEmpty()) }
    test("owner filters isolated") { val h=MonthlyHarness(); h.model.changeSearch("private"); h.complete(); h.turn(1); h.user=h.user!!.copy(id="b"); h.model.refresh(false); check(h.state.filters.searchQuery.isEmpty() && h.state.filters.page==0 && h.state.rows.isEmpty()); h.complete(); check(h.state.loadedOwner==h.owner) }
    test("export captures full filtered roster not visible page") { val h=MonthlyHarness(); h.model.changeShift("s"); h.complete(); h.turn(1); val snap=h.model.exportSnapshot()!!; check(snap.shiftId=="s" && snap.searchQuery.isEmpty() && h.state.rows.size==50 && h.state.totalCount==101 && snap.shiftLabel.startsWith("الأول") && snap.userId=="a"); h.model.changeMonth(-1); check(h.model.exportSnapshot()==null); h.complete(); check(snap.month!=h.model.exportSnapshot()!!.month) }
    test("export and profile reject changed session") { val h=MonthlyHarness(); h.load(); check(h.model.canOpenProfile("e1") && !h.model.canOpenProfile("missing")); h.user=h.user!!.copy(authVersion=2); check(!h.model.canOpenProfile("e1")); check(runCatching { h.model.exportSnapshot() }.isFailure) }
    test("logout and retry safe error") { val h=MonthlyHarness(); h.user=null; h.model.refresh(); check(h.state.failure!=null && h.delayed.isEmpty()); h.user=UserAccount("a", "admin", "admin@example.invalid", "Admin", UserRole.ADMIN, null, true, false, "", "", 1); h.fail=IllegalStateException("private SQL"); h.load(); check(h.state.failure=="تعذر تحميل التمام الشهري"); h.fail=null; h.load(); check(h.state.loaded && h.state.failure==null) }
    test("page loads only requested records and rejects stale profile") { val h=MonthlyHarness(); h.load(); h.turn(1); check(h.reads==2 && h.state.rows.first().employeeId=="e51" && !h.model.canOpenProfile("e1")); h.turn(1); check(h.state.rows.single().employeeId=="e101") }
    test("stale page result ignored after search") { val h=MonthlyHarness(); h.load(); h.model.changePage(1); h.start(); h.work(); h.model.changeSearch("new"); h.deliver(); check(!h.state.loaded); h.complete(); check(h.state.filters.page==0 && h.state.rows.first().employeeId=="e1") }
    test("same account relogin rejects old roster and export") { val h=MonthlyHarness(); h.user=h.user!!.copy(sessionId="first"); h.load(); check(h.model.exportSnapshot()!!.userId=="first"); h.user=h.user!!.copy(sessionId="second"); check(!h.model.canOpenProfile("e1")); check(runCatching { h.model.exportSnapshot() }.isFailure) }
    test("same account relogin rejects queued page delivery") { val h=MonthlyHarness(); h.user=h.user!!.copy(sessionId="first"); h.model.refresh(); h.start(); h.work(); h.user=h.user!!.copy(sessionId="second"); h.deliver(); check(!h.state.loaded && h.state.rows.isEmpty()) }
    test("background stop preserves filters but drops stale results on resume") { val h=MonthlyHarness(); h.model.changeSearch("saved"); h.complete(); h.turn(1); h.model.refresh(false); h.start(); h.work(); h.model.clearView(); check(h.state.rows.isEmpty()); h.model.refresh(false); h.deliver(); check(!h.state.loaded); h.complete(); check(h.state.loaded && h.state.filters.page==1 && h.state.filters.searchQuery=="saved") }
    println("$passed MonthlyRosterViewModel scenarios passed")
}
