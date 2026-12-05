import com.altamam.app.security.CloudAuthAdapter as A
import com.altamam.app.security.CloudAuthTransport as T
import com.altamam.app.security.CloudServerConfig as C
import com.altamam.app.security.CloudSessionPreflight as S
import java.util.UUID

fun main() {
    val ref = "abcdefghijklmnopqrst"
    val config = C.validate(ref, "sb_publishable_0123456789abcdef0123456789")!!
    val userId = UUID.fromString("11111111-2222-3333-4444-555555555555")
    val org = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
    val other = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeef")
    val user = """{"id":"$userId","email":"ahmed@bingattban.com","role":"authenticated","aud":"authenticated","is_anonymous":false,"user_metadata":{"role":"super_admin"}}"""
    val session = """{"user":$user,"token_type":"bearer","access_token":"abc.def.ghi","refresh_token":"refresh1","expires_in":60}"""
    fun row(role: String = "supervisor", organization: UUID = org, uid: UUID = userId, active: String = "true") =
        """{"organization_id":"$organization","user_id":"$uid","role":"$role","active":$active}"""
    fun array(value: String = row()) = "[" + value + "]"
    fun response(text: String, status: Int = 200) = T.Result.Reply(status, text.toByteArray())
    var clock = 1000L
    var calls = 0
    var handler: (C.AuthRequest, ByteArray?) -> T.Result = { _, _ -> error("unexpected") }
    val a = A(config, { clock }) { request, body -> calls++; handler(request, body) }
    fun reset() {
        a.clear(); clock = 1000; calls = 0
        handler = { request, _ -> response(if (request.method == "POST") session else user) }
        check(a.login("ahmed", "abc123") is A.Result.Confirmed)
    }
    fun reject(result: A.Result, failure: A.Failure) {
        check(result is A.Result.Rejected && result.reason == failure)
        check(a.confirmedUser() == null)
    }
    var n = 0
    fun test(name: String, block: () -> Unit) { block(); n++; println("PASS $name") }
    test("fixed membership route and token") {
        val request = config.membershipRequest(org, userId, "abc.def.ghi")!!
        check(request.method == "GET" && !request.needsBody && !request.followRedirects)
        check(request.url == "https://$ref.supabase.co/rest/v1/at_memberships?select=organization_id,user_id,role,active&organization_id=eq.$org&user_id=eq.$userId&limit=2")
        check(request.headers()["Authorization"] == "Bearer abc.def.ghi")
        check(config.membershipRequest(UUID(0, 0), userId, "abc.def.ghi") == null)
        check(config.membershipRequest(org, UUID(0, 0), "abc.def.ghi") == null)
        check(config.membershipRequest(org, userId, "invalid") == null)
    }
    test("all three observed roles come from the membership row") {
        for ((role, expected) in listOf("super_admin" to S.MembershipRole.SUPER_ADMIN,
            "admin" to S.MembershipRole.ADMIN, "supervisor" to S.MembershipRole.SUPERVISOR)) {
            reset()
            val bytes = array(row(role)).toByteArray()
            handler = { request, body ->
                check(body == null && a.confirmedUser() == null)
                if (request.url.endsWith("/auth/v1/user")) response(user)
                else {
                    check(request.url.contains("organization_id=eq.$org&user_id=eq.$userId"))
                    T.Result.Reply(200, bytes)
                }
            }
            check(a.readMembership(org) == A.Result.MembershipObserved(org, userId, expected))
            check(calls == 4 && bytes.all { it == 0.toByte() } && a.confirmedUser() == userId)
        }
    }
    test("strict membership row rejects absent duplicate mismatched inactive or extra fields") {
        val bad = listOf("[]", array(row() + "," + row()), array(row(organization=other)),
            array(row(uid=other)), array(row(active="false")), array(row(active="\"true\"")),
            array(row("owner")), row(), array(row().dropLast(1) + ",\"extra\":1}"),
            array(row().dropLast(1) + ",\"role\":\"admin\"}"), array() + " trailing")
        for (value in bad) {
            reset()
            handler = { req, _ -> response(if (req.url.endsWith("/auth/v1/user")) user else value) }
            reject(a.readMembership(org), A.Failure.MEMBERSHIP_REJECTED)
            check(calls == 4)
        }
    }
    test("network loss or server rejection invalidates session without fallback") {
        for (failure in listOf(T.Failure.NETWORK, T.Failure.TIMEOUT, T.Failure.HTTP_REJECTED)) {
            reset()
            handler = { req, _ -> if (req.url.endsWith("/auth/v1/user")) response(user)
                else T.Result.Rejected(failure) }
            reject(a.readMembership(org), A.Failure.TRANSPORT)
            reject(a.readMembership(org), A.Failure.NO_SESSION)
            check(calls == 4)
        }
    }
    test("fresh identity mismatch prevents membership request") {
        reset()
        handler = { _, _ -> response(user.replace(userId.toString(), other.toString())) }
        reject(a.readMembership(org), A.Failure.IDENTITY_MISMATCH)
        check(calls == 3)
    }
    test("expiry during membership observation") {
        reset()
        handler = { req, _ -> if (req.url.endsWith("/auth/v1/user")) response(user)
            else { clock = 61000; response(array()) } }
        reject(a.readMembership(org), A.Failure.EXPIRED)
    }
    test("clear during identity verification prevents next request") {
        reset()
        handler = { _, _ -> a.clear(); response(user) }
        reject(a.readMembership(org), A.Failure.CANCELLED)
        check(calls == 3)
    }
    test("clear during membership reply rejects late result") {
        reset()
        handler = { req, _ -> if (req.url.endsWith("/auth/v1/user")) response(user)
            else { a.clear(); response(array()) } }
        reject(a.readMembership(org), A.Failure.CANCELLED)
        check(calls == 4)
    }
    test("single flight blocks overlapping actions") {
        reset()
        handler = { req, _ ->
            check(a.readMembership(org) == A.Result.Rejected(A.Failure.BUSY))
            check(a.refresh() == A.Result.Rejected(A.Failure.BUSY))
            response(if (req.url.endsWith("/auth/v1/user")) user else array())
        }
        check(a.readMembership(org) is A.Result.MembershipObserved)
    }
    test("no session or zero organization never sends") {
        a.clear(); calls = 0
        reject(a.readMembership(org), A.Failure.NO_SESSION)
        reject(a.readMembership(UUID(0, 0)), A.Failure.INVALID_INPUT)
        check(calls == 0)
    }
    fun prepareLogin() {
        a.clear(); clock = 1000; calls = 0
    }
    test("organization sign-in publishes no intermediate identity") {
        for ((role, expected) in listOf("super_admin" to S.MembershipRole.SUPER_ADMIN,
            "admin" to S.MembershipRole.ADMIN, "supervisor" to S.MembershipRole.SUPERVISOR)) {
            prepareLogin()
            val bytes = array(row(role)).toByteArray()
            handler = { req, body ->
                check(a.confirmedUser() == null)
                check(a.refresh() == A.Result.Rejected(A.Failure.BUSY))
                when (calls) {
                    1 -> { check(req.method == "POST" && body != null); response(session) }
                    2 -> { check(req.url.endsWith("/auth/v1/user") && body == null); response(user) }
                    3 -> { check(req.method == "GET" && body == null)
                        check(req.url.contains("organization_id=eq.$org&user_id=eq.$userId"))
                        check(req.headers()["Authorization"] == "Bearer abc.def.ghi")
                        T.Result.Reply(200, bytes) }
                    else -> error("unexpected request")
                }
            }
            check(a.loginForOrganization("ahmed", "abc123", org) == A.Result.MembershipObserved(org, userId, expected))
            check(calls == 3 && a.confirmedUser() == userId && bytes.all { it == 0.toByte() })
        }
    }
    test("organization sign-in rejects missing inactive mismatched or duplicate membership") {
        for (value in listOf("[]", array(row(active="false")), array(row(organization=other)), array(row(uid=other)),
            array(row()+","+row()), array(row("owner")))) {
            prepareLogin()
            handler = { req, _ -> response(if (req.method == "POST") session
                else if (req.url.endsWith("/auth/v1/user")) user else value) }
            reject(a.loginForOrganization("ahmed", "abc123", org), A.Failure.MEMBERSHIP_REJECTED)
            check(calls == 3)
            reject(a.readMembership(org), A.Failure.NO_SESSION)
            check(calls == 3)
        }
    }
    test("organization sign-in identity mismatch stops before membership") {
        prepareLogin()
        handler = { req, _ -> response(if (req.method == "POST") session else user.replace(userId.toString(), other.toString())) }
        reject(a.loginForOrganization("ahmed", "abc123", org), A.Failure.IDENTITY_MISMATCH)
        check(calls == 2)
    }
    test("organization sign-in membership transport error leaves no session") {
        prepareLogin()
        handler = { req, _ -> if (req.method == "POST") response(session)
            else if (req.url.endsWith("/auth/v1/user")) response(user)
            else T.Result.Rejected(T.Failure.NETWORK) }
        reject(a.loginForOrganization("ahmed", "abc123", org), A.Failure.TRANSPORT)
        check(calls == 3)
    }
    test("organization sign-in expired or backwards clock during membership") {
        for (badClock in listOf(61000L, 999L)) {
            prepareLogin()
            handler = { req, _ -> if (req.method == "POST") response(session)
                else if (req.url.endsWith("/auth/v1/user")) response(user)
                else { clock = badClock; response(array()) } }
            reject(a.loginForOrganization("ahmed", "abc123", org), A.Failure.EXPIRED)
            check(calls == 3)
        }
    }
    test("organization sign-in cancellation never publishes a late result") {
        for (cancelAt in listOf(2, 3)) {
            prepareLogin()
            handler = { req, _ ->
                if (calls == cancelAt) a.clear()
                response(if (req.method == "POST") session else if (req.url.endsWith("/auth/v1/user")) user else array())
            }
            reject(a.loginForOrganization("ahmed", "abc123", org), A.Failure.CANCELLED)
            check(calls == cancelAt)
        }
    }
    test("organization sign-in rejects zero organization without transport") {
        prepareLogin()
        handler = { _, _ -> error("unexpected request") }
        reject(a.loginForOrganization("ahmed", "abc123", UUID(0, 0)), A.Failure.INVALID_INPUT)
        check(calls == 0)
    }
    test("organization sign-in remains disconnected by default") {
        val disconnected = A(config, { 1000L })
        val result = disconnected.loginForOrganization("ahmed", "abc123", org)
        check(result is A.Result.Rejected && result.reason == A.Failure.TRANSPORT &&
            result.transport == T.Failure.LINK_NOT_APPROVED)
        check(disconnected.confirmedUser() == null)
    }
    println("Cloud Android membership observation: $n cases passed")
}
