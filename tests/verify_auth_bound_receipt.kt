import com.altamam.app.security.CloudAuthAdapter as A
import com.altamam.app.security.CloudAuthTransport as T
import com.altamam.app.security.CloudServerConfig as C
import com.altamam.app.security.CloudSessionPreflight as S
import com.altamam.app.security.AttendanceReceiptClient as R
import com.altamam.app.security.AttendanceEditClient as E
import com.altamam.app.security.AttendanceSyncPreflight as P
import com.altamam.app.security.StrictCloudJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.security.cert.Certificate
import java.time.LocalDate
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

private class AuthReceiptFake(url: URL, val respond: (Map<String,Any?>)->String): HttpsURLConnection(url) {
    val written=ByteArrayOutputStream()
    var status=200
    var mime="application/json"
    var encoding:String?=null
    var overrideLength:Long?=null
    var fail=false
    var disconnected=false
    private val data by lazy { respond(StrictCloudJson.parse(written.toByteArray())).toByteArray(Charsets.US_ASCII) }
    override fun getResponseCode():Int { if(fail) throw IOException("private"); return status }
    override fun getContentType()=mime
    override fun getContentEncoding()=encoding
    override fun getContentLengthLong()=overrideLength ?: data.size.toLong()
    override fun getInputStream()=ByteArrayInputStream(data)
    override fun getOutputStream()=written
    override fun disconnect(){disconnected=true}
    override fun usingProxy()=false
    override fun connect(){}
    override fun getCipherSuite()="test"
    override fun getLocalCertificates():Array<Certificate>?=null
    override fun getServerCertificates():Array<Certificate>?=null
}

fun main() {
    fun id(n:Long)=UUID(0,n)
    val org=id(1); val actor=id(2); val sid=id(3); val emp=id(4)
    val day=LocalDate.parse("2026-12-10")
    val digest=P.statusDigest(id(5)).digest
    val op=P.operationId(P.Key(org,emp,day),"0",digest)
    val origin="https://pilot.example"
    val config=C.validate("abcdefghijklmnopqrst","sb_publishable_0123456789abcdef0123456789")!!
    val identity="""{"id":"$actor","email":"ahmed@bingattban.com","aud":"authenticated","role":"authenticated","is_anonymous":false}"""
    val claims="""{"iss":"${config.endpoint}/auth/v1","sub":"$actor","session_id":"$sid","aud":"authenticated","role":"authenticated","is_anonymous":false}"""
    val token="abc."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".ghi"
    val sessionReply="""{"user":$identity,"token_type":"bearer","access_token":"$token","refresh_token":"refresh1","expires_in":60}"""
    val fields=linkedMapOf("protocol" to "attendance-receipt-v1","action" to "lookup",
        "request_id" to id(6).toString(),"organization_id" to org.toString(),
        "actor_user_id" to actor.toString(),"session_id" to sid.toString(),
        "employee_id" to emp.toString(),"official_date" to day.toString(),
        "expected_revision" to "0","operation_id" to op,"content_digest" to digest)
    fun encode(f:Map<String,Any?>)=f.entries.joinToString(",","{","}"){(k,v)->"\"$k\":\"$v\""}
    val request=encode(fields).toByteArray(Charsets.US_ASCII)
    fun good(f:Map<String,Any?>)=encode(f+mapOf("result" to "committed","revision" to "1"))
    var clock=1000L
    var role="supervisor"
    var visible=true
    var identityMatches=true
    var current=true
    var reads=0
    var respond:(Map<String,Any?>)->String=::good
    var setup:AuthReceiptFake.()->Unit={}
    val calls=mutableListOf<AuthReceiptFake>()
    val adapter=A(config,{clock}) { req,_ ->
        val payload=when {
            req.method=="POST" -> sessionReply
            req.url.endsWith("/auth/v1/user") -> {
                reads++
                if(identityMatches) identity else identity.replace(actor.toString(),id(99).toString())
            }
            req.url.contains("/at_memberships?") -> {
                reads++
                """[{"organization_id":"$org","user_id":"$actor","role":"$role","active":true}]"""
            }
            req.url.contains("/at_employees?") -> {
                reads++
                if(visible) """[{"organization_id":"$org","id":"$emp"}]""" else "[]"
            }
            else -> error("unexpected auth route")
        }
        T.Result.Reply(200,payload.toByteArray())
    }
    val expected=S.MembershipRole.SUPERVISOR
    fun login(){
        adapter.clear(); clock=1000;role="supervisor";visible=true;identityMatches=true
        current=true;respond=::good;setup={};calls.clear()
        check(adapter.loginForOrganization("ahmed","test123",org) is A.Result.MembershipObserved)
        reads=0
    }
    fun lookup(body:ByteArray=request)=adapter.readAttendanceReceipt(org,expected,emp,body,origin,{current}){url->
        check(adapter.confirmedUser()==null)
        check(adapter.refresh()==A.Result.Rejected(A.Failure.BUSY))
        AuthReceiptFake(url,respond).apply(setup).also{calls.add(it)}
    }
    login()
    check(adapter.readAttendanceReceipt(org,expected,emp,request,origin,{true})===R.Result.NotSent)
    check(reads==0 && calls.isEmpty())
    for(change in listOf(mapOf("organization_id" to id(99).toString()),
        mapOf("employee_id" to id(99).toString()),mapOf("session_id" to id(99).toString()),
        mapOf("actor_user_id" to id(99).toString()),mapOf("action" to "fence"))){
        check(lookup(encode(fields+change).toByteArray())===R.Result.NotSent)
        check(reads==0 && calls.isEmpty())
    }
    val result=lookup() as R.Result.Correlated
    check(reads==6 && calls.size==1 && adapter.confirmedUser()==actor)
    check(result.responseBytes().contentEquals(good(fields).toByteArray()))
    check(calls.single().getRequestProperty("Authorization")=="Bearer $token")
    check(calls.single().disconnected)
    for(change in listOf<()->Unit>({role="admin"},{visible=false},{identityMatches=false})){
        login();change()
        check(lookup()===R.Result.NotSent && calls.isEmpty() && adapter.confirmedUser()==null)
    }
    for(change in listOf<()->Unit>({role="admin"},{visible=false},{identityMatches=false},
        {adapter.clear()},{clock=61000},{current=false})){
        login();respond={f->change();good(f)}
        check(lookup()===R.Result.Unconfirmed)
        check(calls.size==1 && calls.single().disconnected && adapter.confirmedUser()==null)
    }
    login();setup={status=503}
    check(lookup()===R.Result.Unconfirmed && reads==6 && calls.size==1)
    check(adapter.confirmedUser()==actor)
    login();current=false
    check(lookup()===R.Result.NotSent && reads==0 && calls.isEmpty())
    println("PASS Auth-bound receipt recovery, scope before/after I/O, session loss and no automatic retry")
}
