import com.altamam.app.security.CloudAuthAdapter as A
import com.altamam.app.security.CloudAuthTransport as T
import com.altamam.app.security.CloudServerConfig as C
import com.altamam.app.security.CloudSessionPreflight as S
import java.util.UUID

fun main() {
    val config = C.validate("abcdefghijklmnopqrst", "sb_publishable_0123456789abcdef0123456789")!!
    fun id(n: Long) = UUID(0, n)
    val user = id(1)
    val org = id(2)
    val allowed = id(3)
    val restricted = id(4)
    val foreign = id(5)
    val foreignEmployee = id(6)
    val identity = """{"id":"$user","email":"pilotroot@bingattban.com","aud":"authenticated","role":"authenticated","is_anonymous":false}"""
    val session = """{"user":$identity,"token_type":"bearer","access_token":"abc.def.ghi","refresh_token":"refresh1","expires_in":60}"""
    fun membership(role: String) = """[{"organization_id":"$org","user_id":"$user","role":"$role","active":true}]"""
    fun employee(o: UUID, e: UUID) = """[{"organization_id":"$o","id":"$e"}]"""
    fun fixture(role: S.MembershipRole = S.MembershipRole.SUPERVISOR) =
        A.EmployeeScopeFixture(org, allowed, restricted, foreign, foreignEmployee, role)
    fun reply(value: String, status: Int = 200) = T.Result.Reply(status, value.toByteArray())
    var clock = 1000L
    var requests = mutableListOf<C.AuthRequest>()
    var handler: (C.AuthRequest, ByteArray?) -> T.Result = { _, _ -> error("unexpected") }
    val a = A(config, { clock }) { req, body -> requests += req; handler(req, body) }
    fun roleName(role: S.MembershipRole) = when (role) {
        S.MembershipRole.SUPER_ADMIN -> "super_admin"
        S.MembershipRole.ADMIN -> "admin"
        S.MembershipRole.SUPERVISOR -> "supervisor"
    }
    fun setup(role: S.MembershipRole = S.MembershipRole.SUPERVISOR, bound: Boolean = true) {
        a.clear(); clock = 1000; requests.clear()
        handler = { req, _ -> reply(if (req.method == "POST") session else if (req.url.endsWith("/auth/v1/user")) identity else membership(roleName(role))) }
        val r = if (bound) a.loginForOrganization("pilotroot", "test123", org) else a.login("pilotroot", "test123")
        check(if (bound) r is A.Result.MembershipObserved else r is A.Result.Confirmed)
        requests.clear()
    }
    fun good(req: C.AuthRequest, role: S.MembershipRole): String = when {
        req.url.endsWith("/auth/v1/user") -> identity
        req.url.contains("/at_memberships?") -> membership(roleName(role))
        req.url.contains("organization_id=eq.$org&id=eq.$allowed") -> employee(org, allowed)
        req.url.contains("organization_id=eq.$org&id=eq.$restricted") ->
            if (role == S.MembershipRole.SUPERVISOR) "[]" else employee(org, restricted)
        req.url.contains("organization_id=eq.$foreign&id=eq.$foreignEmployee") -> "[]"
        else -> error("unexpected route")
    }
    fun reject(result: A.Result, reason: A.Failure) {
        check(result is A.Result.Rejected && result.reason == reason)
        check(a.confirmedUser() == null)
    }
    var n = 0
    fun test(name: String, block: () -> Unit) { block(); n++; println("PASS $name") }
    test("typed GET and strict response distinguish empty from malformed") {
        val r = config.employeeIdentityRequest(org, allowed, "abc.def.ghi")!!
        check(r.method == "GET" && !r.needsBody && !r.followRedirects)
        check(r.url == "https://abcdefghijklmnopqrst.supabase.co/rest/v1/at_employees?select=organization_id,id&organization_id=eq.$org&id=eq.$allowed&limit=2")
        check(r.headers()["Authorization"] == "Bearer abc.def.ghi")
        check(config.employeeIdentityRequest(org, allowed, "bad") == null)
        check(config.employeeIdentityRequest(id(0), allowed, "abc.def.ghi") == null)
        check(S.parseEmployeeVisibility("[]".toByteArray(), org, allowed) == false)
        check(S.parseEmployeeVisibility(employee(org, allowed).toByteArray(), org, allowed) == true)
        for (bad in listOf("{}", employee(foreign, allowed), employee(org, restricted),
            employee(org, allowed).dropLast(1) + "," + employee(org, allowed).drop(1),
            """[{"organization_id":"$org","id":"$allowed","extra":true}]""",
            """[{"organization_id":"$org","id":"$allowed","id":"$allowed"}]""", "[] trailing")) {
            check(S.parseEmployeeVisibility(bad.toByteArray(), org, allowed) == null)
        }
    }
    test("all roles require correct allow deny and foreign row observations") {
        for (role in S.MembershipRole.entries) {
            setup(role)
            val buffers = mutableListOf<ByteArray>()
            handler = { req, body ->
                check(body == null && req.method == "GET" && a.confirmedUser() == null)
                check(req.headers()["Authorization"] == "Bearer abc.def.ghi")
                check(a.refresh() == A.Result.Rejected(A.Failure.BUSY))
                val bytes = good(req, role).toByteArray(); buffers += bytes; T.Result.Reply(200, bytes)
            }
            check(a.verifyEmployeeScope(fixture(role)) == A.Result.EmployeeScopeObserved(org, user, role))
            check(requests.size == 6 && requests.last().url.contains("/at_memberships?"))
            check(buffers.all { it.all { b -> b == 0.toByte() } } && a.confirmedUser() == user)
        }
    }
    test("unexpected supervisor access or missing permitted row fails closed") {
        for ((index, payload) in listOf(3 to "[]", 4 to employee(org, restricted), 5 to employee(foreign, foreignEmployee),
                4 to "{}", 5 to """[{"organization_id":"$foreign","id":"$allowed"}]""")) {
            setup()
            handler = { req, _ -> reply(if (requests.size == index) payload else good(req, S.MembershipRole.SUPERVISOR)) }
            reject(a.verifyEmployeeScope(fixture()), A.Failure.SCOPE_REJECTED)
            check(requests.size == index)
        }
    }
    test("admin must see restricted same-organization row") {
        setup(S.MembershipRole.ADMIN)
        handler = { req, _ -> reply(if (requests.size == 4) "[]" else good(req, S.MembershipRole.ADMIN)) }
        reject(a.verifyEmployeeScope(fixture(S.MembershipRole.ADMIN)), A.Failure.SCOPE_REJECTED)
        check(requests.size == 4)
    }
    test("role mismatch before and after employee observations") {
        setup()
        handler = { req, _ -> reply(if (requests.size == 2) membership("admin") else good(req, S.MembershipRole.SUPERVISOR)) }
        reject(a.verifyEmployeeScope(fixture()), A.Failure.SCOPE_REJECTED)
        check(requests.size == 2)
        setup()
        handler = { req, _ -> reply(if (requests.size == 6) membership("admin") else good(req, S.MembershipRole.SUPERVISOR)) }
        reject(a.verifyEmployeeScope(fixture()), A.Failure.SCOPE_REJECTED)
        check(requests.size == 6)
    }
    test("network failure, expiry and cancellation in employee read") {
        for (index in 3..6) {
            setup()
            handler = { req, _ -> if (requests.size == index) T.Result.Rejected(T.Failure.NETWORK)
                else reply(good(req, S.MembershipRole.SUPERVISOR)) }
            reject(a.verifyEmployeeScope(fixture()), A.Failure.TRANSPORT)
            check(requests.size == index)
            setup()
            handler = { req, _ -> if (requests.size == index) clock = 61000
                reply(good(req, S.MembershipRole.SUPERVISOR)) }
            reject(a.verifyEmployeeScope(fixture()), A.Failure.EXPIRED)
            check(requests.size == index)
            setup()
            handler = { req, _ -> if (requests.size == index) a.clear()
                reply(good(req, S.MembershipRole.SUPERVISOR)) }
            reject(a.verifyEmployeeScope(fixture()), A.Failure.CANCELLED)
            check(requests.size == index)
        }
    }
    test("invalid fixture, unbound session and no session do not send") {
        setup()
        check(a.verifyEmployeeScope(A.EmployeeScopeFixture(org, allowed, allowed, foreign, foreignEmployee,
            S.MembershipRole.SUPERVISOR)) == A.Result.Rejected(A.Failure.INVALID_INPUT))
        check(requests.isEmpty())
        setup(bound = false)
        reject(a.verifyEmployeeScope(fixture()), A.Failure.MEMBERSHIP_REJECTED)
        check(requests.isEmpty())
        reject(a.verifyEmployeeScope(fixture()), A.Failure.NO_SESSION)
        check(requests.isEmpty())
    }
    test("bounded roster GET and exact row parsing") {
        val r = config.activeRosterRequest(org, "abc.def.ghi")!!
        check(r.method == "GET" && !r.needsBody && !r.followRedirects)
        check(r.url.endsWith("&organization_id=eq.$org&active=eq.true&order=id.asc&limit=201"))
        check(config.activeRosterRequest(id(0), "abc.def.ghi") == null)
        check(config.activeRosterRequest(org, "bad") == null)
        val row = """{"organization_id":"$org","id":"$allowed","employee_code":"101","full_name":"أحمد","rank":"TEST","shift_id":"$restricted","active":true}"""
        check(S.parseActiveRoster("[$row]".toByteArray(), org)?.single()?.fullName == "أحمد")
        check(S.parseActiveRoster("[]".toByteArray(), org)?.isEmpty() == true)
        for (bad in listOf("[$row,$row]", "[$row]".replace(org.toString(), foreign.toString()),
            "[$row]".replace("true","false"), "[$row]".replace("101",""),
            "[$row] trailing", "[$row]".replace("\"rank\":\"TEST\",",""))) {
            check(S.parseActiveRoster(bad.toByteArray(), org) == null)
        }
        val overflow = (1..201).joinToString(",", "[", "]") { index ->
            row.replace(allowed.toString(), id(1000L + index).toString()).replace("\"101\"", "\"$index\"")
        }
        check(S.parseActiveRoster(overflow.toByteArray(), org) == null)
    }
    test("roster bound to fresh membership and clears rejected data") {
        val row = """[{"organization_id":"$org","id":"$allowed","employee_code":"101","full_name":"أحمد","rank":"TEST","shift_id":"$restricted","active":true}]"""
        for (role in S.MembershipRole.entries) {
            setup(role)
            val buffers = mutableListOf<ByteArray>()
            handler = { req, body ->
                check(body == null && req.method == "GET" && a.confirmedUser() == null)
                val value = if (req.url.contains("order=id.asc")) row else good(req, role)
                val bytes = value.toByteArray(); buffers += bytes; T.Result.Reply(200, bytes)
            }
            val result = a.readActiveRoster(org, role)
            check(result is A.Result.RosterObserved && result.role == role && result.employees.single().id == allowed)
            check(requests.size == 4 && buffers.all { it.all { b -> b == 0.toByte() } })
            check(!result.toString().contains("أحمد") && a.confirmedUser() == user)
        }
        setup()
        handler = { req, _ -> reply(if (requests.size == 4) membership("admin") else if (requests.size == 3) row else good(req, S.MembershipRole.SUPERVISOR)) }
        reject(a.readActiveRoster(org, S.MembershipRole.SUPERVISOR), A.Failure.MEMBERSHIP_REJECTED)
        setup()
        handler = { req, _ -> if (requests.size == 3) T.Result.Rejected(T.Failure.NETWORK) else reply(good(req, S.MembershipRole.SUPERVISOR)) }
        reject(a.readActiveRoster(org, S.MembershipRole.SUPERVISOR), A.Failure.TRANSPORT)
        setup()
        handler = { req, _ -> if (requests.size == 3) { a.clear(); reply(row) } else reply(good(req, S.MembershipRole.SUPERVISOR)) }
        reject(a.readActiveRoster(org, S.MembershipRole.SUPERVISOR), A.Failure.CANCELLED)
        setup(bound = false)
        reject(a.readActiveRoster(org, S.MembershipRole.SUPERVISOR), A.Failure.MEMBERSHIP_REJECTED)
        check(requests.isEmpty())
    }
    test("daily typed reads and exact status and attendance contract") {
        val day = java.time.LocalDate.parse("2026-12-09")
        val statusId = id(7)
        val status = """{"organization_id":"$org","id":"$statusId","name":"حاضر","symbol":"ح","color_hex":"#123456","archived":false}"""
        val entry = """{"organization_id":"$org","employee_id":"$allowed","official_date":"$day","status_id":"$statusId","revision":1}"""
        check(config.dailyRequest(org, day, "abc.def.ghi")!!.url.endsWith("official_date=eq.$day&order=employee_id.asc&limit=201"))
        check(config.dailyRequest(org, null, "abc.def.ghi")!!.url.contains("/at_statuses?"))
        check(config.dailyRequest(org, java.time.LocalDate.of(10000,1,1), "abc.def.ghi") == null)
        check(S.parseDailyStatuses("[$status]".toByteArray(), org)?.single()?.name == "حاضر")
        check(S.parseDailyAttendance("[$entry]".toByteArray(), org, day)?.single()?.revision == 1L)
        check(S.parseDailyAttendance("[]".toByteArray(), org, day)?.isEmpty() == true)
        for (bad in listOf("[$entry,$entry]", "[$entry]".replace(day.toString(),"2026-12-08"),
                "[$entry]".replace("\"revision\":1","\"revision\":0"),
                "[$entry]".replace(org.toString(),foreign.toString()))) {
            check(S.parseDailyAttendance(bad.toByteArray(),org,day) == null)
        }
        check(S.parseDailyStatuses("[$status,$status]".toByteArray(), org) == null)
        check(S.parseDailyStatuses("[$status]".replace("#123456","invalid").toByteArray(),org) == null)
        val row = """[{"organization_id":"$org","id":"$allowed","employee_code":"101","full_name":"أحمد","rank":"TEST","shift_id":"$restricted","active":true}]"""
        fun dailyReply(req: C.AuthRequest, entries: String = "[$entry]", catalog: String = "[$status]"): T.Result =
            reply(when {
                req.url.contains("/at_statuses?") -> catalog
                req.url.contains("/at_attendance?") -> entries
                req.url.contains("order=id.asc") -> row
                else -> good(req, S.MembershipRole.SUPERVISOR)
            })
        setup()
        handler = { req, _ -> dailyReply(req) }
        val result = a.readDailyBoard(org, S.MembershipRole.SUPERVISOR, day)
        check(result is A.Result.DailyBoardObserved && result.day == day &&
            result.attendance.single().statusId == statusId && result.employees.single().id == allowed)
        check(requests.size == 6 && a.confirmedUser() == user)
        setup()
        handler = { req, _ -> dailyReply(req, "[]", "[]") }
        val empty = a.readDailyBoard(org, S.MembershipRole.SUPERVISOR, day)
        check(empty is A.Result.DailyBoardObserved && empty.attendance.isEmpty() && empty.statuses.isEmpty())
        for ((entries,catalog) in listOf("[$entry]" to "[]",
                "[$entry]".replace(allowed.toString(),restricted.toString()) to "[$status]")) {
            setup()
            handler = { req, _ -> dailyReply(req, entries, catalog) }
            reject(a.readDailyBoard(org, S.MembershipRole.SUPERVISOR, day), A.Failure.SCOPE_REJECTED)
            check(requests.size == 5)
        }
        setup()
        handler = { req, _ -> if (requests.size == 6) reply(membership("admin")) else dailyReply(req) }
        reject(a.readDailyBoard(org, S.MembershipRole.SUPERVISOR, day), A.Failure.MEMBERSHIP_REJECTED)
        setup()
        handler = { req, _ -> if (requests.size == 4) T.Result.Rejected(T.Failure.NETWORK) else dailyReply(req) }
        reject(a.readDailyBoard(org, S.MembershipRole.SUPERVISOR, day), A.Failure.TRANSPORT)
    }
    println("PASS cloud employee RLS acceptance: $n cases")
}
