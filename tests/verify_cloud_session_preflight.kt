import com.altamam.app.security.CloudSessionPreflight as P
import com.altamam.app.security.CloudRefreshGuard
import java.util.UUID

fun main() {
    var passed = 0
    fun test(name: String, block: () -> Unit) { block(); passed++; println("PASS $name") }
    val email = "ahmed@bingattban.com"
    val id = "11111111-2222-3333-4444-555555555555"
    val other = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
    fun user(uid: String = id, mail: String = email) = """{"id":"$uid","email":"$mail","is_anonymous":false,"role":"authenticated","aud":"authenticated","user_metadata":{"role":"super_admin","name":"أحمد"}}"""
    fun response(uid: String = id, mail: String = email, access: String = "aaa.bbb.ccc", refresh: String = "refresh123", expiry: String = "3600", kind: String = "bearer") =
        """{"access_token":"$access","refresh_token":"$refresh","expires_in":$expiry,"token_type":"$kind","user":${user(uid,mail)}}"""
    fun parse(raw: String = response(), start: Long = 1000, end: Long = 2000, expected: UUID? = null) = P.parseSession(raw.toByteArray(), email, start, end, expected)
    val valid = response()
    val candidate = parse()!!
    test("valid candidate and conservative expiry") { check(candidate.userId.toString() == id); check(candidate.expiresAtElapsedMs == 3601000L); check(candidate.usableAt(3600999)); check(!candidate.usableAt(3601000)); check(!candidate.usableAt(999)); check(!candidate.toString().contains("refresh123")) }
    test("current user identity matches") { check(P.matchesCurrentUser(user().toByteArray(), candidate)); check(!P.matchesCurrentUser(user(other).toByteArray(), candidate)); check(!P.matchesCurrentUser(user(mail="other@bingattban.com").toByteArray(), candidate)) }
    val invalid = listOf("", "[]", "null", valid + "{}", valid.dropLast(1), valid.replace("\"expires_in\":3600", "\"expires_in\":\"3600\""), response(expiry="0"), response(expiry="-1"), response(expiry="86401"), response(expiry="1.0"), response(expiry="1e3"), response(expiry="03600"), response(expiry="9223372036854775808"), response(access="aaa"), response(access="aaa.bbb.ccc\\n"), response(refresh=""), response(refresh="bad token"), response(kind="basic"), response(uid="1-2-3-4-5"), response(uid="00000000-0000-0000-0000-000000000000"), response(mail="other@bingattban.com"), valid.replace("\"access_token\":", "\"access_token\":null,\"access_token\":"), valid.replace("\"access_token\":", "\"access_\\u0074oken\":null,\"access_token\":"), valid.replace("\"role\":\"super_admin\"", "\"role\":null,\"role\":\"super_admin\""), valid.dropLast(1) + ",}", valid.dropLast(1) + ",\"extra\":" + "[".repeat(40) + "0" + "]".repeat(40) + "}", valid.dropLast(1) + ",\"extra\":\"\\uD800\"}", valid.dropLast(1) + ",\"extra\":\"\\q\"}")
    invalid.forEachIndexed { index, raw -> test("reject malformed or mismatched response $index") { check(parse(raw) == null) } }
    test("permanent authenticated account required in both auth responses") {
        val invalidUsers = listOf(
            user().replace("\"is_anonymous\":false,", ""),
            user().replace("\"is_anonymous\":false", "\"is_anonymous\":true"),
            user().replace("\"is_anonymous\":false", "\"is_anonymous\":null"),
            user().replace("\"is_anonymous\":false", "\"is_anonymous\":\"false\""),
            user().replace("\"role\":\"authenticated\",", ""),
            user().replace("\"role\":\"authenticated\"", "\"role\":\"service_role\""),
            user().replace("\"role\":\"authenticated\"", "\"role\":null"),
            user().replace("\"aud\":\"authenticated\",", ""),
            user().replace("\"aud\":\"authenticated\"", "\"aud\":\"anon\""),
            user().replace("\"aud\":\"authenticated\"", "\"aud\":[\"authenticated\"]"),
            user().replace("\"is_anonymous\":false,", "").replace("\"user_metadata\":{", "\"user_metadata\":{\"is_anonymous\":false,")
        )
        for (bad in invalidUsers) {
            check(parse(valid.replace(user(), bad)) == null)
            check(!P.matchesCurrentUser(bad.toByteArray(), candidate))
        }
    }
    test("reject invalid UTF8") { check(P.parseSession(byteArrayOf(0xc3.toByte(), 0x28), email, 1000, 2000) == null) }
    test("reject oversized payload") { check(parse(valid + " ".repeat(256*1024)) == null) }
    test("reject expired in transit") { check(parse(response(expiry="1")) == null) }
    test("reject reversed or overflowing monotonic time") { check(parse(start=2000,end=1000) == null); check(parse(start=Long.MAX_VALUE-100,end=Long.MAX_VALUE) == null) }
    test("accept nested unknown metadata and escapes") { check(parse(valid.dropLast(1)+",\"other\":[true,null,false,1.2e-3,{\"emoji\":\"\\uD83D\\uDE00\"}]}") != null) }
    test("refresh identity binding") { check(parse(expected=candidate.userId) != null); check(parse(response(other), expected=candidate.userId) == null) }
    val guard = CloudRefreshGuard()
    test("single flight refresh and atomic rotation") {
        guard.replace(candidate); val ticket = guard.begin()!!; check(guard.begin()==null); check(guard.snapshot(2000)==null)
        val next = parse(response(refresh="next123"), 3000, 4000)!!
        check(guard.complete(ticket,next,4000)); check(guard.snapshot(4000) === next); check(!guard.complete(ticket,candidate,4000))
    }
    test("clear invalidates late reply") { val ticket=guard.begin()!!; guard.replace(null); check(!guard.complete(ticket,candidate,4000)); check(guard.snapshot(4000)==null) }
    test("replacement invalidates old ticket") { guard.replace(candidate); val ticket=guard.begin()!!; val next=parse(response(other))!!; guard.replace(next); check(!guard.complete(ticket,candidate,4000)); check(guard.snapshot(4000)===next) }
    test("ambiguous rotation fails closed") { guard.replace(candidate); val ticket=guard.begin()!!; check(!guard.complete(ticket,null,4000)); check(guard.begin()==null) }
    test("wrong identity rotation fails closed") { guard.replace(candidate); val ticket=guard.begin()!!; check(!guard.complete(ticket,parse(response(other)),4000)); check(guard.snapshot(4000)==null) }
    test("expired response and snapshot rejected") { guard.replace(candidate); check(guard.snapshot(3601000)==null); val ticket=guard.begin()!!; check(!guard.complete(ticket,candidate,3601000)) }
    println("Cloud session preflight: $passed cases passed")
}
