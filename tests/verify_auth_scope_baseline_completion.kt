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

private class AuthScopeBaselineKeys : K.KeyBackend {
    val entries = mutableMapOf<String,SecretKey>()
    var failAlias: String? = null
    override fun exists(alias: String) = alias in entries
    override fun load(alias: String) = if (alias == failAlias) null else entries[alias]
    override fun create(alias: String): SecretKey {
        check(!exists(alias)); check(alias != failAlias)
        return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { entries[alias] = it }
    }
}
private class AuthScopeLocalDb : SQLiteDatabase() {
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
    val config=C.validate("abcdefghijklmnopqrst","sb_publishable_0123456789abcdef0123456789")!!
    val identity="""{"id":"$actor","email":"ahmed@bingattban.com","aud":"authenticated","role":"authenticated","is_anonymous":false}"""
    val claims="""{"iss":"${config.endpoint}/auth/v1","sub":"$actor","session_id":"$sid","aud":"authenticated","role":"authenticated","is_anonymous":false}"""
    val token="abc."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".ghi"
    val loginReply="""{"user":$identity,"token_type":"bearer","access_token":"$token","refresh_token":"refresh1","expires_in":60}"""
    val db=AuthScopeLocalDb()
    var reads=0;var mode="good";var role="supervisor";var visible=true;var clock=1000L;var scopeCalls=0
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
    val root=Files.createTempDirectory("composed-baseline-").toFile()
    try {
        val keys=AuthScopeBaselineKeys()
        val factory=K.forTest(root,keys)
        M.forTest(root,keys).use { m ->
            val s=m.open(account,sid,yes,true,true,0,createBaseline=true)
            check(s.reserveOrdinaryReview(key,0,status,write,day))
            val entry=s.recoveryRequests().single().entryId
            val attempt=checkNotNull(s.beginReceiptLookup(key,entry,read))
            val raw=(W.receiptRequest(attempt).toString(Charsets.US_ASCII).dropLast(1)+
                ",\"result\":\"committed\",\"revision\":\"1\"}").toByteArray()
            // Synthetic receipt evidence: the signed transport has its own regression suite.
            val channel=W.VerifiedChannel(attempt.sessionId,account,yes,yes,
                attempt.lookup.nonce,MessageDigest.getInstance("SHA-256").digest(raw))
            check(s.reconcileReceiptReply(attempt,read,channel,200,"application/json",raw))
            fun scopeRead(current:()->Boolean, d:LocalDate=day)=
                adapter.readAttendanceBaselineScope(org,actor,sid,F.MembershipRole.SUPERVISOR,employee,d,current)
            fun complete(scope:((()->Boolean)->BaselineScopeObserved?)?=null)=
                s.completeAuthenticatedMappedBaseline(key,entry,lineage,
                    scope ?: {current->
                        scopeCalls++
                        if(mode=="final-scope-loss" && scopeCalls==3) visible=false
                        scopeRead(current)
                    },
                    {current->readMappedLocalAttendance(db,plan,scopePlan,employee,day,current)},
                    {current->adapter.readAttendanceBaseline(org,actor,sid,F.MembershipRole.SUPERVISOR,employee,day,current)})
            fun pending(){check(s.snapshot(key)?.state==Q.State.ACKNOWLEDGED)}
            login()
            val stale=checkNotNull(scopeRead({true}))
            check(stale.isCurrent())
            val fresh=checkNotNull(scopeRead({true}))
            check(!stale.isCurrent() && fresh.isCurrent())
            adapter.clear();check(!fresh.isCurrent())
            login();val expired=checkNotNull(scopeRead({true}))
            clock=61000;check(!expired.isCurrent())
            login();check(!complete({_->stale}) && reads==0);pending()
            login();check(!complete({current->scopeRead(current,day.minusDays(1))}) && reads==0);pending()
            login();check(!complete({current->scopeRead(current)?.also{adapter.clear()}}) && reads==0);pending()
            for(failure in listOf("remote-revision","remote-content","version-first","version-last","scope-loss","final-scope-loss")){
                login();mode=failure
                check(!complete());pending()
            }
            login();mode="good"
            check(!s.completeMappedBaseline(key,entry,lineage,{read},
                {current->readMappedLocalAttendance(db,plan,scopePlan,employee,day,current)},
                {current->adapter.readAttendanceBaseline(org,actor,sid,F.MembershipRole.SUPERVISOR,employee,day,current)},
                {false}))
            pending()
            login();check(complete() && reads==2 && scopeCalls==3)
            check(s.snapshot(key)==null)
            check(db.calls==db.closed)
            s.close()
            factory.openBaseline(account,false).use { saved ->
                check(saved.read(key)?.revision=="1")
                check(saved.read(key)?.observation?.content==P.Content.Present(digest))
            }
            val reopened=m.open(account,id(10),yes,false,false,0,createBaseline=false)
            check(reopened.snapshot(key)==null)
        }
    } finally {root.deleteRecursively()}
    println("PASS fresh Auth scope baseline completion, stale proof rejection and final authorization guard")
}
