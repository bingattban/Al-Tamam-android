import com.altamam.app.model.*
import com.altamam.app.ui.state.*
import java.time.YearMonth

fun main() {
    val user = UserAccount("root", "root", "root@example.invalid", "الإدارة العامة", UserRole.SUPER_ADMIN, null, true, true, "", "", 1L)
    val owner = user.id to user.authVersion
    val a = Employee("a", "1", "rank", "a", "s", "first", "2026-01-01")
    val b = a.copy(id="b", employeeCode="2", fullName="b")
    val shift = Shift("s", "first")
    val row = MonthlyEmployeeRow(a.id,a.employeeCode,a.rank,a.fullName,a.shiftId,a.shiftName,a.joinedDate,null,emptyMap(),emptyMap())
    val rep = EmployeePeriodReport(a,"2026-01-01","2026-01-31",31,20,0,11,emptyList())
    val summary = AnalyticsSummary("2026-01-01","2026-01-31",20,10,3,4,2,1,emptyList(),emptyList(),11)
    val r = ReportsViewModel(); val c = CalendarAnalyticsViewModel()
    var count = 0
    fun test(name:String, block:()->Unit) { block(); count++; println("PASS $name") }
    fun loadReports() { r.openView(user); check(r.finishSelection(r.beginSelection("2026-01-01","2026-01-31")!!,Result.success(listOf(a,b)))) }
    fun loadCalendar() { c.openView(user); check(c.finishOptions(c.beginOptions()!!,Result.success(listOf(a,b) to listOf(shift)))) }
    test("report selection and select all") { loadReports(); r.select(a.id,true); r.select("unknown",true); check(r.state.value.selectedIds==setOf(a.id)); r.toggleAll(); check(r.state.value.selectedIds==setOf(a.id,b.id)); r.toggleAll(); check(r.state.value.selectedIds.isEmpty()) }
    test("report search and hidden selections") {
        val arabic = a.copy(fullName="أحمد محمد", employeeCode="123", rank="جندي", shiftName="الأول")
        r.openView(user); check(r.finishSelection(r.beginSelection()!!,Result.success(listOf(arabic,b))))
        r.select(b.id,true); r.search("احمد ١٢٣"); check(r.state.value.visibleEmployees()==listOf(arabic))
        r.toggleVisible(); check(r.state.value.selectedIds==setOf(a.id,b.id)); r.toggleVisible(); check(r.state.value.selectedIds==setOf(b.id))
        r.search("جندي الاول"); check(r.state.value.visibleEmployees()==listOf(arabic))
        r.search("غير موجود"); r.toggleVisible(); check(r.state.value.selectedIds==setOf(b.id))
        r.search(""); check(r.state.value.visibleEmployees().size==2)
        r.clearView(); check(r.state.value.searchQuery.isEmpty() && r.state.value.selectedIds.isEmpty()); loadReports()
    }
    test("filter cannot change report snapshot") {
        loadReports(); r.select(a.id,true); val request=r.beginReport(owner)!!
        r.search("b"); r.toggleVisible(); check(r.state.value.searchQuery.isEmpty() && request.ids==listOf(a.id))
        check(r.finishReport(request,Result.success(emptyList()))); loadReports()
    }
    test("period changes invalidate stale employee list and retain valid selections") { r.select(a.id,true); r.select(b.id,true); val x=r.beginSelection("2026-02-01","2026-02-28")!!; val y=r.beginSelection("2026-03-01","2026-03-31")!!; check(!r.finishSelection(x,Result.success(listOf(a,b)))); check(r.finishSelection(y,Result.success(listOf(b)))); check(r.state.value.selectedIds==setOf(b.id)); check(r.state.value.startDateStr=="2026-03-01") }
    test("report requires active owner and selected employees") { loadReports(); check(r.beginReport(owner)==null); r.select(a.id,true); check(r.beginReport("other" to 1L)==null); check(r.beginReport(owner)!=null) }
    test("report captures request and locks changes until completion") { loadReports(); r.select(a.id,true); val t=r.beginReport(owner)!!; check(t.ids==listOf(a.id) && t.from=="2026-01-01"); r.toggleAll(); r.select(b.id,true); check(r.beginSelection()==null && r.beginReport(owner)==null); check(r.state.value.selectedIds==setOf(a.id)); check(r.finishReport(t,Result.success(listOf(rep)))); check(r.state.value.reportPreview!!.reports==listOf(rep)) }
    test("preview retains owner and stale close cannot dismiss new preview") { val old=r.state.value.reportPreview!!; check(old.userId==user.id && old.authVersion==user.authVersion); check(r.beginReport(owner)==null); r.closePreview(old); val t=r.beginReport(owner)!!; check(r.finishReport(t,Result.success(listOf(rep)))); r.closePreview(old); check(r.state.value.reportPreview!=null); r.closePreview(r.state.value.reportPreview!!); check(r.state.value.reportPreview==null) }
    test("report failure and empty reports permit retry") { val t=r.beginReport(owner)!!; check(r.finishReport(t,Result.failure(Exception()))); check(!r.state.value.reportBusy && r.state.value.reportPreview==null); val t2=r.beginReport(owner)!!; check(r.finishReport(t2,Result.success(emptyList()))); check(!r.state.value.reportBusy && r.state.value.reportPreview==null) }
    test("report old session or view cannot deliver results") { val t=r.beginReport(owner)!!; r.openView(user.copy(authVersion=2)); check(!r.finishReport(t,Result.success(listOf(rep)))); val s=r.beginSelection()!!; r.clearView(); check(!r.finishSelection(s,Result.success(listOf(a)))); check(r.state.value.employees.isEmpty()); r.openView(user.copy(isActive=false)); check(r.beginSelection()==null) }
    test("failed employee load clears selections") { loadReports(); r.select(a.id,true); check(r.finishSelection(r.beginSelection()!!,Result.failure(Exception()))); check(r.state.value.employees.isEmpty() && r.state.value.selectedIds.isEmpty() && !r.state.value.selectionLoading) }
    test("calendar options and individual query") { loadCalendar(); val t=c.beginCalendar()!!; check(t.employee==a && t.shiftId==null); check(c.finishCalendar(t,Result.success(listOf(row)))); check(c.state.value.individualRow==row && c.state.value.shiftRows.isEmpty()) }
    test("calendar change clears old result and rejects old request") { val t=c.beginCalendar()!!; c.changeCalendar { it.copy(selectedMonth=YearMonth.of(2026,2),selectedCalendarShiftId=shift.id) }; check(c.state.value.individualRow==null); check(!c.finishCalendar(t,Result.success(listOf(row)))); val t2=c.beginCalendar()!!; check(t2.month==YearMonth.of(2026,2) && t2.shiftId==shift.id); check(c.finishCalendar(t2,Result.success(listOf(row)))); check(c.state.value.shiftRows==listOf(row)) }
    test("calendar duplicate completion rejected and empty individual safe") { c.changeCalendar { it.copy(selectedCalendarShiftId=null,selectedEmpIndex=1) }; val t=c.beginCalendar()!!; check(t.employee==b); check(c.finishCalendar(t,Result.success(emptyList()))); check(!c.finishCalendar(t,Result.success(listOf(row)))); check(c.state.value.individualRow==null) }
    test("analytics independent of calendar request and period snapshots") { val a1=c.beginAnalytics()!!; val c1=c.beginCalendar()!!; c.changeAnalytics { it.copy(compareStartA="2026-01-01",compareEndA="2026-01-31",selectedAnalyticsEmployeeId=a.id,selectedAnalyticsShiftId=shift.id) }; check(!c.finishAnalytics(a1,Result.success(summary to summary))); val a2=c.beginAnalytics()!!; check(a2.aStart=="2026-01-01" && a2.employee==a.id && a2.shift==shift.id); check(c.finishCalendar(c1,Result.success(emptyList()))); check(c.finishAnalytics(a2,Result.success(summary to summary))); check(c.state.value.summaries==(summary to summary)) }
    test("analytics failure clears old summaries") { val t=c.beginAnalytics()!!; check(c.state.value.summaries==null); check(c.finishAnalytics(t,Result.failure(Exception()))); check(c.state.value.analyticsError!=null && !c.state.value.analyticsLoading) }
    test("no employees and failed options") { c.openView(user); check(c.finishOptions(c.beginOptions()!!,Result.success(emptyList<Employee>() to emptyList<Shift>()))); check(c.beginCalendar()==null && c.state.value.calendarError!=null); c.openView(user); check(c.finishOptions(c.beginOptions()!!,Result.failure(Exception()))); check(c.state.value.calendarError!=null && c.state.value.analyticsError!=null) }
    test("old calendar and analytics session results rejected") { loadCalendar(); val t=c.beginCalendar()!!; val v=c.beginAnalytics()!!; c.openView(user.copy(authVersion=2)); check(!c.finishCalendar(t,Result.success(listOf(row)))); check(!c.finishAnalytics(v,Result.success(summary to summary))); val o=c.beginOptions()!!; c.clearView(); check(!c.finishOptions(o,Result.success(listOf(a) to listOf(shift)))); check(c.state.value.employees.isEmpty()); c.openView(user.copy(isActive=false)); check(c.beginAnalytics()==null && c.beginCalendar()==null) }
    println("$count reporting ViewModel scenarios passed")
}
