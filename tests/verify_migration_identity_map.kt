import com.altamam.app.data.local.MigrationIdentityMap as M
import com.altamam.app.data.local.MigrationSourceSnapshot as S
import java.util.UUID

fun main() {
    val scope = M.Scope(UUID.fromString("11111111-1111-4111-8111-111111111111"), UUID.fromString("22222222-2222-4222-8222-222222222222"))
    fun snapshot(ids: List<Any?> = listOf("0007", "7"), omit: String? = null): S.Snapshot {
        val tables = M.Kind.values().associate { kind -> kind.table to ids.map { S.Row(mapOf("id" to it)) } }
        return S.Snapshot(tables.filterKeys { it != omit } + ("users" to listOf(S.Row(mapOf("id" to "private-user")))))
    }
    fun build(s: S.Snapshot = snapshot(), p: M.Scope = scope) = M.build(p, s) {}
    fun rejected(block: () -> Unit) {
        val failure = runCatching(block).exceptionOrNull()
        check(failure is M.Rejected && failure.message == "Migration identity plan rejected")
    }
    var count = 0
    fun test(label: String, block: () -> Unit) { block(); count++; println("PASS: $label") }
    val base = build()
    test("independent SHA-256 UUID vector and version/variant") {
        check(base.resolve(M.Kind.SHIFT, "0007") == UUID.fromString("0c199353-158b-846d-8e7c-2d3b19ab2614"))
        check(base.entries.values.all { it.version() == 8 && it.variant() == 2 })
    }
    test("exact local IDs, entity domains and account exclusion") {
        check(base.entries.size == 10 && base.entries.values.toSet().size == 10)
        check(base.preflightMappings().size == 8 && base.preflightMappings().none { it.localId == "private-user" })
        check(base.resolve(M.Kind.NOTE, "0007") != base.resolve(M.Kind.SHIFT, "0007"))
        rejected { base.resolve(M.Kind.NOTE, "private-user") }
    }
    test("stable across source order and rebuilt snapshot") {
        val retry = build(snapshot(listOf("7", "0007")))
        M.requireSameInventory(base, retry)
        check(base.entries == retry.entries)
    }
    test("adding entries preserves old identities but changes retry inventory") {
        val larger = build(snapshot(listOf("0007", "7", "new")))
        check(base.entries.all { (key, id) -> larger.entries[key] == id })
        rejected { M.requireSameInventory(base, larger) }
        rejected { M.requireSameInventory(base, build(snapshot(listOf("7", "different")))) }
        rejected { M.requireSameInventory(base, build(snapshot(listOf("7")))) }
    }
    test("organization and lineage scopes are distinct") {
        for (p in listOf(scope.copy(organization = UUID(3, 4)), scope.copy(sourceLineage = UUID(3, 4)))) {
            val other = build(p = p)
            check(base.entries.values.intersect(other.entries.values.toSet()).isEmpty())
            rejected { M.requireSameInventory(base, other) }
        }
        rejected { build(p = scope.copy(organization = UUID(0, 0))) }
        rejected { build(p = scope.copy(sourceLineage = UUID(0, 0))) }
    }
    test("reject missing tables, duplicate keys and malformed IDs") {
        rejected { build(snapshot(omit = "statuses")) }
        for (ids in listOf(listOf("dup", "dup"), listOf(null), listOf(7L), listOf(" "), listOf("x\u0000y"), listOf("\uD800"), listOf("a".repeat(4097)), listOf("ع".repeat(2049)))) {
            rejected { build(snapshot(ids)) }
        }
    }
    test("UTF-8 exactness and leading zeros") {
        val distinct = build(snapshot(listOf("0007", "7", "أ", "ا\u0654", " a", "a", "a ", "😀")))
        check(distinct.entries.size == 40 && distinct.entries.values.toSet().size == 40)
    }
    test("immutable published plan and redacted diagnostics") {
        check(runCatching { (base.entries as MutableMap).clear() }.isFailure)
        check(base.entries.size == 10)
        check(!base.toString().contains("0007") && !base.entries.keys.toString().contains("0007"))
        check(!scope.toString().contains("11111111"))
    }
    test("every checkpoint can cancel without publishing a plan") {
        var checks = 0
        M.build(scope, snapshot()) { checks++ }
        for (stop in 1..checks) {
            var seen = 0
            rejected { M.build(scope, snapshot()) { if (++seen == stop) error("private-user") } }
        }
        println("Cancellation checkpoints: $checks")
    }
    test("empty inventories are valid but do not establish completeness") {
        val empty = build(snapshot(emptyList()))
        check(empty.entries.isEmpty())
        rejected { M.requireSameInventory(base, empty) }
    }
    println("$count migration identity map groups passed")
}
