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

private class ReceiptFake(url: URL, val respond: (Map<String,Any?>)->String): HttpsURLConnection(url) {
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
    val day=LocalDate.parse("2026-12-09")
    val digest=P.statusDigest(id(5)).digest
    val op=P.operationId(P.Key(org,emp,day),"0",digest)
    val origin="https://pilot.example"
    val session=E.Session(org,actor,sid,"aaa.bbb.ccc")
    val fields=linkedMapOf("protocol" to "attendance-receipt-v1","action" to "lookup",
        "request_id" to id(6).toString(),"organization_id" to org.toString(),
        "actor_user_id" to actor.toString(),"session_id" to sid.toString(),
        "employee_id" to emp.toString(),"official_date" to day.toString(),
        "expected_revision" to "0","operation_id" to op,"content_digest" to digest)
    fun encode(f:Map<String,Any?>)=f.entries.joinToString(",","{","}"){(k,v)->"\"$k\":\"$v\""}
    val request=encode(fields).toByteArray(Charsets.US_ASCII)
    fun good(f:Map<String,Any?>)=encode(f+mapOf("result" to "committed","revision" to "1"))
    var current=true
    var respond:(Map<String,Any?>)->String=::good
    var setup:ReceiptFake.()->Unit={}
    val calls=mutableListOf<ReceiptFake>()
    fun reset(){current=true;respond=::good;setup={};calls.clear()}
    fun client()=R(origin,session,{current}){ url ->
        ReceiptFake(url,respond).apply(setup).also{calls.add(it)}
    }
    check(R(origin,session,{true}).lookup(request)===R.Result.NotSent)
    for(bad in listOf("http://pilot.example","https://pilot.example:443","https://user@pilot.example",
        "https://pilot.example/path","https://pilot.example?x=1","https://pilot.example#fragment")){
        check(runCatching{R(bad,session,{true})}.isFailure)
    }
    val c=client()
    val reply=c.lookup(request) as R.Result.Correlated
    check(c.lookup(request)===R.Result.NotSent && calls.size==1)
    check(reply.responseBytes().contentEquals(good(fields).toByteArray(Charsets.US_ASCII)))
    reply.responseBytes().fill(0)
    check(reply.responseBytes().contentEquals(good(fields).toByteArray(Charsets.US_ASCII)))
    check(!reply.toString().contains(actor.toString()))
    val call=calls.single()
    check(call.url.toString()=="$origin/v1/attendance/receipt" && call.requestMethod=="POST")
    check(call.getRequestProperty("Authorization")=="Bearer aaa.bbb.ccc")
    check(call.getRequestProperty("apikey")==null && !call.instanceFollowRedirects && !call.useCaches && call.disconnected)
    check(call.written.toByteArray().contentEquals(request))
    for(change in listOf(mapOf("action" to "fence"),mapOf("protocol" to "attendance-edit-v1"),
        mapOf("actor_user_id" to id(99).toString()),mapOf("session_id" to id(99).toString()),
        mapOf("organization_id" to id(99).toString()),mapOf("operation_id" to "f".repeat(64)),
        mapOf("expected_revision" to "00"),mapOf("official_date" to "2026-02-30"),
        mapOf("request_id" to id(0).toString()),mapOf("extra" to "bad"))){
        reset()
        check(client().lookup(encode(fields+change).toByteArray())===R.Result.NotSent && calls.isEmpty())
    }
    reset()
    check(client().lookup((encode(fields).dropLast(1)+",\"action\":\"lookup\"}").toByteArray())===R.Result.NotSent)
    check(calls.isEmpty())
    for(change in listOf<(String)->String>(
        {it.replace("\"committed\"","\"missing\"")},
        {it.replace("\"revision\":\"1\"","\"revision\":\"2\"")},
        {it.replace(actor.toString(),id(99).toString())},
        {it.replace(id(6).toString(),id(99).toString())},
        {it.dropLast(1)+",\"result\":\"committed\"}"},
        {it+"{}"}
    )){
        reset();respond={f->change(good(f))}
        val invalid=client()
        check(invalid.lookup(request)===R.Result.Unconfirmed)
        check(invalid.lookup(request)===R.Result.NotSent && calls.size==1 && calls.single().disconnected)
    }
    for(failure in listOf<ReceiptFake.()->Unit>({status=307},{status=503},{fail=true},
        {overrideLength=4097},{overrideLength=0},{overrideLength=1},{mime="text/html"},{encoding="gzip"})){
        reset();setup=failure;val invalid=client()
        check(invalid.lookup(request)===R.Result.Unconfirmed)
        check(invalid.lookup(request)===R.Result.NotSent && calls.size==1 && calls.single().disconnected)
    }
    reset();current=false
    check(client().lookup(request)===R.Result.NotSent && calls.isEmpty())
    reset();respond={f->current=false;good(f)}
    check(client().lookup(request)===R.Result.Unconfirmed && calls.size==1)
    println("PASS isolated receipt HTTPS transport, correlation, session loss and no resend")
}
