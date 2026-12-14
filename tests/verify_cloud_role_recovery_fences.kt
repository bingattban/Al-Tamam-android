import com.altamam.app.security.CloudAuthAdapter as A
import com.altamam.app.security.CloudAuthTransport as T
import com.altamam.app.security.CloudServerConfig as C
import com.altamam.app.security.CloudSessionPreflight.MembershipRole as Role
import com.altamam.app.security.AttendanceEditClient as E
import com.altamam.app.security.AttendanceReceiptClient as R
import com.altamam.app.security.AttendanceSyncPreflight as P
import java.time.LocalDate
import java.util.UUID

fun main() {
    fun id(n: Long) = UUID(0, n)
    val org = id(1); val actor = id(2); val sid = id(3); val employee = id(4); val status = id(5)
    val day = LocalDate.of(2026, 12, 15)
    val config = requireNotNull(C.validate("abcdefghijklmnopqrst", "sb_publishable_0123456789abcdef0123456789"))
    val identity = """{"id":"$actor","email":"ahmed@bingattban.com","aud":"authenticated","role":"authenticated","is_anonymous":false}"""
    val claims = """{"iss":"${config.endpoint}/auth/v1","sub":"$actor","session_id":"$sid","aud":"authenticated","role":"authenticated","is_anonymous":false}"""
    val token = "abc." + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray()) + ".ghi"
    val session = """{"user":$identity,"token_type":"bearer","access_token":"$token","refresh_token":"refresh1","expires_in":60}"""
    val digest = P.statusDigest(status).digest
    val op = P.operationId(P.Key(org, employee, day), "0", digest)
    val request = """{"protocol":"attendance-receipt-v1","action":"lookup","request_id":"${id(6)}","organization_id":"$org","actor_user_id":"$actor","session_id":"$sid","employee_id":"$employee","official_date":"$day","expected_revision":"0","operation_id":"$op","content_digest":"$digest"}""".toByteArray()
    val origin = "https://pilot.example"
    var serverRole = Role.SUPERVISOR
    var finalRole: Role? = null
    var membershipReads = 0
    var opens = 0
    val calls = mutableListOf<C.AuthRequest>()
    val buffers = mutableListOf<ByteArray>()
    val a = A(config, { 1000L }) { req, _ ->
        calls += req
        val payload = when {
            req.method == "POST" -> session
            req.url.endsWith("/auth/v1/user") -> identity
            req.url.contains("/at_memberships?") -> {
                membershipReads++
                val role = if (membershipReads >= 2) finalRole ?: serverRole else serverRole
                """[{"organization_id":"$org","user_id":"$actor","role":"${role.name.lowercase()}","active":true}]"""
            }
            req.url.contains("/at_employees?") -> """[{"organization_id":"$org","id":"$employee"}]"""
            req.url.contains("/at_attendance?") -> """[{"organization_id":"$org","employee_id":"$employee","official_date":"$day","status_id":"$status","revision":1}]"""
            else -> error("unexpected route")
        }
        val bytes = payload.toByteArray()
        buffers += bytes
        T.Result.Reply(200, bytes)
    }
    fun reset(role: Role) {
        a.clear(); calls.clear(); buffers.clear(); opens = 0; membershipReads = 0; finalRole = null
        serverRole = role
        check(a.loginForOrganization("ahmed", "test123", org) == A.Result.MembershipObserved(org, actor, role))
        check(calls.size == 3)
        check(buffers.all { b -> b.all { it == 0.toByte() } })
        calls.clear(); buffers.clear(); membershipReads = 0
    }
    fun edit(role: Role) = a.prepareAttendanceEdit(org, role, employee, day, origin) {
        opens++; error("gateway must not be opened")
    }
    fun receipt(role: Role) = a.readAttendanceReceipt(org, role, employee, request, origin, { true }) {
        opens++; error("gateway must not be opened")
    }
    fun scope(role: Role) = a.readAttendanceBaselineScope(org, actor, sid, role, employee, day) { true }
    fun baseline(role: Role) = a.readAttendanceBaseline(org, actor, sid, role, employee, day) { true }
    fun trace(count: Int) {
        check(calls.size == count && calls.all { it.method == "GET" })
        check(opens == 0)
        check(buffers.all { b -> b.all { it == 0.toByte() } })
    }
    fun rejected(count: Int) {
        trace(count)
        check(a.confirmedUser() == null && a.confirmedSessionRemainingMs() == null)
        check(a.refresh() == A.Result.Rejected(A.Failure.NO_SESSION))
        trace(count)
    }
    var transitions = 0
    for (initial in Role.entries) {
        // Positive controls prevent a malformed fixture from satisfying negative tests.
        reset(initial); check(edit(initial) != null); trace(0)
        reset(initial); check(scope(initial) != null); trace(3)
        reset(initial); check(baseline(initial) != null); trace(7)
        for (changed in Role.entries.filter { it != initial }) {
            reset(initial)
            check(edit(changed) == null && receipt(changed) === R.Result.NotSent)
            check(scope(changed) == null && baseline(changed) == null)
            trace(0); check(a.confirmedUser() == actor)

            reset(initial); val prepared = requireNotNull(edit(initial)); serverRole = changed
            check(prepared.begin() === E.Result.NotSent); rejected(2)
            check(prepared.submit(status) === E.Result.NotSent); trace(2)

            reset(initial); serverRole = changed
            check(receipt(initial) === R.Result.NotSent); rejected(2)

            reset(initial); serverRole = changed
            check(scope(initial) == null); rejected(2)

            reset(initial); serverRole = changed
            check(baseline(initial) == null); rejected(2)

            reset(initial); finalRole = changed
            check(baseline(initial) == null); rejected(6)
            transitions++
        }
    }
    check(transitions == 6)
    println("PASS: six directed role transitions across edit, receipt, baseline and scope fences")
}
