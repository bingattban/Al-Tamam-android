import com.altamam.app.security.AttendanceSyncPreflight as P
import com.altamam.app.security.AttendanceSyncPreflight.Content
import com.altamam.app.security.AttendanceSyncPreflight.Decision
import java.time.LocalDate
import java.util.UUID

fun main() {
    var passed = 0
    fun test(name: String, run: () -> Unit) { run(); passed++; println("PASS $name") }
    val key = P.Key(UUID(1, 1), UUID(2, 2), LocalDate.of(2026, 11, 27))
    val a = Content.Present("a".repeat(64)); val b = Content.Present("b".repeat(64)); val c = Content.Present("c".repeat(64))
    val absent = Content.Absent; val unknown = Content.Unknown
    fun o(content: Content, k: P.Key = key) = P.Observation(k, content)
    fun plan(l: Content, r: Content, base: Content? = null, rev: String? = "v1", k: P.Key = key) =
        P.plan(o(l, k), P.Remote(o(r, k), rev), base?.let { o(it, k) })
    fun expect(l: Content, r: Content, base: Content?, d: Decision) { check(plan(l, r, base).decision == d) }
    test("empty peers") { expect(absent, absent, null, Decision.UNCHANGED) }
    test("same content without baseline") { expect(a, a, null, Decision.UNCHANGED) }
    test("first local record") { expect(a, absent, null, Decision.UPLOAD_CANDIDATE) }
    test("first remote record") { expect(absent, a, null, Decision.DOWNLOAD_CANDIDATE) }
    test("different initial records") { expect(a, b, null, Decision.REVIEW) }
    test("local edit only") { expect(b, a, a, Decision.UPLOAD_CANDIDATE) }
    test("remote edit only") { expect(a, b, a, Decision.DOWNLOAD_CANDIDATE) }
    test("both edits converge") { expect(b, b, a, Decision.UNCHANGED) }
    test("both edits diverge") { expect(b, c, a, Decision.REVIEW) }
    test("remote absence not deletion") { expect(a, absent, a, Decision.REVIEW) }
    test("local absence not deletion") { expect(absent, a, a, Decision.REVIEW) }
    test("both absent after acknowledgement") { expect(absent, absent, a, Decision.REVIEW) }
    test("unknown local") { expect(unknown, a, a, Decision.WAIT) }
    test("unknown remote") { expect(a, unknown, a, Decision.WAIT) }
    test("unknown baseline") { expect(a, a, unknown, Decision.WAIT) }
    test("known absent baseline then creation") { expect(a, absent, absent, Decision.UPLOAD_CANDIDATE); expect(absent, b, absent, Decision.DOWNLOAD_CANDIDATE) }
    test("missing revision fails closed") { check(plan(a, absent, rev = null).decision == Decision.WAIT) }
    test("retry operation identity") { val p = plan(b, a, a); val q = plan(b, a, a); check(p.operationId == q.operationId && p.operationId!!.length == 64 && p.expectedRemoteRevision == "v1") }
    test("revision change changes identity") { check(plan(b, a, a).operationId != plan(b, a, a, "v2").operationId) }
    test("payload change changes identity") { check(plan(b, a, a).operationId != plan(c, a, a).operationId) }
    test("employee change changes identity") { check(plan(b, a, a).operationId != plan(b, a, a, k = key.copy(employeeId = UUID(3, 3))).operationId) }
    test("organization change changes identity") { check(plan(b, a, a).operationId != plan(b, a, a, k = key.copy(organizationId = UUID(4, 4))).operationId) }
    test("date change changes identity") { check(plan(b, a, a).operationId != plan(b, a, a, k = key.copy(officialDate = key.officialDate.plusDays(1))).operationId) }
    test("mismatched remote key") { check(P.plan(o(a), P.Remote(o(absent, key.copy(employeeId = UUID(3, 3))), "v1"), null).decision == Decision.REVIEW) }
    test("mismatched baseline key") { check(P.plan(o(a), P.Remote(o(absent), "v1"), o(absent, key.copy(organizationId = UUID(3, 3)))).decision == Decision.REVIEW) }
    test("reject malformed fingerprints") { for (v in listOf("a", "g".repeat(64), "A".repeat(64))) check(runCatching { Content.Present(v) }.isFailure) }
    test("reject invalid revisions") { for (v in listOf("", "bad\nrevision", "a".repeat(257))) check(runCatching { P.Remote(o(a), v) }.isFailure) }
    test("reject invalid identity") { check(runCatching { key.copy(employeeId = UUID(0, 0)) }.isFailure) }
    test("diagnostic strings redact private values") { for (v in listOf(key, o(a), a, P.Remote(o(a), "secretRevision"), plan(b, a, a))) { check(!v.toString().contains(key.employeeId.toString())); check(!v.toString().contains(a.digest)); check(!v.toString().contains("secretRevision")) } }
    test("server receipt operation fingerprint fixture") {
        val fixtureKey = P.Key(UUID.fromString("bb000000-0000-4000-8000-000000000001"),
            UUID.fromString("dd000000-0000-4000-8000-000000000001"), LocalDate.parse("2026-11-27"))
        val digest = "f7b75d6b40308767906a4a6c306521df01f28d6f9eb3a6b92992d508ce0c3d49"
        check(P.operationId(fixtureKey, "0", digest) ==
            "b0653bae852104f3f9ef3a580f7aa7af450d96b494e20582aa4659adc152584f")
    }
    test("80 state combinations never auto delete") {
        for (l in listOf(a,b,absent,unknown)) for (r in listOf(a,b,absent,unknown)) for (base in listOf(a,b,absent,unknown,null)) {
            val p = plan(l,r,base)
            if (p.decision == Decision.UPLOAD_CANDIDATE) check(l is Content.Present && p.operationId != null)
            else check(p.operationId == null && p.expectedRemoteRevision == null)
            if (p.decision == Decision.DOWNLOAD_CANDIDATE) check(r is Content.Present)
            if (base is Content.Present && (l == absent || r == absent)) check(p.decision in listOf(Decision.REVIEW,Decision.WAIT))
        }
    }
    println("Attendance sync preflight: $passed cases passed")
}
