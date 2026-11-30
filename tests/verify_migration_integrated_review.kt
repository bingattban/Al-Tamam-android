import com.altamam.app.data.local.MigrationIntegratedReview as G
import com.altamam.app.data.local.MigrationSourceSnapshot as S
import com.altamam.app.data.local.MigrationIdentityMap as M
import java.util.UUID

fun main() {
    val scope = M.Scope(UUID(1,2), UUID(3,4))
    val cols = S.projectionColumns()
    fun row(t: String, vararg fields: Pair<String, Any?>) = S.Row(cols.getValue(t).associateWith { null as Any? } + fields)
    fun period(start: String, end: String?) = row("employee_membership_periods", "employee_id" to "e", "start_date" to start, "end_date" to end)
    fun att(t: String, id: String, date: String, grant: String?) = row(t,"id" to id,"employee_id" to "e","attendance_date" to date,"status_id" to "s","grant_id" to grant,"version" to 1L)
    val source = S.Snapshot(cols.keys.associateWith { t -> when(t) {
        "employees" -> listOf(row(t,"id" to "e","shift_id" to "sh","joined_date" to "2024-01-01","is_active" to 1L))
        "shifts" -> listOf(row(t,"id" to "sh"))
        "statuses" -> listOf(row(t,"id" to "s"))
        "employee_membership_periods" -> listOf(period("2024-01-01","2024-01-31"),period("2024-03-01",null))
        "leave_permission_grants" -> listOf(row(t,"id" to "g","start_date" to "2024-01-20","end_date" to "2024-03-05"))
        "leave_permission_members" -> listOf(row(t,"grant_id" to "g","employee_id" to "e"))
        "grant_member_periods" -> listOf(row(t,"grant_id" to "g","employee_id" to "e","period_start" to "2024-01-01"))
        "daily_attendance" -> listOf(att(t,"a","2024-03-02",null))
        "excluded_attendance" -> listOf(att(t,"old","2024-03-02","g"))
        else -> emptyList()
    } })
    fun replace(t: String, vararg r: S.Row) = S.Snapshot(source.tables + (t to r.toList()))
    fun reject(block: () -> Unit) { val e = runCatching(block).exceptionOrNull(); check(e is G.Rejected && e.message == "Migration integrated review rejected") }
    fun bad(t: String, vararg r: S.Row) = reject { G.approve(scope,replace(t,*r)) {} }
    var n = 0
    fun test(name: String, b: () -> Unit) { b(); n++; println("PASS: $name") }
    val approval = G.approve(scope,source) {}
    test("valid rejoin and archived same-day row remain separate") { G.requireMatchingReadback(approval,scope,source) {} }
    test("inclusive overlaps and missing original period rejected") {
        bad("employee_membership_periods", period("2024-01-01","2024-03-01"),period("2024-03-01",null))
        bad("employee_membership_periods", period("2024-03-01",null))
    }
    test("missing and duplicate grant links rejected") {
        bad("grant_member_periods")
        val link = source.tables.getValue("grant_member_periods").single(); bad("grant_member_periods",link,link)
    }
    test("grant cannot follow employee into later membership") { bad("daily_attendance",att("daily_attendance","a","2024-03-02","g")) }
    test("duplicate identity across archive and daily rejected") { bad("excluded_attendance",att("excluded_attendance","a","2024-03-02","g")) }
    test("duplicate daily dates and gaps rejected") {
        bad("daily_attendance",att("daily_attendance","a","2024-03-02",null),att("daily_attendance","b","2024-03-02",null))
        bad("daily_attendance",att("daily_attendance","a","2024-02-01",null))
    }
    test("valid changed readback rejected by seals") { reject { G.requireMatchingReadback(approval,scope,replace("daily_attendance",att("daily_attendance","a","2024-03-03",null))) {} } }
    test("invalid archive grant and dates rejected") {
        bad("excluded_attendance",att("excluded_attendance","old","2024-03-06","g"))
        bad("daily_attendance",att("daily_attendance","a","2024-02-30",null))
    }
    test("cancellation at every checkpoint") { var count=0; G.requireMatchingReadback(approval,scope,source){count++}; for(stop in 1..count) { var seen=0; reject { G.requireMatchingReadback(approval,scope,source) { if(++seen==stop) error("sensitive") } } }; println("Cancellation checkpoints: $count") }
    println("$n integrated migration groups passed")
}
