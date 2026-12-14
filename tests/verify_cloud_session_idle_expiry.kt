import com.altamam.app.security.CloudAuthAdapter as A
import com.altamam.app.security.CloudAuthTransport as T
import com.altamam.app.security.CloudServerConfig as C
import java.util.UUID

fun main() {
    val config = C.validate("abcdefghijklmnopqrst", "sb_publishable_0123456789abcdef0123456789")!!
    val id = "11111111-2222-3333-4444-555555555555"
    val other = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
    val email = "ahmed@bingattban.com"
    fun user(uid: String = id) = """{"id":"$uid","email":"$email","is_anonymous":false,"role":"authenticated","aud":"authenticated","user_metadata":{"role":"super_admin"}}"""
    fun session(uid: String = id, refresh: String = "refresh1", expiry: Int = 60) = """{"user":${user(uid)},"token_type":"bearer","access_token":"abc.def.ghi","refresh_token":"$refresh","expires_in":$expiry}"""
    fun reply(s: String) = T.Result.Reply(200, s.toByteArray())
    var n = 0
    fun test(label: String, block: () -> Unit) { block(); n++; println("PASS $label") }
    var clock = 1000L
    var calls = 0
    var handler: (C.AuthRequest, ByteArray?) -> T.Result = { _, _ -> error("unexpected") }
    val adapter = A(config, { clock }) { req, body -> calls++; handler(req, body) }
    fun good(req: C.AuthRequest, body: ByteArray?): T.Result = if (req.method == "GET") {
        check(req.headers()["Authorization"] == "Bearer abc.def.ghi" && body == null)
        reply(user())
    } else reply(session())
    fun reset() { adapter.clear(); calls = 0; clock = 1000; handler = ::good }
    fun login() = adapter.login("Ahmed", "abc123")
    fun failed(r: A.Result, reason: A.Failure) { check(r is A.Result.Rejected && r.reason == reason) { r.toString() }; check(adapter.confirmedUser() == null) }
    test("idle lifetime expires exactly at monotonic deadline without network") {
        reset(); check(adapter.confirmedSessionRemainingMs() == null)
        check(login() is A.Result.Confirmed)
        check(adapter.confirmedSessionRemainingMs() == 60000L)
        clock = 60999
        check(adapter.confirmedSessionRemainingMs() == 1L)
        clock = 61000
        check(adapter.confirmedSessionRemainingMs() == null && adapter.confirmedUser() == null)
        check(calls == 2)
        failed(adapter.refresh(), A.Failure.NO_SESSION); check(calls == 2)
    }
    test("idle lifetime does not expose pending sessions and cannot renew through revalidation") {
        reset()
        handler = { req, body ->
            check(adapter.confirmedSessionRemainingMs() == null)
            good(req, body)
        }
        check(login() is A.Result.Confirmed)
        clock = 5000
        check(adapter.revalidate() is A.Result.Confirmed)
        check(adapter.confirmedSessionRemainingMs() == 56000L)
        clock = 4999
        check(adapter.confirmedSessionRemainingMs() == null)
        failed(adapter.refresh(), A.Failure.NO_SESSION)
        check(calls == 3)
    }
    test("idle lifetime follows a verified refresh and is discarded on clear") {
        reset(); check(login() is A.Result.Confirmed)
        clock = 30000
        check(adapter.refresh() is A.Result.Confirmed)
        check(adapter.confirmedSessionRemainingMs() == 60000L)
        clock = 61000
        check(adapter.confirmedSessionRemainingMs() == 29000L)
        adapter.clear()
        check(adapter.confirmedSessionRemainingMs() == null && calls == 4)
    }
    check(n == 3)
    println("PASS: $n independent idle session lifetime cases")
}
