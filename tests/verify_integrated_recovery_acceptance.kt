import com.altamam.app.security.AttendanceReceiptClient as R
import com.altamam.app.security.AttendanceEditClient as E
import com.altamam.app.security.StrictCloudJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.altamam.app.data.local.MigrationIdentityMap as I
import com.altamam.app.data.local.MigrationSourceSnapshot as S
import com.altamam.app.data.local.readMappedLocalAttendance
import com.altamam.app.security.CloudAuthAdapter as A
import com.altamam.app.security.CloudAuthTransport as T
import com.altamam.app.security.CloudServerConfig as C
import com.altamam.app.security.CloudSessionPreflight as F
import com.altamam.app.security.BaselineAttendanceObserved
import com.altamam.app.security.BaselineScopeObserved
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

private class IntegratedRecoveryKeys : K.KeyBackend {
    val entries = mutableMapOf<String,SecretKey>()
    var failAlias: String? = null
    override fun exists(alias: String) = alias in entries
    override fun load(alias: String) = if (alias == failAlias) null else entries[alias]
    override fun create(alias: String): SecretKey {
        check(!exists(alias)); check(alias != failAlias)
        return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { entries[alias] = it }
    }
}
private class IntegratedRecoveryDb : SQLiteDatabase() {
    var rows: List<List<Any?>> = listOf(listOf("0007","2026-12-10","present",7L))
    var calls=0
    var closed=0
    var fail=false
    override fun rawQuery(sql:String,args:Array<String>?):Cursor {
        calls++
        check(args!!.contentEquals(arrayOf("0007","2026-12-10")))
        check(sql.contains("LIMIT 2") && sql.contains("integrity_restore_mode"))
        if(fail) error("private")
        return object:Cursor {
            var i=-1
            override fun moveToNext()=++i<rows.size
            override fun getString(j:Int)=rows[i][j] as String
            override fun getLong(j:Int)=rows[i][j] as Long
            override fun getType(j:Int)=when(rows[i][j]){
                is String->Cursor.FIELD_TYPE_STRING
                is Long->Cursor.FIELD_TYPE_INTEGER
                else->Cursor.FIELD_TYPE_NULL
            }
            override fun close(){closed++}
        }
    }
    override fun execSQL(sql:String){error("unexpected write")}
    override fun execSQL(sql:String,bindArgs:Array<out Any?>){error("unexpected write")}
}

private class IntegratedReceiptFake(url: URL, val respond: (Map<String,Any?>)->String): HttpsURLConnection(url) {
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
    val org=id(1);val actor=id(2);val sid=id(3);val lineage=id(4)
    val scopePlan=I.Scope(org,lineage);val day=LocalDate.parse("2026-12-10")
    val plan=I.build(scopePlan,S.Snapshot(I.Kind.values().associate{kind->
        kind.table to (when(kind){
            I.Kind.EMPLOYEE->listOf("0007","7")
            I.Kind.STATUS->listOf("present","absent")
            else->emptyList()
        }).map{S.Row(mapOf("id" to it))}
    })){}
    val employee=plan.resolve(I.Kind.EMPLOYEE,"0007")
    val status=plan.resolve(I.Kind.STATUS,"present")
    val key=P.Key(org,employee,day);val account=Q.AccountScope(org,actor)
    val yes=P.Evidence.CONFIRMED
    val digest=P.statusDigest(status).digest
    val operation=P.operationId(key,"0",digest)
    val write=P.WriteContext(key,operation,day,yes,yes,yes,yes,yes,actor)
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
    val loginReply="""{"user":$identity,"token_type":"bearer","access_token":"$token","refresh_token":"refresh1","expires_in":60}"""
    val db=IntegratedRecoveryDb()
    var reads=0;var mode="good";var role="supervisor";var visible=true;var clock=1000L;var scopeCalls=0
    var receiptCalls=0;var receiptMode="good"
    val good=listOf<Any?>("0007",day.toString(),"present",7L)
    val adapter=A(config,{clock}) { req,_ ->
        val payload=when {
            req.method=="POST" -> loginReply
            req.url.endsWith("/auth/v1/user") -> identity
            req.url.contains("/at_memberships?") -> """[{"organization_id":"$org","user_id":"$actor","role":"$role","active":true}]"""
            req.url.contains("/at_employees?") -> if(visible) """[{"organization_id":"$org","id":"$employee"}]""" else "[]"
            req.url.contains("/at_attendance?") -> {
                reads++
                if(mode=="version-first" && reads==1 || mode=="version-last" && reads==2)
                    db.rows=listOf(listOf("0007",day.toString(),"present",8L))
                if(mode=="scope-loss") visible=false
                val revision=if(mode=="remote-revision") 2 else 1
                val cloudStatus=if(mode=="remote-content") plan.resolve(I.Kind.STATUS,"absent") else status
                """[{"organization_id":"$org","employee_id":"$employee","official_date":"$day","status_id":"$cloudStatus","revision":$revision}]"""
            }
            else -> error("unexpected route")
        }
        T.Result.Reply(200,payload.toByteArray())
    }
    fun login() {
        adapter.clear();reads=0;scopeCalls=0;clock=1000;role="supervisor";visible=true;db.rows=listOf(good)
        check(adapter.loginForOrganization("ahmed","test123",org) is A.Result.MembershipObserved)
    }
    fun sign(raw:ByteArray)=java.security.Signature.getInstance("SHA256withRSA").run{
        initSign(pair.private)
        update(("altamam-receipt-attestation-v1\n"+deployment+"\n").toByteArray(Charsets.US_ASCII))
        update(raw);sign()
    }
    fun encode(f:Map<String,Any?>)=f.entries.joinToString(",","{","}"){(k,v)->"\"$k\":\"$v\""}
    fun exchange(request:ByteArray,current:()->Boolean):R.Result =
        adapter.readAttendanceReceipt(org,F.MembershipRole.SUPERVISOR,employee,request,
            "https://pilot.example",current,true){url->
            receiptCalls++
            IntegratedReceiptFake(url){fields->
                val raw=encode(fields+mapOf("result" to "committed","revision" to "1")).toByteArray(Charsets.US_ASCII)
                val sig=sign(raw)
                if(receiptMode=="tampered") sig[0]=(sig[0].toInt() xor 1).toByte()
                val envelope=encode(mapOf("protocol" to "attendance-receipt-attestation-v1",
                    "receipt" to java.util.Base64.getEncoder().encodeToString(raw),
                    "signature" to java.util.Base64.getEncoder().encodeToString(sig)))
                when(receiptMode){
                    "unsigned" -> raw.toString(Charsets.US_ASCII)
                    "scope-lost" -> {visible=false;envelope}
                    "logout" -> {adapter.clear();envelope}
                    else -> envelope
                }
            }
        }
    val root=Files.createTempDirectory("integrated-recovery-").toFile()
    try {
        val keys=IntegratedRecoveryKeys()
        val factory=K.forTest(root,keys)
        M.forTest(root,keys).use { m ->
            val s=m.open(account,sid,yes,true,true,0,createBaseline=true)
            check(s.reserveOrdinaryReview(key,0,status,write,day))
            val entry=s.recoveryRequests().single().entryId
            fun scopeRead(current:()->Boolean) =
                adapter.readAttendanceBaselineScope(org,actor,sid,F.MembershipRole.SUPERVISOR,employee,day,current)
            fun receiptContext(): Q.ReadContext? {
                val scope=scopeRead { true } ?: return null
                return if(scope.isCurrent() && scope.organizationId==org &&
                    scope.actorId==actor && scope.sessionId==sid &&
                    scope.employeeId==employee && scope.day==day) read else null
            }
            fun complete(session:M.Session)=session.completeAuthenticatedMappedBaseline(key,entry,lineage,
                {current->
                    scopeCalls++
                    if(mode=="final-scope-loss" && scopeCalls==3) visible=false
                    scopeRead(current)
                },
                {current->readMappedLocalAttendance(db,plan,scopePlan,employee,day,current)},
                {current->adapter.readAttendanceBaseline(org,actor,sid,F.MembershipRole.SUPERVISOR,employee,day,current)})
            login()
            check(!complete(s) && reads==0 && scopeCalls==0)
            check(!s.recoverSignedReceipt(key,entry,null,::receiptContext,::exchange))
            check(receiptCalls==0)
            for(failure in listOf("unsigned","tampered","scope-lost","logout")){
                login();receiptMode=failure
                val before=receiptCalls
                check(!s.recoverSignedReceipt(key,entry,approval,::receiptContext,::exchange))
                check(receiptCalls==before+1)
                check(s.snapshot(key)?.state==Q.State.REVIEW)
                check(!complete(s) && reads==0)
            }
            login();receiptMode="good"
            check(!s.recoverSignedReceipt(key,entry,wrong,::receiptContext,::exchange))
            check(s.snapshot(key)?.state==Q.State.REVIEW)
            login()
            check(s.recoverSignedReceipt(key,entry,approval,::receiptContext,::exchange))
            check(s.snapshot(key)?.state==Q.State.ACKNOWLEDGED)
            check(s.recoveryRequests().single().action==Q.RecoveryAction.VERIFY_BASELINE)
            check(reads==0)
            val receiptCount=receiptCalls
            s.close()
            val reopened=m.open(account,sid,yes,false,false,0,createBaseline=false)
            check(reopened.snapshot(key)?.state==Q.State.ACKNOWLEDGED)
            check(reopened.recoveryRequests().single().acknowledgedRevision=="1")
            for(failure in listOf("remote-revision","remote-content","version-first","version-last","scope-loss","final-scope-loss")){
                login();mode=failure
                check(!complete(reopened))
                check(reopened.snapshot(key)?.state==Q.State.ACKNOWLEDGED)
                check(receiptCalls==receiptCount)
            }
            login();mode="good"
            check(!reopened.recoverSignedReceipt(key,entry,approval,::receiptContext,::exchange))
            check(receiptCalls==receiptCount)
            check(complete(reopened) && reads==2 && scopeCalls==3)
            check(reopened.snapshot(key)==null && reopened.recoveryRequests().isEmpty())
            check(db.calls==db.closed)
            reopened.close()
            factory.openBaseline(account,false).use { saved ->
                check(saved.read(key)?.revision=="1")
                check(saved.read(key)?.observation?.content==P.Content.Present(digest))
            }
            val final=m.open(account,id(10),yes,false,false,0,createBaseline=false)
            check(final.snapshot(key)==null)
            check(!complete(final))
            check(receiptCalls==receiptCount)
        }
    } finally {root.deleteRecursively()}
    println("PASS integrated signed receipt, fresh Auth scope, mapped local and remote baseline, durable restart and settlement")
}
