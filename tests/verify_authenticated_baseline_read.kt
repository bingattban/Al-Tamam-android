import com.altamam.app.security.CloudAuthAdapter as A
import com.altamam.app.security.CloudAuthTransport as T
import com.altamam.app.security.CloudServerConfig as C
import com.altamam.app.security.CloudSessionPreflight as S
import java.time.LocalDate
import java.util.UUID

fun main() {
    fun id(n:Long)=UUID(0,n)
    val org=id(1);val actor=id(2);val sid=id(3);val emp=id(4);val status=id(5)
    val day=LocalDate.parse("2026-12-10")
    val config=C.validate("abcdefghijklmnopqrst","sb_publishable_0123456789abcdef0123456789")!!
    val identity="""{"id":"$actor","email":"ahmed@bingattban.com","aud":"authenticated","role":"authenticated","is_anonymous":false}"""
    val claims="""{"iss":"${config.endpoint}/auth/v1","sub":"$actor","session_id":"$sid","aud":"authenticated","role":"authenticated","is_anonymous":false}"""
    val token="abc."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".ghi"
    val loginReply="""{"user":$identity,"token_type":"bearer","access_token":"$token","refresh_token":"refresh1","expires_in":60}"""
    val entry="""{"organization_id":"$org","employee_id":"$emp","official_date":"$day","status_id":"$status","revision":1}"""
    var role="supervisor";var visible=true;var clock=1000L;var current=true
    var rows="[$entry]";var mode="good";var reads=0
    val requests=mutableListOf<C.AuthRequest>()
    val buffers=mutableListOf<ByteArray>()
    lateinit var adapter:A
    adapter=A(config,{clock}) { req,body ->
        val payload=when {
            req.method=="POST" -> loginReply
            req.url.endsWith("/auth/v1/user") -> identity
            req.url.contains("/at_memberships?") -> """[{"organization_id":"$org","user_id":"$actor","role":"$role","active":true}]"""
            req.url.contains("/at_employees?") -> if(visible) """[{"organization_id":"$org","id":"$emp"}]""" else "[]"
            req.url.contains("/at_attendance?") -> {
                check(body==null && req.method=="GET" && !req.followRedirects)
                check(req.url.endsWith("organization_id=eq.$org&official_date=eq.$day&employee_id=eq.$emp&limit=2"))
                check(adapter.confirmedUser()==null)
                check(adapter.refresh()==A.Result.Rejected(A.Failure.BUSY))
                reads++
                when(mode) {
                    "role" -> role="admin"
                    "visibility" -> visible=false
                    "logout" -> adapter.clear()
                    "expiry" -> clock=61000
                    "cancel" -> current=false
                }
                rows
            }
            else -> error("unexpected route")
        }
        requests+=req
        val bytes=payload.toByteArray();buffers+=bytes
        T.Result.Reply(200,bytes)
    }
    fun login(r:String="supervisor") {
        adapter.clear();role=r;visible=true;clock=1000;current=true;rows="[$entry]";mode="good"
        check(adapter.loginForOrganization("ahmed","test123",org) is A.Result.MembershipObserved)
        requests.clear();buffers.clear();reads=0
    }
    fun read(o:UUID=org,a:UUID=actor,s:UUID=sid,e:UUID=emp,d:LocalDate=day,
        r:S.MembershipRole=S.MembershipRole.SUPERVISOR) =
        adapter.readAttendanceBaseline(o,a,s,r,e,d){current}
    val request=config.attendanceBaselineRequest(org,emp,day,token)!!
    check(request.method=="GET" && !request.needsBody && request.headers()["Authorization"]=="Bearer $token")
    check(config.attendanceBaselineRequest(id(0),emp,day,token)==null)
    check(config.attendanceBaselineRequest(org,id(0),day,token)==null)
    check(config.attendanceBaselineRequest(org,emp,day,"invalid")==null)
    for(r in S.MembershipRole.entries) {
        login(when(r){S.MembershipRole.SUPER_ADMIN->"super_admin";S.MembershipRole.ADMIN->"admin";S.MembershipRole.SUPERVISOR->"supervisor"})
        val result=checkNotNull(read(r=r))
        check(result.organizationId==org && result.actorId==actor && result.sessionId==sid &&
            result.employeeId==emp && result.day==day && result.statusId==status && result.revision==1L)
        check(requests.size==7 && reads==1 && adapter.confirmedUser()==actor)
        check(buffers.all{b->b.all{it==0.toByte()}})
    }
    login()
    check(read(o=id(99))==null && read(a=id(99))==null && read(s=id(99))==null)
    check(read(e=id(0))==null && read(d=LocalDate.of(10000,1,1))==null)
    check(requests.isEmpty())
    for(bad in listOf("[]","[$entry,$entry]","[$entry] trailing",
        "[$entry]".replace(emp.toString(),id(99).toString()),
        "[$entry]".replace(org.toString(),id(99).toString()),
        "[$entry]".replace(day.toString(),"2026-12-09"),
        "[$entry]".replace("\"revision\":1","\"revision\":0"),
        "[$entry]".replace("\"revision\":1","\"revision\":\"1\""))){
        login();rows=bad
        check(read()==null && reads==1 && adapter.confirmedUser()==null)
    }
    for(failure in listOf("role","visibility","logout","expiry","cancel")){
        login();mode=failure
        check(read()==null && reads==1 && adapter.confirmedUser()==null)
    }
    login();visible=false
    check(read()==null && reads==0)
    login();current=false
    check(read()==null && requests.isEmpty())
    println("PASS authenticated exact attendance baseline read, all roles, strict identity, scope and cancellation")
}
