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

private class SignedReceiptFake(url: URL, val respond: (Map<String,Any?>)->String): HttpsURLConnection(url) {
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
    val session=E.Session(org,actor,sid,"aaa.bbb.ccc")
    val fields=linkedMapOf("protocol" to "attendance-receipt-v1","action" to "lookup",
        "request_id" to id(6).toString(),"organization_id" to org.toString(),
        "actor_user_id" to actor.toString(),"session_id" to sid.toString(),
        "employee_id" to emp.toString(),"official_date" to day.toString(),
        "expected_revision" to "0","operation_id" to op,"content_digest" to digest)
    fun encode(f:Map<String,Any?>)=f.entries.joinToString(",","{","}"){(k,v)->"\"$k\":\"$v\""}
    val request=encode(fields).toByteArray(Charsets.US_ASCII)
    val raw=encode(fields+mapOf("result" to "committed","revision" to "1")).toByteArray(Charsets.US_ASCII)
    val proof=ByteArray(384){it.toByte()}
    fun base64(b:ByteArray)=java.util.Base64.getEncoder().encodeToString(b)
    val envelope=mapOf("protocol" to "attendance-receipt-attestation-v1",
        "receipt" to base64(raw),"signature" to base64(proof))
    var calls=0
    fun client(reply:String,signed:Boolean=true)=R("https://pilot.example",session,{true},signed){url->
        calls++
        SignedReceiptFake(url){reply}
    }
    val c=client(encode(envelope))
    val good=c.lookup(request) as R.Result.Correlated
    check(good.responseBytes().contentEquals(raw))
    check(good.signatureBytes()!!.contentEquals(proof))
    good.signatureBytes()!!.fill(0)
    check(good.signatureBytes()!!.contentEquals(proof))
    check(c.lookup(request)===R.Result.NotSent && calls==1)
    for(bad in listOf(raw.toString(Charsets.US_ASCII),
        encode(envelope-"signature"),encode(envelope+("extra" to "bad")),
        encode(envelope+("signature" to base64(proof.copyOf(383)))),
        encode(envelope+("signature" to "!".repeat(512))),
        encode(envelope+("receipt" to base64(raw).trimEnd('='))+"x"),
        encode(envelope+("receipt" to base64(raw.toString(Charsets.US_ASCII)
            .replace("\"revision\":\"1\"","\"revision\":\"2\"").toByteArray()))),
        encode(envelope).dropLast(1)+",\"signature\":\""+base64(proof)+"\"}")){
        val prior=calls;val denied=client(bad)
        check(denied.lookup(request)===R.Result.Unconfirmed)
        check(denied.lookup(request)===R.Result.NotSent && calls==prior+1)
    }
    check(client(encode(envelope),false).lookup(request)===R.Result.Unconfirmed)
    val legacy=client(raw.toString(Charsets.US_ASCII),false).lookup(request) as R.Result.Correlated
    check(legacy.signatureBytes()==null)
    println("PASS signed receipt transport framing, defensive copies and no unsigned fallback")
}
