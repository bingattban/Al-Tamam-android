import com.altamam.app.security.AttendanceEditClient as E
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
    println("PASS isolated attendance edit client: $n groups")
}
