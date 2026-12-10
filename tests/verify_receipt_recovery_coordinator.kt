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

private class CoordinatorRecoveryKeys : K.KeyBackend {
    val entries = mutableMapOf<String,SecretKey>()
    var failAlias: String? = null
    override fun exists(alias: String) = alias in entries
    override fun load(alias: String) = if (alias == failAlias) null else entries[alias]
    override fun create(alias: String): SecretKey {
        check(!exists(alias)); check(alias != failAlias)
        return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { entries[alias] = it }
    }
}
private class CoordinatorReceiptFake(url: URL, val respond: (Map<String,Any?>)->String): HttpsURLConnection(url) {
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
    val status=id(5)
    val yes=P.Evidence.CONFIRMED
    val digest=P.statusDigest(status).digest
    val operation=P.operationId(key,"0",digest)
    val ctx=P.WriteContext(key,operation,day,yes,yes,yes,yes,yes,account.actorId)
    val read=Q.ReadContext(key,operation,account.actorId,yes,yes)
    val root=Files.createTempDirectory("receipt-coordinator-").toFile()
    try {
        M.forTest(root,CoordinatorRecoveryKeys()).use { m ->
            val sid=id(4)
            val s=m.open(account,sid,yes,true,true,0)
            check(s.reserveOrdinaryReview(key,0,status,ctx,day))
            val entry=s.recoveryRequests().single().entryId
            val token=E.Session(account.organizationId,account.actorId,sid,"aaa.bbb.ccc")
            var calls=0
            var contexts=0
            var activeRead:Q.ReadContext?=read
            var mode="good"
            fun readNow():Q.ReadContext? { contexts++;return activeRead }
            fun exchange(request:ByteArray,current:()->Boolean):ByteArray? {
                val client=R("https://pilot.example",token,current){url ->
                    calls++
                    CoordinatorReceiptFake(url){ fields ->
                        val values=fields+mapOf("result" to "committed","revision" to "1")
                        val reply=values.entries.joinToString(",","{","}"){(k,v)->"\"$k\":\"$v\""}
                        when(mode){
                            "scope-lost" -> { activeRead=null;reply }
                            "mismatch" -> reply.replace("\"revision\":\"1\"","\"revision\":\"2\"")
                            else -> reply
                        }
                    }.apply{if(mode=="http-failure") this.status=503}
                }
                return (client.lookup(request) as? R.Result.Correlated)?.responseBytes()
            }
            fun evidence(a:W.ReceiptAttempt,b:ByteArray):W.VerifiedChannel? {
                if(mode=="no-evidence") return null
                return W.VerifiedChannel(a.sessionId,account,yes,
                    if(mode=="unknown-commit") P.Evidence.UNKNOWN else yes,
                    a.lookup.nonce,MessageDigest.getInstance("SHA-256").digest(b))
            }
            fun pending(){check(s.snapshot(key)?.state==Q.State.REVIEW)}
            check(!s.recoverReceipt(key,id(99),::readNow,::exchange,::evidence))
            check(calls==0);pending()
            activeRead=null
            check(!s.recoverReceipt(key,entry,::readNow,::exchange,::evidence))
            check(calls==0);pending()
            for(failure in listOf("http-failure","mismatch","no-evidence","unknown-commit","scope-lost")){
                activeRead=read;mode=failure
                val prior=calls
                check(!s.recoverReceipt(key,entry,::readNow,::exchange,::evidence))
                check(calls==prior+1);pending()
            }
            activeRead=read;mode="good"
            check(!s.recoverReceipt(key,entry,::readNow,{_,_->throw IOException("private")},::evidence))
            pending()
            // A replacement attempt created during I/O invalidates the first response.
            check(!s.recoverReceipt(key,entry,::readNow,{req,current->
                val response=exchange(req,current)
                checkNotNull(s.beginReceiptLookup(key,entry,read))
                response
            },::evidence))
            pending()
            // Session replacement during I/O must not acknowledge the old response
            // or close the new coordinator.
            lateinit var next:M.Session
            check(!s.recoverReceipt(key,entry,::readNow,{req,current->
                val response=exchange(req,current)
                next=m.open(account,id(6),yes,false,false,0)
                check(!current())
                response
            },::evidence))
            check(next.snapshot(key)?.state==Q.State.REVIEW)
            val freshToken=E.Session(account.organizationId,account.actorId,id(6),"aaa.bbb.ccc")
            val before=contexts
            check(next.recoverReceipt(key,entry,::readNow,{req,current->
                val client=R("https://pilot.example",freshToken,current){url->
                    CoordinatorReceiptFake(url){fields->
                        (fields+mapOf("result" to "committed","revision" to "1"))
                            .entries.joinToString(",","{","}"){(k,v)->"\"$k\":\"$v\""}
                    }
                }
                (client.lookup(req) as? R.Result.Correlated)?.responseBytes()
            },::evidence))
            check(contexts==before+2)
            check(next.snapshot(key)?.state==Q.State.ACKNOWLEDGED)
            check(next.recoveryRequests().single().action==Q.RecoveryAction.VERIFY_BASELINE)
            val reopened=m.open(account,id(7),yes,false,false,0)
            check(reopened.snapshot(key)?.state==Q.State.ACKNOWLEDGED)
            check(reopened.recoveryRequests().single().acknowledgedRevision=="1")
        }
    } finally { root.deleteRecursively() }
    println("PASS receipt transport composition, fresh scope, independent evidence, replacement and durable recovery")
}
