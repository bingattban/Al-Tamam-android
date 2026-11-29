import com.altamam.app.security.CloudAuthTransport as Transport
import com.altamam.app.security.CloudServerConfig as Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

private class FakeHttps(url: URL) : HttpsURLConnection(url) {
    var status = 200
    var data = "{\"access_token\":\"test-only\"}".toByteArray()
    var mime = "application/json; charset=utf-8"
    var encoding: String? = null
    var length = -1L
    var failure: IOException? = null
    var disconnected = false
    var reads = 0
    val written = ByteArrayOutputStream()
    override fun getResponseCode(): Int { failure?.let { throw it }; return status }
    override fun getContentType() = mime
    override fun getContentEncoding() = encoding
    override fun getContentLengthLong() = length
    override fun getInputStream(): ByteArrayInputStream { reads++; return ByteArrayInputStream(data) }
    override fun getOutputStream() = written
    override fun disconnect() { disconnected = true }
    override fun usingProxy() = false
    override fun connect() {}
    override fun getCipherSuite() = "test"
    override fun getLocalCertificates(): Array<Certificate>? = null
    override fun getServerCertificates(): Array<Certificate>? = null
}

fun main() {
    val key = "sb_publishable_0123456789abcdef0123456789"
    val config = Config.validate("abcdefghijklmnopqrst", key)!!
    val token = "abc.def.ghi"
    val login = config.authRequest(Config.AuthRoute.PASSWORD)!!
    val user = config.authRequest(Config.AuthRoute.CURRENT_USER, token)!!
    val refresh = config.authRequest(Config.AuthRoute.REFRESH)!!
    val logout = config.authRequest(Config.AuthRoute.LOCAL_LOGOUT, token)!!
    val body = "{\"email\":\"abc@bingattban.com\",\"password\":\"test-only\"}".toByteArray()
    var count = 0
    fun test(label: String, block: () -> Unit) { block(); count++; println("PASS $label") }
    fun fake(req: Config.AuthRequest = login, setup: FakeHttps.() -> Unit = {}): FakeHttps = FakeHttps(URL(req.url)).apply(setup)
    fun run(req: Config.AuthRequest, conn: FakeHttps, payload: ByteArray? = null) = Transport { conn }.execute(req, payload)
    fun reject(result: Transport.Result, reason: Transport.Failure, status: Int? = null) {
        check(result == Transport.Result.Rejected(reason, status)) { result.toString() }
    }
    test("default transport blocks all auth routes before connection") {
        val transport = Transport()
        for ((req, payload) in listOf(login to body, refresh to body, user to null, logout to null)) {
            reject(transport.execute(req, payload), Transport.Failure.LINK_NOT_APPROVED)
        }
    }
    test("password request transport, headers, timeouts, redaction") {
        val c = fake(); val reply = run(login,c,body) as Transport.Result.Reply
        check(c.written.toByteArray().contentEquals(body)); check(c.requestMethod == "POST")
        check(c.getRequestProperty("apikey") == key && c.getRequestProperty("Authorization") == null)
        check(!c.instanceFollowRedirects && !c.useCaches && c.connectTimeout == 10000 && c.readTimeout == 15000)
        check(c.getRequestProperty("Accept-Encoding") == "identity" && c.getRequestProperty("Cache-Control") == "no-store")
        check(reply.json.contentEquals(c.data) && !reply.toString().contains("test-only") && c.disconnected)
    }
    test("session GET has no body") { val c = fake(user); check(run(user,c) is Transport.Result.Reply); check(c.requestMethod == "GET" && c.getRequestProperty("Authorization") == "Bearer $token" && c.written.size() == 0) }
    test("refresh sends body without bearer") { val c = fake(refresh); check(run(refresh,c,body) is Transport.Result.Reply); check(c.getRequestProperty("Authorization") == null) }
    test("local logout accepts 204 without reading") { val c = fake(logout) { status = 204 }; check((run(logout,c) as Transport.Result.Reply).json.isEmpty()); check(c.reads == 0 && c.disconnected) }
    test("logout rejects unexpected success") { val c = fake(logout); reject(run(logout,c),Transport.Failure.UNEXPECTED_RESPONSE,200) }
    test("invalid body never opens connection") {
        var opens = 0; val t = Transport { opens++; error("unexpected") }
        for ((req,payload) in listOf(login to null, refresh to ByteArray(0), user to body, logout to body, login to ByteArray(32769))) reject(t.execute(req,payload),Transport.Failure.INVALID_BODY)
        check(opens == 0)
    }
    test("mismatched connection target rejected") { val c = FakeHttps(URL("https://example.invalid/")); reject(run(login,c,body),Transport.Failure.UNEXPECTED_RESPONSE); check(c.written.size() == 0 && c.disconnected) }
    for (code in listOf(301,302,307,308)) test("redirect $code blocked") { val c = fake { status = code }; reject(run(login,c,body),Transport.Failure.REDIRECT,code); check(c.reads == 0 && c.disconnected) }
    for (code in listOf(400,401,403,429,500,503)) test("HTTP $code no raw error or retry") { val c = fake { status = code }; var opens = 0; reject(Transport { opens++; c }.execute(login,body),Transport.Failure.HTTP_REJECTED,code); check(c.reads == 0 && c.disconnected && opens == 1) }
    test("declared oversized response rejected before reading") { val c = fake { length = 262145 }; reject(run(login,c,body),Transport.Failure.RESPONSE_TOO_LARGE,200); check(c.reads == 0) }
    test("unknown length response bounded") { val c = fake { data = ByteArray(262145) }; reject(run(login,c,body),Transport.Failure.RESPONSE_TOO_LARGE,200); check(c.disconnected) }
    test("exact response limit accepted as unvalidated bytes") { val c = fake { data = ByteArray(262144); length = data.size.toLong() }; check((run(login,c,body) as Transport.Result.Reply).json.size == 262144) }
    test("truncated response rejected") { val c = fake { length = data.size.toLong()+1 }; reject(run(login,c,body),Transport.Failure.UNEXPECTED_RESPONSE,200) }
    test("empty response rejected") { val c = fake { data = ByteArray(0) }; reject(run(login,c,body),Transport.Failure.UNEXPECTED_RESPONSE,200) }
    test("HTML response rejected") { val c = fake { mime = "text/html" }; reject(run(login,c,body),Transport.Failure.UNEXPECTED_RESPONSE,200); check(c.reads == 0) }
    test("compressed response rejected") { val c = fake { encoding = "gzip" }; reject(run(login,c,body),Transport.Failure.UNEXPECTED_RESPONSE,200); check(c.reads == 0) }
    test("unexpected 2xx rejected") { val c = fake { status = 201 }; reject(run(login,c,body),Transport.Failure.UNEXPECTED_RESPONSE,201) }
    for ((error,reason) in listOf(SocketTimeoutException("secret") to Transport.Failure.TIMEOUT, SSLException("secret") to Transport.Failure.TLS, IOException("secret") to Transport.Failure.NETWORK)) test("failure $reason redacted") {
        val c = fake { failure = error }; val result = run(login,c,body); reject(result,reason); check(!result.toString().contains("secret") && c.disconnected)
    }
    println("$count cloud transport tests passed")
}
