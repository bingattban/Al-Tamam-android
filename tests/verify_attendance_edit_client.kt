import com.altamam.app.security.AttendanceEditClient as E
import com.altamam.app.security.CloudAuthAdapter as A
import com.altamam.app.security.CloudAuthTransport as T
import com.altamam.app.security.CloudServerConfig as C
import com.altamam.app.security.CloudSessionPreflight as S
import com.altamam.app.security.StrictCloudJson
import com.altamam.app.security.AttendanceSyncPreflight as P
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.security.cert.Certificate
import java.time.LocalDate
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

private class EditFake(url: URL, val respond: (Map<String,Any?>) -> String) : HttpsURLConnection(url) {
    val written = ByteArrayOutputStream()
    var status = 200
    var mime = "application/json"
    var encoding: String? = null
    var overrideLength: Long? = null
    var fail = false
    var disconnected = false
    private val data by lazy { respond(StrictCloudJson.parse(written.toByteArray())).toByteArray(Charsets.US_ASCII) }
    override fun getResponseCode(): Int { if (fail) throw IOException("private"); return status }
    override fun getContentType() = mime
    override fun getContentEncoding() = encoding
    override fun getContentLengthLong() = overrideLength ?: data.size.toLong()
    override fun getInputStream() = ByteArrayInputStream(data)
    override fun getOutputStream() = written
    override fun disconnect() { disconnected = true }
    override fun usingProxy() = false
    override fun connect() {}
    override fun getCipherSuite() = "test"
    override fun getLocalCertificates(): Array<Certificate>? = null
    override fun getServerCertificates(): Array<Certificate>? = null
}

fun main() {
    fun id(n: Long) = UUID(0,n)
    val org=id(3); val actor=id(4); val sid=id(2); val employee=id(5); val ticket=id(6); val status=id(7)
    val day=LocalDate.parse("2026-12-09")
    val origin="https://pilot.example"
    val session=E.Session(org,actor,sid,"aaa.bbb.ccc")
    var n=0
    fun test(name:String, block:()->Unit) { block(); n++; println("PASS $name") }
    fun echo(req:Map<String,Any?>, suffix:String):String =
        req.entries.joinToString(",", "{", ",") { (k,v) -> "\"$k\":\"$v\"" } + suffix + "}"
    fun good(req:Map<String,Any?>):String = if(req["action"]=="begin")
        echo(req,"\"result\":\"opened\",\"ticket_id\":\"$ticket\",\"revision\":\"0\",\"current_status_id\":null")
    else echo(req,"\"result\":\"committed\",\"revision\":\"1\"")
    val calls=mutableListOf<EditFake>()
    var current=true
    var response:(Map<String,Any?>)->String=::good
    var setup:EditFake.()->Unit={}
    fun client()=E(origin,session,{current}) { url ->
        EditFake(url,response).apply(setup).also { calls.add(it) }
    }
    fun reset() { calls.clear(); current=true; response=::good; setup={} }
    test("default disabled and exact approved origin") {
        check(E(origin,session,{true}).begin(employee,day)===E.Result.NotSent)
        for (bad in listOf("http://pilot.example","https://pilot.example:443","https://pilot.example/path",
            "https://user@pilot.example","https://pilot.example?x=1","https://pilot.example#fragment")) {
            check(runCatching { E(bad,session,{true}) }.isFailure)
        }
    }
    test("open then explicit submit and single use") {
        reset(); val c=client()
        val opened=c.begin(employee,day) as E.Result.Opened
        check(opened.ticket.baseRevision==0L && opened.ticket.currentStatusId==null)
        check(client().submit(opened.ticket,status)===E.Result.NotSent)
        val committed=c.submit(opened.ticket,status) as E.Result.Committed
        check(committed.revision==1L && committed.statusId==status)
        check(c.submit(opened.ticket,status)===E.Result.NotSent && calls.size==2)
        for (conn in calls) {
            check(conn.url.toString()=="$origin/v1/attendance/edit" && conn.requestMethod=="POST")
            check(conn.getRequestProperty("Authorization")=="Bearer aaa.bbb.ccc" && conn.getRequestProperty("apikey")==null)
            check(!conn.instanceFollowRedirects && !conn.useCaches && conn.disconnected)
        }
        val fields=StrictCloudJson.parse(calls.last().written.toByteArray())
        val digest=P.statusDigest(status).digest
        check(fields["content_digest"]==digest && fields["operation_id"]==P.operationId(P.Key(org,employee,day),"0",digest))
        check(fields["session_id"]==sid.toString() && fields["actor_user_id"]==actor.toString())
        check(fields["ticket_id"]==ticket.toString() && fields["expected_revision"]=="0")
        check(!opened.toString().contains(employee.toString()) && !session.toString().contains("aaa"))
    }
    test("conflict reports role and does not issue confirmation") {
        reset(); response={ req -> if(req["action"]=="begin") good(req) else echo(req,
            "\"result\":\"conflict\",\"revision\":\"2\",\"current_status_id\":\"$status\",\"previous_role\":\"super_admin\",\"operation_label\":\"\\u0627\\u0644\\u062a\\u0645\\u0627\\u0645\",\"can_override\":false") }
        val c=client(); val opened=c.begin(employee,day) as E.Result.Opened
        val conflict=c.submit(opened.ticket,status) as E.Result.Conflict
        check(conflict.revision==2L && conflict.previousRole=="super_admin" &&
            conflict.operationLabel=="التمام" && !conflict.canOverride)
        check(c.submit(opened.ticket,status)===E.Result.NotSent && calls.size==2)
    }
    test("invalid session and response after invalidation") {
        reset(); val c=client(); current=false
        check(c.begin(employee,day)===E.Result.NotSent && calls.isEmpty())
        current=true; response={ req -> current=false; good(req) }
        check(c.begin(employee,day)===E.Result.Unconfirmed && calls.size==1)
    }
    test("malformed correlated evidence fails closed") {
        for (change in listOf<(String)->String>(
            { it.replace("\"revision\":\"0\"","\"revision\":\"00\"") },
            { it.replace("\"revision\":\"0\"","\"revision\":0") },
            { it.replace(actor.toString(),id(99).toString()) },
            { it.dropLast(1)+",\"result\":\"opened\"}" },
            { it+"{}" },
            { it.replace("\"current_status_id\":null","\"current_status_id\":\"$status\"") }
        )) {
            reset(); response={ req -> change(good(req)) }
            check(client().begin(employee,day)===E.Result.Unconfirmed && calls.size==1)
        }
    }
    test("failed submission is not retried") {
        for (failure in listOf<EditFake.()->Unit>({this.status=307},{this.status=503},{fail=true},
            {overrideLength=4097},{overrideLength=0},{mime="text/html"},{encoding="gzip"})) {
            reset(); val c=client(); val opened=c.begin(employee,day) as E.Result.Opened
            setup=failure
            check(c.submit(opened.ticket,status)===E.Result.Unconfirmed)
            check(c.submit(opened.ticket,status)===E.Result.NotSent && calls.size==2 && calls.last().disconnected)
        }
    }

    test("auth-bound edit revalidates identity role and employee before both requests") {
        reset()
        val config=C.validate("abcdefghijklmnopqrst","sb_publishable_0123456789abcdef0123456789")!!
        val identity="""{"id":"$actor","email":"ahmed@bingattban.com","aud":"authenticated","role":"authenticated","is_anonymous":false}"""
        val claims="""{"iss":"${config.endpoint}/auth/v1","sub":"$actor","session_id":"$sid","aud":"authenticated","role":"authenticated","is_anonymous":false}"""
        val token="abc."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".ghi"
        val sessionReply="""{"user":$identity,"token_type":"bearer","access_token":"$token","refresh_token":"refresh1","expires_in":60}"""
        var clock=1000L
        var role="supervisor"
        var visible=true
        var authReads=0
        var malformedToken=false
        lateinit var adapter: A
        adapter=A(config,{clock}) { req,_ ->
            val payload=when {
                req.method=="POST" -> if(malformedToken) sessionReply.replace(token,"abc.def.ghi") else sessionReply
                req.url.endsWith("/auth/v1/user") -> { authReads++; identity }
                req.url.contains("/at_memberships?") -> {
                    authReads++
                    """[{"organization_id":"$org","user_id":"$actor","role":"$role","active":true}]"""
                }
                req.url.contains("/at_employees?") -> {
                    authReads++
                    if(visible) """[{"organization_id":"$org","id":"$employee"}]""" else "[]"
                }
                else -> error("unexpected auth route")
            }
            T.Result.Reply(200,payload.toByteArray())
        }
        val expected=S.MembershipRole.SUPERVISOR
        fun login() {
            adapter.clear(); reset(); clock=1000; role="supervisor";visible=true;malformedToken=false
            check(adapter.loginForOrganization("ahmed","test123",org) is A.Result.MembershipObserved)
            authReads=0
        }
        fun prepare()=adapter.prepareAttendanceEdit(org,expected,employee,day,origin) { url ->
            check(adapter.confirmedUser()==null)
            check(adapter.refresh()==A.Result.Rejected(A.Failure.BUSY))
            EditFake(url,response).apply(setup).also { calls.add(it) }
        }
        login()
        check(adapter.prepareAttendanceEdit(org,expected,employee,day,origin)==null)
        check(adapter.prepareAttendanceEdit(id(99),expected,employee,day,origin){error("unexpected")}==null)
        val bound=prepare()!!
        check(prepare()==null)
        check(bound.submit(status)===E.Result.NotSent && authReads==0)
        check(bound.begin() is E.Result.Opened && authReads==3)
        check(bound.begin()===E.Result.NotSent && authReads==3)
        check(bound.submit(status) is E.Result.Committed && authReads==6 && calls.size==2)
        check(bound.submit(status)===E.Result.NotSent && adapter.confirmedUser()==actor)
        check(!bound.toString().contains(token))
        for (conn in calls) {
            check(conn.getRequestProperty("Authorization")=="Bearer $token")
            check(StrictCloudJson.parse(conn.written.toByteArray())["session_id"]==sid.toString())
        }
        for (invalidate in listOf<()->Unit>({ adapter.clear() },{ adapter.refresh() },{ adapter.revalidate() },{ clock=61000 })) {
            login(); val edit=prepare()!!; check(edit.begin() is E.Result.Opened)
            invalidate()
            check(edit.submit(status) in listOf(E.Result.NotSent,E.Result.Unconfirmed))
            check(calls.size==1)
        }
        for (change in listOf<()->Unit>({role="admin"},{visible=false})) {
            login(); val edit=prepare()!!; check(edit.begin() is E.Result.Opened)
            change()
            check(edit.submit(status)===E.Result.NotSent && calls.size==1 && adapter.confirmedUser()==null)
        }
        login(); val edit=prepare()!!;check(edit.begin() is E.Result.Opened)
        response={ req -> adapter.clear();good(req) }
        check(edit.submit(status)===E.Result.Unconfirmed && adapter.confirmedUser()==null && calls.size==2)
        check(edit.submit(status)===E.Result.NotSent && calls.size==2)
        login(); malformedToken=true
        check(adapter.loginForOrganization("ahmed","test123",org) is A.Result.MembershipObserved)
        check(prepare()==null && calls.isEmpty())

        // Daily review uses a real adapter observation, not arbitrary caller rows.
        login()
        val status2=id(8)
        val archived=id(9)
        fun loadBoard(): A.Result.DailyBoardObserved {
            val catalog="""[{"organization_id":"$org","id":"$status","name":"حاضر","symbol":"ح","color_hex":"#123456","archived":false},{"organization_id":"$org","id":"$status2","name":"غائب","symbol":"غ","color_hex":"#654321","archived":false},{"organization_id":"$org","id":"$archived","name":"قديم","symbol":"ق","color_hex":"#000000","archived":true}]"""
            // Swap the existing fake auth handler for a scoped full daily board.
            val dailyAdapter=A(config,{clock}) { req,_ ->
                val payload=when {
                    req.method=="POST" -> sessionReply
                    req.url.endsWith("/auth/v1/user") -> identity
                    req.url.contains("/at_memberships?") -> """[{"organization_id":"$org","user_id":"$actor","role":"supervisor","active":true}]"""
                    req.url.contains("/at_statuses?") -> catalog
                    req.url.contains("/at_attendance?") -> "[]"
                    req.url.contains("order=id.asc") -> """[{"organization_id":"$org","id":"$employee","employee_code":"101","full_name":"أحمد","rank":"TEST","shift_id":"$ticket","active":true}]"""
                    req.url.contains("/at_employees?") -> """[{"organization_id":"$org","id":"$employee"}]"""
                    else -> error("unexpected route")
                }
                T.Result.Reply(200,payload.toByteArray())
            }
            adapter=dailyAdapter
            check(adapter.loginForOrganization("ahmed","test123",org) is A.Result.MembershipObserved)
            return adapter.readDailyBoard(org,expected,day) as A.Result.DailyBoardObserved
        }
        fun loadReview(): A.DailyEditReview {
            reset()
            val board=loadBoard()
            check(adapter.reviewDailyEdit(board,id(99),status,day)==null)
            check(adapter.reviewDailyEdit(board,employee,archived,day)==null)
            check(adapter.reviewDailyEdit(board,employee,status,day.plusDays(1))==null)
            check(adapter.reviewDailyEdit(board.copy(),employee,status,day)==null)
            return adapter.reviewDailyEdit(board,employee,status,day)!!
        }
        fun connectReview(review:A.DailyEditReview, today:()->LocalDate={day}) =
            adapter.prepareReviewedEdit(review,origin,today) { url ->
                EditFake(url,response).apply(setup).also { calls.add(it) }
            }!!
        var review=loadReview()
        check(review.revision==0L && review.previous==null && review.desired.id==status)
        check(adapter.prepareReviewedEdit(review,origin,{day})==null && calls.isEmpty())
        var reviewed=connectReview(review)
        check(reviewed.save()===A.ReviewOutcome.NotSent)
        check(reviewed.open()===A.ReviewOutcome.Ready)
        check(reviewed.save()==A.ReviewOutcome.Saved(1L))
        check(reviewed.save()===A.ReviewOutcome.NotSent && calls.size==2)
        review=loadReview()
        response={ req -> echo(req,"\"result\":\"opened\",\"ticket_id\":\"$ticket\",\"revision\":\"1\",\"current_status_id\":\"$status2\"") }
        reviewed=connectReview(review)
        check(reviewed.open()===A.ReviewOutcome.Stale && reviewed.save()===A.ReviewOutcome.NotSent && calls.size==1)
        review=loadReview(); var today=day
        reviewed=connectReview(review){today}
        check(reviewed.open()===A.ReviewOutcome.Ready)
        today=day.plusDays(1)
        check(reviewed.save()===A.ReviewOutcome.Stale && calls.size==1)
        review=loadReview(); reviewed=connectReview(review)
        check(reviewed.open()===A.ReviewOutcome.Ready)
        setup={this.status=503}
        check(reviewed.save()===A.ReviewOutcome.Unconfirmed && reviewed.save()===A.ReviewOutcome.NotSent && calls.size==2)
        review=loadReview()
        adapter.revalidate()
        check(adapter.prepareReviewedEdit(review,origin,{day}){error("unexpected")}==null)

    }

    println("PASS isolated attendance edit client: $n groups")
}
