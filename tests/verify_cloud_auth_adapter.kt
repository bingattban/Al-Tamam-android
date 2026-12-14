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
    test("default adapter refuses live linkage even with valid config") {
        val held = A(config, { clock })
        check(held.login("ahmed", "abc123") == A.Result.Rejected(A.Failure.TRANSPORT, T.Failure.LINK_NOT_APPROVED))
        check(held.confirmedUser() == null)
        check(held.refresh() == A.Result.Rejected(A.Failure.NO_SESSION))
        check(held.logout() == A.Result.Rejected(A.Failure.NO_SESSION))
    }
    test("login confirms only after server identity") {
        reset(); var sent: ByteArray? = null
        handler = { req, body -> if (req.method == "POST") {
            sent = body; check(body!!.decodeToString() == """{"email":"$email","password":"abc123"}"""); check(req.headers()["Authorization"] == null)
        } else check(adapter.confirmedUser() == null); good(req, body) }
        check(login() == A.Result.Confirmed(UUID.fromString(id))); check(calls == 2); check(sent!!.all { it == 0.toByte() }); check(adapter.confirmedUser().toString() == id)
    }
    test("escaped password encoded exactly") { reset(); handler = { req, body -> if (body != null) check(body.decodeToString() == """{"email":"$email","password":"a\"\\\u000aب"}"""); good(req, body) }; check(adapter.login("ahmed", "a\"\\\nب") is A.Result.Confirmed) }
    test("invalid username and malformed password never send") { reset(); failed(adapter.login("a@b.com","abc123"), A.Failure.INVALID_INPUT); failed(adapter.login("ahmed","\uD800"),A.Failure.INVALID_INPUT); check(calls == 0) }
    test("HTTP success with malformed token reply is not login") { reset(); handler = { _, _ -> reply("{}") }; failed(login(),A.Failure.INVALID_RESPONSE); check(calls == 1) }
    test("mismatched current user fails closed") { reset(); handler = { req, _ -> reply(if(req.method == "GET") user(other) else session()) }; failed(login(),A.Failure.IDENTITY_MISMATCH); check(calls == 2) }
    test("server rejection does not retry") { reset(); handler = { _, _ -> T.Result.Rejected(T.Failure.HTTP_REJECTED,401) }; failed(login(),A.Failure.TRANSPORT); check(calls == 1) }
    test("expiry while verifying identity") { reset(); handler = { req, _ -> if(req.method == "GET") { clock = 61000; reply(user()) } else reply(session()) }; failed(login(),A.Failure.EXPIRED) }
    test("refresh rotates same user and rechecks identity") { reset(); check(login() is A.Result.Confirmed); handler = { req, body -> if (req.method == "POST") { check(req.url.endsWith("grant_type=refresh_token")); check(body!!.decodeToString() == """{"refresh_token":"refresh1"}"""); reply(session(refresh="refresh2")) } else reply(user()) }; check(adapter.refresh() is A.Result.Confirmed); check(calls == 4) }
    test("refresh cannot change identity") { reset(); check(login() is A.Result.Confirmed); handler = { _, _ -> reply(session(other)) }; failed(adapter.refresh(),A.Failure.INVALID_RESPONSE); check(calls == 3); failed(adapter.refresh(),A.Failure.NO_SESSION) }
    test("ambiguous refresh discards session without retry") { reset(); check(login() is A.Result.Confirmed); handler = { _, _ -> T.Result.Rejected(T.Failure.TIMEOUT) }; failed(adapter.refresh(),A.Failure.TRANSPORT); failed(adapter.refresh(),A.Failure.NO_SESSION); check(calls == 3) }
    test("single flight and clear invalidate late response") { reset(); handler = { req, body -> if(req.method == "POST") { check(adapter.refresh() == A.Result.Rejected(A.Failure.BUSY)); adapter.clear(); check(adapter.login("ahmed","abc123") == A.Result.Rejected(A.Failure.BUSY)) }; good(req, body) }; failed(login(),A.Failure.CANCELLED); check(calls == 1); handler = ::good; check(login() is A.Result.Confirmed) }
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
    test("expired local identity is not exposed") { reset(); check(login() is A.Result.Confirmed); clock = 61000; check(adapter.confirmedUser() == null); adapter.clear(); failed(adapter.refresh(),A.Failure.NO_SESSION) }
    test("unexpected exception releases single flight and redacts") { reset(); handler = { _, _ -> error("secret") }; val r = login(); failed(r,A.Failure.INVALID_RESPONSE); check(!r.toString().contains("secret")); handler = ::good; check(login() is A.Result.Confirmed) }
    test("logout invalidates before network and uses local scope") {
        reset(); check(login() is A.Result.Confirmed)
        handler = { req, body ->
            check(req.url.endsWith("/auth/v1/logout?scope=local") && req.method == "POST" && body == null)
            check(req.headers()["Authorization"] == "Bearer abc.def.ghi")
            check(adapter.confirmedUser() == null)
            check(adapter.refresh() == A.Result.Rejected(A.Failure.BUSY))
            T.Result.Reply(204, ByteArray(0))
        }
        check(adapter.logout() == A.Result.RemoteLogoutAccepted); check(adapter.confirmedUser() == null)
        failed(adapter.refresh(), A.Failure.NO_SESSION); check(calls == 3)
    }
    test("logout timeout never restores session") { reset(); check(login() is A.Result.Confirmed); handler = { _, _ -> T.Result.Rejected(T.Failure.TIMEOUT) }; failed(adapter.logout(),A.Failure.TRANSPORT); failed(adapter.logout(),A.Failure.NO_SESSION); check(calls == 3) }
    test("logout rejects unexpected success") { reset(); check(login() is A.Result.Confirmed); handler = { _, _ -> reply("{}") }; failed(adapter.logout(),A.Failure.INVALID_RESPONSE) }
    test("expired logout does not send") { reset(); check(login() is A.Result.Confirmed); clock=61000; failed(adapter.logout(),A.Failure.EXPIRED); check(calls==2) }
    test("logout during login cancels late result") { reset(); handler = { req, body -> if(req.method=="POST") check(adapter.logout()==A.Result.Rejected(A.Failure.BUSY)); good(req,body) }; failed(login(),A.Failure.CANCELLED); check(calls == 1) }
    test("logout with no session never sends") { reset(); failed(adapter.logout(),A.Failure.NO_SESSION); check(calls==0) }
    test("clear during refresh avoids follow-up identity request") {
        reset(); check(login() is A.Result.Confirmed)
        handler = { req, _ -> check(req.method == "POST"); adapter.clear(); reply(session(refresh="refresh2")) }
        failed(adapter.refresh(), A.Failure.CANCELLED); check(calls == 3)
    }
    test("clear during identity response rejects late confirmation") {
        reset(); handler = { req, body -> if (req.method == "GET") adapter.clear(); good(req, body) }
        failed(login(), A.Failure.CANCELLED); check(calls == 2)
    }
    test("anonymous login reply rejected without requesting current user") {
        reset(); handler = { _, _ -> reply(session().replace("\"is_anonymous\":false", "\"is_anonymous\":true")) }
        failed(login(), A.Failure.INVALID_RESPONSE); check(calls == 1)
    }
    test("current user with unexpected audience cannot confirm identity") {
        reset(); handler = { req, _ -> reply(if (req.method == "GET") user().replace("\"aud\":\"authenticated\"", "\"aud\":\"anon\"") else session()) }
        failed(login(), A.Failure.IDENTITY_MISMATCH); check(calls == 2)
    }
    test("refresh with missing permanent account proof invalidates session") {
        reset(); check(login() is A.Result.Confirmed)
        handler = { _, _ -> reply(session().replace("\"is_anonymous\":false,", "")) }
        failed(adapter.refresh(), A.Failure.INVALID_RESPONSE); check(calls == 3)
        failed(adapter.refresh(), A.Failure.NO_SESSION); check(calls == 3)
    }
    test("fresh revalidation checks the same bearer without refresh or password") {
        reset(); check(login() is A.Result.Confirmed); clock = 2000
        val bytes = user().toByteArray()
        handler = { req, body ->
            check(req.method == "GET" && req.url.endsWith("/auth/v1/user") && body == null)
            check(req.headers()["Authorization"] == "Bearer abc.def.ghi")
            check(adapter.confirmedUser() == null)
            check(adapter.revalidate() == A.Result.Rejected(A.Failure.BUSY))
            T.Result.Reply(200, bytes)
        }
        check(adapter.revalidate() == A.Result.Confirmed(UUID.fromString(id)))
        check(calls == 3 && bytes.all { it == 0.toByte() })
        check(adapter.confirmedUser().toString() == id)
    }
    test("revalidation without a session or after expiry sends nothing") {
        reset(); failed(adapter.revalidate(), A.Failure.NO_SESSION); check(calls == 0)
        check(login() is A.Result.Confirmed); clock = 61000
        failed(adapter.revalidate(), A.Failure.EXPIRED); check(calls == 2)
        failed(adapter.refresh(), A.Failure.NO_SESSION)
    }
    test("revalidation rejects revoked or unreachable identity and never retries") {
        for (reason in listOf(T.Failure.HTTP_REJECTED, T.Failure.TIMEOUT, T.Failure.TLS, T.Failure.NETWORK)) {
            reset(); check(login() is A.Result.Confirmed)
            handler = { _, _ -> T.Result.Rejected(reason, if (reason == T.Failure.HTTP_REJECTED) 401 else null) }
            failed(adapter.revalidate(), A.Failure.TRANSPORT); check(calls == 3)
            failed(adapter.revalidate(), A.Failure.NO_SESSION); failed(adapter.refresh(), A.Failure.NO_SESSION); check(calls == 3)
        }
    }
    test("revalidation rejects other identities and malformed replies") {
        for ((status, body) in listOf(200 to user(other), 200 to "{}", 200 to user().replace("false", "true"), 201 to user())) {
            reset(); check(login() is A.Result.Confirmed)
            val bytes = body.toByteArray(); handler = { _, _ -> T.Result.Reply(status, bytes) }
            failed(adapter.revalidate(), A.Failure.IDENTITY_MISMATCH)
            check(calls == 3 && bytes.all { it == 0.toByte() })
        }
    }
    test("revalidation cannot extend the original token lifetime") {
        reset(); check(login() is A.Result.Confirmed); clock = 60000
        check(adapter.revalidate() is A.Result.Confirmed); clock = 61000
        check(adapter.confirmedUser() == null); failed(adapter.revalidate(), A.Failure.EXPIRED); check(calls == 3)
    }
    test("expiration during revalidation rejects the reply") {
        reset(); check(login() is A.Result.Confirmed); clock = 60000
        handler = { _, _ -> clock = 61000; reply(user()) }
        failed(adapter.revalidate(), A.Failure.EXPIRED); check(calls == 3)
    }
    test("clock regression during revalidation rejects the reply") {
        reset(); check(login() is A.Result.Confirmed); clock = 3000
        handler = { _, _ -> clock = 2000; reply(user()) }
        failed(adapter.revalidate(), A.Failure.EXPIRED); check(calls == 3)
    }
    test("clock regression behind last verification discards cached identity") {
        reset(); check(login() is A.Result.Confirmed); clock = 4000
        check(adapter.revalidate() is A.Result.Confirmed); clock = 3000
        check(adapter.confirmedUser() == null); failed(adapter.refresh(), A.Failure.NO_SESSION); check(calls == 3)
    }
    test("clock regression blocks refresh and logout without I/O") {
        for (op in listOf(adapter::refresh, adapter::logout, adapter::revalidate)) {
            reset(); check(login() is A.Result.Confirmed); clock = 4000
            check(adapter.revalidate() is A.Result.Confirmed); clock = 3000
            failed(op(), A.Failure.EXPIRED); check(calls == 3)
        }
    }
    test("late revalidation after concurrent logout never restores identity") {
        reset(); check(login() is A.Result.Confirmed)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            handler = { _, _ -> entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS)); reply(user()) }
            val pending = pool.submit<A.Result> { adapter.revalidate() }
            check(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            check(adapter.confirmedUser() == null)
            check(adapter.login("ahmed", "abc123") == A.Result.Rejected(A.Failure.BUSY))
            check(adapter.logout() == A.Result.Rejected(A.Failure.BUSY))
            release.countDown(); failed(pending.get(5, java.util.concurrent.TimeUnit.SECONDS), A.Failure.CANCELLED)
            check(calls == 3); handler = ::good; check(login() is A.Result.Confirmed)
        } finally { release.countDown(); pool.shutdownNow() }
    }
    test("revalidation exception discards identity and releases operation") {
        reset(); check(login() is A.Result.Confirmed)
        handler = { _, _ -> error("private-value") }
        val result = adapter.revalidate(); failed(result, A.Failure.INVALID_RESPONSE)
        check(!result.toString().contains("private-value")); handler = ::good; check(login() is A.Result.Confirmed)
    }
    println("Cloud auth adapter: $n cases passed")
}
