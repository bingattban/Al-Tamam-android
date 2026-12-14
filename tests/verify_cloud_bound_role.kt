import com.altamam.app.security.CloudAuthAdapter as A
import com.altamam.app.security.CloudAuthTransport as T
import com.altamam.app.security.CloudServerConfig as C
import com.altamam.app.security.CloudSessionPreflight.MembershipRole as Role
import java.util.UUID

fun main() {
    val config = requireNotNull(C.validate("abcdefghijklmnopqrst", "sb_publishable_0123456789abcdef0123456789"))
    val userId = UUID.fromString("11111111-2222-3333-4444-555555555555")
    val org = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
    val foreign = UUID.fromString("11111111-aaaa-bbbb-cccc-222222222222")
    val employee = UUID.fromString("33333333-aaaa-bbbb-cccc-444444444444")
    val user = """{"id":"$userId","email":"ahmed@bingattban.com","is_anonymous":false,"role":"authenticated","aud":"authenticated"}"""
    val session = """{"user":$user,"token_type":"bearer","access_token":"abc.def.ghi","refresh_token":"refresh1","expires_in":60}"""
    var role = Role.SUPERVISOR
    var active = true
    var membershipOrg = org
    val calls = mutableListOf<String>()
    val adapter = A(config, { 1000L }) { req, _ ->
        calls.add(req.url)
        val roleName = role.name.lowercase()
        val json = when {
            req.method == "POST" -> session
            req.url.endsWith("/auth/v1/user") -> user
            req.url.contains("/rest/v1/at_memberships?") ->
                """[{"organization_id":"$membershipOrg","user_id":"$userId","role":"$roleName","active":$active}]"""
            else -> error("unexpected downstream read")
        }
        T.Result.Reply(200, json.toByteArray())
    }
    fun login(expected: Role) {
        check(adapter.loginForOrganization("Ahmed", "abc123", org) == A.Result.MembershipObserved(org, userId, expected))
    }
    fun reset(initial: Role) {
        adapter.clear(); calls.clear(); role = initial; active = true; membershipOrg = org
        login(initial)
        check(calls.size == 3)
        calls.clear()
    }
    fun rejected(result: A.Result, reason: A.Failure = A.Failure.MEMBERSHIP_REJECTED) {
        check(result == A.Result.Rejected(reason))
        check(adapter.confirmedUser() == null && adapter.confirmedSessionRemainingMs() == null)
    }

    for (initial in Role.entries) {
        reset(initial)
        check(adapter.revalidate() == A.Result.MembershipObserved(org, userId, initial))
        check(calls.size == 2)
        calls.clear()
        check(adapter.refresh() == A.Result.MembershipObserved(org, userId, initial))
        check(calls.size == 3)
        for (changed in Role.entries.filter { it != initial }) {
            reset(initial); role = changed
            rejected(adapter.revalidate())
            check(calls.size == 2)
            check(adapter.refresh() == A.Result.Rejected(A.Failure.NO_SESSION))
            check(calls.size == 2)
            // Fresh authentication, not renewal, may accept the new server-observed role.
            login(changed)
            check(calls.size == 5)

            reset(initial); role = changed
            rejected(adapter.refresh())
            check(calls.size == 3)

            reset(initial); role = changed
            rejected(adapter.readActiveRoster(org, changed))
            check(calls.size == 2)
            check(calls.none { it.contains("/rest/v1/at_employees") })

            reset(initial); role = changed
            rejected(adapter.readDailyBoard(org, changed, java.time.LocalDate.of(2026, 12, 14)))
            check(calls.size == 2)

            reset(initial); role = changed
            val restricted = UUID.fromString("55555555-aaaa-bbbb-cccc-666666666666")
            val foreignEmployee = UUID.fromString("77777777-aaaa-bbbb-cccc-888888888888")
            rejected(adapter.verifyEmployeeScope(A.EmployeeScopeFixture(
                org, employee, restricted, foreign, foreignEmployee, changed)), A.Failure.SCOPE_REJECTED)
            check(calls.size == 2)
        }
        reset(initial); active = false
        rejected(adapter.revalidate())
        check(calls.size == 2)
        reset(initial); membershipOrg = foreign
        rejected(adapter.refresh())
        check(calls.size == 3)
        reset(initial)
        rejected(adapter.readMembership(foreign))
        check(calls.isEmpty())
        reset(initial)
        val otherRole = Role.entries.first { it != initial }
        check(adapter.prepareAttendanceEdit(org, otherRole, employee, java.time.LocalDate.of(2026,12,14),
            "https://example.invalid") { error("no gateway access") } == null)
        check(calls.isEmpty())
    }
    println("PASS: all three organization roles, six ordered transitions, refresh/read/revocation isolation")
}
