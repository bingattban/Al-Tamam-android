import com.altamam.app.security.CloudAuthAdapter as A
import com.altamam.app.security.CloudAuthTransport as T
import com.altamam.app.security.CloudServerConfig as C
import com.altamam.app.security.CloudSessionPreflight.MembershipRole as Role
import java.time.LocalDate
import java.util.UUID

fun main() {
    val config = requireNotNull(C.validate("abcdefghijklmnopqrst", "sb_publishable_0123456789abcdef0123456789"))
    val userId = UUID(0, 11)
    val org = UUID(0, 12)
    val employee = UUID(0, 13)
    val shift = UUID(0, 14)
    val status = UUID(0, 15)
    val foreign = UUID(0, 16)
    val day = LocalDate.of(2026, 12, 15)
    val user = """{"id":"$userId","email":"pilotroot@bingattban.com","aud":"authenticated","role":"authenticated","is_anonymous":false}"""
    val session = """{"user":$user,"token_type":"bearer","access_token":"abc.def.ghi","refresh_token":"refresh1","expires_in":60}"""
    val roster = """[{"organization_id":"$org","id":"$employee","employee_code":"101","full_name":"اختبار","rank":"TEST","shift_id":"$shift","active":true}]"""
    val catalog = """[{"organization_id":"$org","id":"$status","name":"حاضر","symbol":"ح","color_hex":"#123456","archived":false}]"""
    fun member(role: Role, active: Boolean = true, organization: UUID = org) =
        """[{"organization_id":"$organization","user_id":"$userId","role":"${role.name.lowercase()}","active":$active}]"""
    val calls = mutableListOf<C.AuthRequest>()
    val buffers = mutableListOf<ByteArray>()
    var handler: (C.AuthRequest) -> String = { error("unexpected request") }
    var afterReply: () -> Unit = {}
    var clock = 1000L
    val a = A(config, { clock }) { req, _ ->
        calls += req
        val bytes = handler(req).toByteArray()
        buffers += bytes
        afterReply()
        T.Result.Reply(200, bytes)
    }
    fun good(req: C.AuthRequest, role: Role) = when {
        req.method == "POST" -> session
        req.url.endsWith("/auth/v1/user") -> user
        req.url.contains("/at_memberships?") -> member(role)
        req.url.contains("/at_employees?") -> roster
        req.url.contains("/at_statuses?") -> catalog
        req.url.contains("/at_attendance?") -> "[]"
        else -> error("unexpected route")
    }
    fun clearTrace() { calls.clear(); buffers.clear() }
    fun setup(role: Role): A.Result.DailyBoardObserved {
        a.clear(); clock = 1000; clearTrace(); afterReply = {}
        handler = { good(it, role) }
        check(a.loginForOrganization("pilotroot", "test123", org) == A.Result.MembershipObserved(org, userId, role))
        val board = a.readDailyBoard(org, role, day) as A.Result.DailyBoardObserved
        check(a.reviewDailyEdit(board, employee, status, day) != null)
        check(buffers.all { bytes -> bytes.all { it == 0.toByte() } })
        clearTrace()
        return board
    }
    fun read(role: Role, daily: Boolean) =
        if (daily) a.readDailyBoard(org, role, day) else a.readActiveRoster(org, role)
    fun rejected(result: A.Result, failure: A.Failure, old: A.Result.DailyBoardObserved, count: Int) {
        check(result == A.Result.Rejected(failure))
        check(calls.size == count && calls.all { it.method == "GET" })
        check(buffers.all { bytes -> bytes.all { it == 0.toByte() } })
        check(a.confirmedUser() == null && a.confirmedSessionRemainingMs() == null)
        check(a.reviewDailyEdit(old, employee, status, day) == null)
        check(a.refresh() == A.Result.Rejected(A.Failure.NO_SESSION))
        check(calls.size == count)
    }
    var cases = 0
    for (role in Role.entries) for (daily in listOf(false, true)) {
        val last = if (daily) 6 else 4
        // The first membership observation succeeds; the final one rejects
        // a role transition, disabled membership or a foreign organization.
        val invalid = Role.entries.filter { it != role }.map { member(it) } +
            listOf(member(role, false), member(role, organization = foreign), "[]")
        for (finalMembership in invalid) {
            val old = setup(role)
            handler = { req -> if (calls.size == last) {
                check(req.url.contains("/at_memberships?"))
                finalMembership
            } else good(req, role) }
            rejected(read(role, daily), A.Failure.MEMBERSHIP_REJECTED, old, last)
            cases++
        }
        // Invalidate locally at every response boundary, including the last.
        for (at in 1..last) {
            val old = setup(role)
            afterReply = { if (calls.size == at) a.clear() }
            rejected(read(role, daily), A.Failure.CANCELLED, old, at)
            cases++
        }
        // The same final observation cannot publish a result after expiry.
        val old = setup(role)
        afterReply = { if (calls.size == last) clock = 61000 }
        rejected(read(role, daily), A.Failure.EXPIRED, old, last)
        cases++
    }
    check(cases == 66)
    println("PASS: $cases in-flight membership, cancellation and expiry scenarios; no stale edit or session")
}
