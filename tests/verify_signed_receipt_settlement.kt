import com.altamam.app.security.CloudAuthAdapter as A
import com.altamam.app.security.CloudAuthTransport as T
import com.altamam.app.security.CloudServerConfig as C
import com.altamam.app.security.CloudSessionPreflight as S
import com.altamam.app.security.AttendanceMutationSession as M
import com.altamam.app.security.AttendanceFenceWire as W
import com.altamam.app.security.AttendanceSyncQueue as Q
import com.altamam.app.security.AttendanceSyncPreflight as P
import com.altamam.app.security.SyncQueueKeyStore as K
import java.nio.file.Files
import java.time.LocalDate
import java.util.UUID
import java.security.MessageDigest
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

import com.altamam.app.security.AttendanceReceiptClient as R
import com.altamam.app.security.AttendanceEditClient as E
import com.altamam.app.security.StrictCloudJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

private class SignedSettlementKeys : K.KeyBackend {
    val entries = mutableMapOf<String,SecretKey>()
    var failAlias: String? = null
    override fun exists(alias: String) = alias in entries
    override fun load(alias: String) = if (alias == failAlias) null else entries[alias]
    override fun create(alias: String): SecretKey {
        check(!exists(alias)); check(alias != failAlias)
        return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { entries[alias] = it }
    }
}
private class SignedSettlementFake(url: URL, val respond: (Map<String,Any?>)->String): HttpsURLConnection(url) {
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
    val day=LocalDate.parse("2026-12-10")
    val key=P.Key(id(1),id(2),day)
    val account=Q.AccountScope(key.organizationId,id(3))
    val org=account.organizationId;val actor=account.actorId;val emp=key.employeeId
    val sid=id(4);val status=id(5);val yes=P.Evidence.CONFIRMED
    val digest=P.statusDigest(status).digest
    val operation=P.operationId(key,"0",digest)
    val ctx=P.WriteContext(key,operation,day,yes,yes,yes,yes,yes,actor)
    val read=Q.ReadContext(key,operation,actor,yes,yes)
    val deployment="a".repeat(64)
    val pair=java.security.KeyPairGenerator.getInstance("RSA").apply{initialize(3072)}.generateKeyPair()
    val der=pair.public.encoded
    val pin=MessageDigest.getInstance("SHA-256").digest(der)
    val approval=W.ReceiptApproval(deployment,der,pin)
    val wrong=W.ReceiptApproval("b".repeat(64),der,pin)
    val config=C.validate("abcdefghijklmnopqrst","sb_publishable_0123456789abcdef0123456789")!!
    val identity="""{"id":"$actor","email":"ahmed@bingattban.com","aud":"authenticated","role":"authenticated","is_anonymous":false}"""
    val claims="""{"iss":"${config.endpoint}/auth/v1","sub":"$actor","session_id":"$sid","aud":"authenticated","role":"authenticated","is_anonymous":false}"""
    val token="abc."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".ghi"
    val sessionReply="""{"user":$identity,"token_type":"bearer","access_token":"$token","refresh_token":"refresh1","expires_in":60}"""
    var role="supervisor";var visible=true;var calls=0;var reads=0
    var mode="good";var savedEnvelope:String?=null
    val adapter=A(config,{1000L}) { req,_ ->
        val payload=when {
            req.method=="POST" -> sessionReply
            req.url.endsWith("/auth/v1/user") -> { reads++;identity }
            req.url.contains("/at_memberships?") -> {
                reads++
                """[{"organization_id":"$org","user_id":"$actor","role":"$role","active":true}]"""
            }
            req.url.contains("/at_employees?") -> {
                reads++
                if(visible) """[{"organization_id":"$org","id":"$emp"}]""" else "[]"
            }
            else -> error("unexpected route")
        }
        T.Result.Reply(200,payload.toByteArray())
    }
    fun login(){
        adapter.clear();role="supervisor";visible=true
        check(adapter.loginForOrganization("ahmed","test123",org) is A.Result.MembershipObserved)
        reads=0
    }
    fun readNow():Q.ReadContext?=read.takeIf{adapter.confirmedUser()==actor}
    fun sign(raw:ByteArray)=java.security.Signature.getInstance("SHA256withRSA").run{
        initSign(pair.private)
        update(("altamam-receipt-attestation-v1\n"+deployment+"\n").toByteArray(Charsets.US_ASCII))
        update(raw);sign()
    }
    fun encode(f:Map<String,Any?>)=f.entries.joinToString(",","{","}"){(k,v)->"\"$k\":\"$v\""}
    fun exchange(request:ByteArray,current:()->Boolean):R.Result =
        adapter.readAttendanceReceipt(org,S.MembershipRole.SUPERVISOR,emp,request,
            "https://pilot.example",current,true){url->
            calls++
            SignedSettlementFake(url){fields->
                val raw=encode(fields+mapOf("result" to "committed","revision" to "1")).toByteArray(Charsets.US_ASCII)
                val sig=sign(raw)
                if(mode=="tampered") sig[0]=(sig[0].toInt() xor 1).toByte()
                val envelope=encode(mapOf("protocol" to "attendance-receipt-attestation-v1",
                    "receipt" to java.util.Base64.getEncoder().encodeToString(raw),
                    "signature" to java.util.Base64.getEncoder().encodeToString(sig)))
                when(mode){
                    "unsigned" -> raw.toString(Charsets.US_ASCII)
                    "replay" -> checkNotNull(savedEnvelope)
                    "scope-lost" -> {visible=false;envelope}
                    "logout" -> {adapter.clear();envelope}
                    else -> {savedEnvelope=envelope;envelope}
                }
            }
        }
    val root=Files.createTempDirectory("signed-settlement-").toFile()
    try {
        M.forTest(root,SignedSettlementKeys()).use{m->
            val s=m.open(account,sid,yes,true,true,0)
            check(s.reserveOrdinaryReview(key,0,status,ctx,day))
            val entry=s.recoveryRequests().single().entryId
            fun pending(){check(s.snapshot(key)?.state==Q.State.REVIEW)}
            login()
            check(!s.recoverSignedReceipt(key,entry,null,::readNow,::exchange))
            check(!s.recoverSignedReceipt(key,id(99),approval,::readNow,::exchange))
            check(calls==0);pending()
            mode="good"
            check(!s.recoverSignedReceipt(key,entry,wrong,::readNow,::exchange))
            check(calls==1 && reads==6);pending()
            for(failure in listOf("replay","unsigned","tampered","scope-lost","logout")){
                login();mode=failure
                val before=calls
                check(!s.recoverSignedReceipt(key,entry,approval,::readNow,::exchange))
                check(calls==before+1);pending()
            }
            login();mode="good"
            check(!s.recoverSignedReceipt(key,entry,approval,::readNow,{req,current->
                val reply=exchange(req,current)
                checkNotNull(s.beginReceiptLookup(key,entry,read))
                reply
            }))
            pending()
            login()
            check(s.recoverSignedReceipt(key,entry,approval,::readNow,::exchange))
            check(reads==6)
            check(s.snapshot(key)?.state==Q.State.ACKNOWLEDGED)
            check(s.recoveryRequests().single().action==Q.RecoveryAction.VERIFY_BASELINE)
            val before=calls
            check(!s.recoverSignedReceipt(key,entry,approval,::readNow,::exchange))
            check(calls==before)
            val reopened=m.open(account,id(8),yes,false,false,0)
            check(reopened.snapshot(key)?.state==Q.State.ACKNOWLEDGED)
            check(reopened.recoveryRequests().single().acknowledgedRevision=="1")
        }
    } finally {root.deleteRecursively()}
    println("PASS Auth-bound signed receipt, independent cryptographic proof and durable settlement")
}
