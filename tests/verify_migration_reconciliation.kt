import com.altamam.app.data.local.MigrationReconciliation as R
import com.altamam.app.data.local.MigrationSourceSnapshot as S
import com.altamam.app.data.local.MigrationIdentityMap as M
import java.util.UUID

fun main() {
    val scope = M.Scope(UUID(1, 2), UUID(3, 4))
    val columns = S.projectionColumns()
    fun row(table: String, vararg fields: Pair<String, Any?>): S.Row = S.Row(columns.getValue(table).associateWith { null as Any? } + fields)
    fun snapshot(): S.Snapshot = S.Snapshot(columns.keys.associateWith { table ->
        when (table) {
            "shifts", "statuses", "employees", "leave_permission_grants", "reminder_notes" -> listOf(row(table, "id" to "0007"))
            "employee_history" -> listOf(row(table, "id" to "a", "source_rowid" to 1L), row(table, "id" to "b", "source_rowid" to 2L))
            "audit_logs" -> listOf(row(table, "id" to 1L, "before_details" to "عربي", "after_details" to ""))
            else -> emptyList()
        }
    })
    val source = snapshot()
    val approved = R.review(scope, source) {}
    fun change(table: String, rows: List<S.Row>) = S.Snapshot(source.tables + (table to rows))
    fun changed(field: String, value: Any?) = change("audit_logs", listOf(S.Row(source.tables.getValue("audit_logs").single().fields + (field to value))))
    fun rejected(block: () -> Unit) {
        val e = runCatching(block).exceptionOrNull()
        check(e is R.Rejected && e.message == "Migration reconciliation rejected")
    }
    fun match(s: S.Snapshot, p: M.Scope = scope) = R.requireMatchingReadback(approved, p, s) {}
    var count = 0
    fun test(name: String, block: () -> Unit) { block(); count++; println("PASS: $name") }
    test("all nineteen tables including empty ones") { check(approved.tables.size == 19); match(snapshot()); check(approved.identity.entries.size == 5) }
    test("independent Python SHA-256 vector") { check(approved.tables.getValue("audit_logs").sha256 == "e52cb2da6685e77b650f74ce21b96eb9dfac72d8e604b937b2c601f6df17570c") }
    test("scope and same-ID content changes") {
        rejected { match(snapshot(), scope.copy(sourceLineage = UUID(5, 6))) }
        rejected { match(changed("before_details", "modified")) }
        rejected { R.requireSameSource(approved, R.review(scope, changed("before_details", "modified")) {}) }
    }
    test("missing extra and duplicated rows") {
        rejected { match(change("audit_logs", emptyList())) }
        rejected { match(change("audit_logs", source.tables.getValue("audit_logs") * 2)) }
        rejected { match(change("users", listOf(row("users", "id" to "extra")))) }
    }
    test("null empty text integer and UTF-8 are distinct") {
        rejected { match(changed("after_details", null)) }
        rejected { match(changed("id", "1")) }
        rejected { match(changed("before_details", "\uD800")) }
        rejected { match(changed("id", 1)) }
        rejected { match(changed("before_details", "a".repeat(17_000_000))) }
    }
    test("historical order and source rowid") {
        rejected { match(change("employee_history", source.tables.getValue("employee_history").reversed())) }
        rejected { match(change("employee_history", listOf(row("employee_history", "id" to "a", "source_rowid" to 3L), source.tables.getValue("employee_history")[1]))) }
    }
    test("missing extra columns and tables including empty tables") {
        rejected { match(S.Snapshot(source.tables - "users")) }
        rejected { match(S.Snapshot(source.tables + ("secret" to emptyList()))) }
        rejected { match(change("audit_logs", listOf(S.Row(source.tables.getValue("audit_logs").single().fields - "before_details")))) }
        rejected { match(changed("password_hash", "secret")) }
    }
    test("map iteration order does not change seals") {
        match(S.Snapshot(source.tables.entries.reversed().associate { (k, v) -> k to v.map { S.Row(it.fields.entries.reversed().associate { f -> f.key to f.value }) } }))
    }
    test("snapshot freezes nested lists and published seals") {
        val list = source.tables.getValue("audit_logs").toMutableList()
        val copy = change("audit_logs", list); list.clear(); match(copy)
        check(runCatching { (approved.tables as MutableMap).clear() }.isFailure)
        check(!approved.toString().contains("عربي") && !approved.tables.toString().contains(approved.tables.getValue("audit_logs").sha256))
    }
    test("every checkpoint can cancel reconciliation") {
        var checks = 0; R.requireMatchingReadback(approved, scope, source) { checks++ }
        for (stop in 1..checks) { var seen = 0; rejected { R.requireMatchingReadback(approved, scope, source) { if (++seen == stop) error("private") } } }
        println("Cancellation checkpoints: $checks")
    }
    println("$count migration reconciliation groups passed")
}
private operator fun <T> List<T>.times(n: Int): List<T> = List(n) { this }.flatten()
