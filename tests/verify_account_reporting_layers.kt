import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.altamam.app.data.local.*
import com.altamam.app.model.*
import java.time.LocalDate

/** Strict queued read doubles: SQL parameters, cursor lifetime and ownership. */
private data class Query(val contains: String, val args: List<String>?, val rows: List<List<String>> = emptyList(), val columns: List<String> = emptyList())
private class ReadDb(vararg queries: Query): SQLiteDatabase() {
    private val queue = ArrayDeque(queries.toList())
    private var opened = 0
    private var closed = 0
    override fun rawQuery(sql: String, args: Array<String>?): Cursor {
        val next = queue.removeFirst()
        check(sql.contains(next.contains)) { "Unexpected query: $sql" }
        check(args?.toList() == next.args) { "Incorrect query parameters" }
        opened++
        return object: Cursor {
            private var pos = -1
            override fun moveToFirst(): Boolean { pos = 0; return next.rows.isNotEmpty() }
            override fun moveToNext(): Boolean { pos++; return pos < next.rows.size }
            override fun getString(i: Int) = next.rows[pos][i]
            override fun getInt(i: Int) = getString(i).toInt()
            override fun getColumnIndex(name: String) = next.columns.indexOf(name)
            override fun getColumnIndexOrThrow(name: String) = getColumnIndex(name).also { check(it >= 0) { name } }
            override fun close() { closed++ }
        }
    }
    override fun beginTransaction(): Unit = error("helper started transaction")
    override fun endTransaction(): Unit = error("helper ended transaction")
    override fun setTransactionSuccessful(): Unit = error("helper committed")
    override fun execSQL(sql: String): Unit = error("helper wrote to database")
    override fun close(): Unit = error("helper closed database")
    fun verify() { check(queue.isEmpty() && opened == closed) }
}
fun main() {
    val actor = UserAccount("u", "user", "user@example.invalid", "User", UserRole.SUPERVISOR, "e", true, false, "t", "t", 41L)
    val today = com.altamam.app.util.DateUtils.todayStr()
    val leaveArgs = listOf("e",today,today,today,today)
    val onLeave = ReadDb(Query("FROM effective_grant_members",leaveArgs,listOf(listOf("1"))))
    check(!isTransactionActorAuthorized(onLeave, actor)); onLeave.verify()
    for (authorized in listOf(true,false)) {
        val db = ReadDb(Query("FROM effective_grant_members",leaveArgs), Query("u.is_active=1 AND u.auth_version=? AND u.role=?", listOf("u","41","supervisor"), if (authorized) listOf(listOf("1")) else emptyList()))
        check(isTransactionActorAuthorized(db, actor) == authorized); db.verify()
    }
    val users = ReadDb(Query("ORDER BY CASE role WHEN 'super_admin'", null))
    check(readAccountsInRoleOrder(users).isEmpty()); users.verify()
    val a = "2026-11-24"; val b = "2026-11-26"
    val start = LocalDate.parse(a); val end = LocalDate.parse(b)
    val candidates = ReadDb(Query("employee_membership_periods", listOf(b,a)))
    check(readEmployeesForReporting(candidates,a,b).isEmpty()); candidates.verify()
    val reports = ReadDb(Query("SELECT * FROM statuses",null), Query("FROM shifts s",null), Query("WHERE e.id IN (?)",listOf("missing")))
    check(buildEmployeeReports(reports,listOf("missing","missing"),a,b,start,end,3).isEmpty()); reports.verify()
    // Two eligible days without records must not become absences. No historical shift fallback.
    val analytics = ReadDb(Query("SELECT * FROM statuses",null), Query("FROM shifts s",null),
        Query("AND h.employee_id = ?",listOf(b,b,a,"e")),
        Query("FROM status_definition_history",listOf(b)),
        Query("AND d.employee_id = ?",listOf(a,b,"e")),
        Query("AND employee_id = ?",listOf(b,a,"e"),listOf(listOf("e", "2026-11-25",b))))
    val summary = buildAttendanceAnalytics(analytics,a,b,start,end,end,null,"e")
    check(summary.totalRecordedDays==0 && summary.absentDays==0 && summary.presentDays==0 && summary.missingEligibleDays==2); analytics.verify()
    val unfiltered = ReadDb(Query("SELECT * FROM statuses",null), Query("FROM shifts s",null),
        Query("FROM employee_history h",listOf(b,b,a)), Query("FROM status_definition_history",listOf(b)),
        Query("FROM daily_attendance d",listOf(a,b)),
        Query("FROM employee_membership_periods",listOf(b,a),listOf(listOf("e", "2026-11-25",b), listOf("f",b,b))))
    check(buildAttendanceAnalytics(unfiltered,a,b,start,end,end,null,null).missingEligibleDays==3); unfiltered.verify()
    for (filter in listOf("", "  ", "s1")) {
        val filtered = ReadDb(Query("SELECT * FROM statuses",null), Query("FROM shifts s",null),
            Query("FROM employee_history h",listOf(b,b,a),listOf(listOf("e",a,"s1"))),
            Query("FROM status_definition_history",listOf(b)), Query("FROM daily_attendance d",listOf(a,b),listOf(listOf("e",a,"unknown"))),
            Query("FROM employee_membership_periods",listOf(b,a),listOf(listOf("e",a,b),listOf("f",b,b))))
        val result = buildAttendanceAnalytics(filtered,a,b,start,end,end,filter,null)
        check(result.totalRecordedDays==1 && result.missingEligibleDays==(if (filter=="s1") 2 else 3)); filtered.verify()
    }
    val base = AttendanceStatus("custom","custom","current","c","#000000")
    fun rec(id: String, date: String, status: String = "custom") = DailyAttendance(id,"e",date,status,"manual",null,null,null,null,null,null,"t")
    val batchDb = ReadDb(Query("WITH requested(status_id, day)",listOf("custom",b,"custom",a),listOf(listOf("custom",a,"Historical","h","#111111","#FFFFFF"))))
    val resolved = resolveHistoricalAttendance(batchDb,mapOf(base.id to base),listOf(rec("2",b),rec("1",a),rec("duplicate",a),rec("unknown",a,"missing")))
    check(resolved.map { it.first.id } == listOf("2","1","duplicate"))
    check(resolved.map { it.second.name } == listOf("current","Historical","Historical")); batchDb.verify()
    val emptyBatch = ReadDb(); check(resolveHistoricalAttendance(emptyBatch,mapOf(base.id to base),emptyList()).isEmpty()); emptyBatch.verify()
    val dates = (0L..400L).map { start.plusDays(it).toString() }
    val largeBatch = ReadDb(Query("WITH requested(status_id, day)",dates.take(400).flatMap { listOf("custom",it) }),Query("WITH requested(status_id, day)",listOf("custom",dates.last())))
    check(resolveHistoricalAttendance(largeBatch,mapOf(base.id to base),dates.map { rec(it,it) }).size==401); largeBatch.verify()
    val historyDb = ReadDb(
        Query("FROM employee_history h",listOf(b,b,a),listOf(
            listOf("e",a,"s1"),listOf("e","2026-11-25","s2"),listOf("e","2026-11-25","s3"))),
        Query("FROM status_definition_history",listOf(b),listOf(
            listOf("custom","2026-11-25","old","o","#111111","#FFFFFF"),
            listOf("custom","2026-11-25","latest","l","#222222","#000000"),
            listOf("unknown",a,"unknown","u","#111111","#FFFFFF"))))
    val history = AnalyticsHistorySnapshot.load(historyDb,a,b,mapOf(base.id to base))
    check(history.shiftAt("e","2026-11-23")==null)
    check(history.shiftAt("e",a)=="s1")
    check(history.shiftAt("e",b)=="s3")
    check(history.shiftAt("missing",b)==null)
    check(history.statusAt(base,a)==base)
    check(history.statusAt(base,b)==base.copy(name="latest",symbol="l",colorHex="#222222",textColorHex="#000000"))
    historyDb.verify()
    val employeeColumns = listOf("id","employee_code","rank","full_name","shift_id","shift_name","joined_date","is_active","removed_date","imported_unknown_shift_name","version")
    val recordColumns = listOf("id","employee_id","attendance_date","status_id","source_type","grant_id","grant_scope_type","pending_origin_type","reason","approved_by_user_id","approved_by_name","approved_at","version","streak_start")
    val employees = listOf(listOf("e1","100","rank","first","s1","shift",a,"1","","","1"),listOf("e2","200","rank","second","s1","shift",a,"1","","","1"),listOf("e3","300","rank","third","s1","shift",a,"1","","","1"))
    val records = listOf(listOf("r1","e1",b,"custom","manual","g","individual","","reason","u","user","t","3",a),listOf("r3","e3",b,"unknown","manual","","","","","u","user","t","1",b))
    val reportDb = ReadDb(Query("SELECT * FROM statuses",null), Query("FROM shifts s",null),
        Query("WHERE e.id IN (?,?)",listOf("e1","missing"),listOf(employees[0]),employeeColumns),
        Query("FROM employee_history h",listOf("e1",b,a,a),listOf(
            listOf("e1",a,"100","old","rank","s1","first shift"),
            listOf("e1","2026-11-25","101","earlier","rank","s1","first shift"),
            listOf("e1","2026-11-25","102","latest","rank","s2","second shift"))),
        Query("FROM employee_membership_periods",listOf("e1",b,a),listOf(listOf("e1",a,b))),
        Query("WHERE d.employee_id IN (?)",listOf("e1",a,b),emptyList(),recordColumns))
    val report = buildEmployeeReports(reportDb,listOf("e1","missing","e1"),a,b,start,end,3).single()
    check(report.employee.employeeCode=="102" && report.employee.fullName=="latest")
    check(report.historicalIdentityPeriods.map { it.employeeCode } == listOf("100","102"))
    check(report.historicalIdentityPeriods.map { it.toDate } == listOf(a,b))
    check(report.missingEligibleDays==3 && report.outOfForceDays==0 && report.recordedDays==0)
    reportDb.verify()
    // Multi-employee attendance batches preserve requested order, per-person dates,
    // group grant counts, historical definitions and current-definition fallback.
    val statusColumns = listOf("id","code_key","name","symbol","color_hex","text_color_hex","is_system","is_smart_pending","is_archived","sort_order")
    val groupDb = ReadDb(
        Query("SELECT * FROM statuses",null,listOf(listOf("custom","custom","Current","c","#000000","#FFFFFF","0","0","0","5")),statusColumns),
        Query("FROM shifts s",null),
        Query("WHERE e.id IN (?,?)",listOf("e2","e1"),employees.take(2),employeeColumns),
        Query("FROM employee_history h",listOf("e2","e1",b,a,a)),
        Query("FROM employee_membership_periods",listOf("e2","e1",b,a),listOf(listOf("e1",a,b),listOf("e2",a,b))),
        Query("WHERE d.employee_id IN (?,?)",listOf("e2","e1",a,b),listOf(
            listOf("r1","e1",a,"custom","manual","g","shift_group","","","u","user","t","1",a),
            listOf("r2","e1",b,"custom","manual","g","individual","","","u","user","t","1",b),
            listOf("r3","e2",b,"custom","manual","g","individual","","","u","user","t","1",b)),recordColumns),
        Query("WITH requested(status_id, day)",listOf("custom",a,"custom",b),listOf(listOf("custom",a,"Historical","h","#111111","#FFFFFF"))))
    val group = buildEmployeeReports(groupDb,listOf("e2","e1","e2"),a,b,start,end,3)
    check(group.map { it.employee.id } == listOf("e2","e1"))
    check(group[0].buckets.single().status.name == "Current" && group[0].missingEligibleDays == 2)
    check(group[1].buckets.map { it.status.name } == listOf("Historical","Current"))
    check(group[1].buckets[0].groupLeaveDaysCount == 1 && group[1].buckets[0].individualDates.isEmpty())
    check(group[1].buckets[1].individualDates == listOf(b) && group[1].missingEligibleDays == 1)
    groupDb.verify()
    val home = ReadDb(Query("FROM employees e JOIN shifts",listOf(b,b),employees,employeeColumns),Query("AS streak_start",listOf(b),records,recordColumns))
    val rows = readHomeRows(home,b,mapOf(base.id to base))
    check(rows.map { it.employee.id } == listOf("e1","e2","e3"))
    check(rows[0].status == base && rows[0].streak == StreakInfo("custom",a,3) && rows[0].dailyAttendance?.grantScopeType == "individual" && rows[0].dailyAttendance?.version == 3)
    check(rows[1].status == null && rows[1].dailyAttendance == null && rows[1].streak == null)
    check(rows[2].status == null && rows[2].dailyAttendance?.statusId == "unknown" && rows[2].streak == null)
    home.verify()
    val emptyHome = ReadDb(Query("FROM employees e JOIN shifts",listOf(b,b),emptyList(),employeeColumns),Query("AS streak_start",listOf(b),emptyList(),recordColumns))
    check(readHomeRows(emptyHome,b,emptyMap()).isEmpty()); emptyHome.verify()
    println("Account/reporting/home layers: baseline, grouped-report and 6 additional historical/shift scenarios passed (test doubles).")
}
