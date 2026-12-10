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

import com.altamam.app.security.AttendanceMutationSession as M
import com.altamam.app.security.AttendanceSyncQueue as Q
import com.altamam.app.security.SyncQueueKeyStore as K
import com.altamam.app.security.OrdinaryEditReservation
import java.nio.file.Files
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

private class RecoveryEditFake(url: URL, val respond: (Map<String,Any?>) -> String) : HttpsURLConnection(url) {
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


private class BoundRecoveryKeys : K.KeyBackend {
    val entries = mutableMapOf<String,SecretKey>()
    var failAlias: String? = null
    override fun exists(alias: String) = alias in entries
    override fun load(alias: String) = if (alias == failAlias) null else entries[alias]
    override fun create(alias: String): SecretKey {
        check(!exists(alias)); check(alias != failAlias)
        return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { entries[alias] = it }
    }
}
fun main() {
    fun id(n: Long)=UUID(0,n)
    val org=id(3); val actor=id(4); val sid=id(2); val employee=id(5); val ticket=id(6); val status=id(7)
    val day=LocalDate.parse("2026-12-09")
    val origin="https://pilot.example"
    val config=C.validate("abcdefghijklmnopqrst","sb_publishable_0123456789abcdef0123456789")!!
    val identity="""{"id":"$actor","email":"ahmed@bingattban.com","aud":"authenticated","role":"authenticated","is_anonymous":false}"""
    val claims="""{"iss":"${config.endpoint}/auth/v1","sub":"$actor","session_id":"$sid","aud":"authenticated","role":"authenticated","is_anonymous":false}"""
    val token="abc."+java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())+".ghi"
    val sessionReply="""{"user":$identity,"token_type":"bearer","access_token":"$token","refresh_token":"refresh1","expires_in":60}"""
    val catalog="""[{"organization_id":"$org","id":"$status","name":"حاضر","symbol":"ح","color_hex":"#123456","archived":false}]"""
    val key=P.Key(org,employee,day)
    val yes=P.Evidence.CONFIRMED
    val operation=P.operationId(key,"0",P.statusDigest(status).digest)
    val context=P.WriteContext(key,operation,day,yes,yes,yes,yes,yes,actor)
    fun echo(req:Map<String,Any?>, suffix:String):String =
        req.entries.joinToString(",", "{", ",") { (k,v) -> "\"$k\":\"$v\"" } + suffix + "}"
    fun good(req:Map<String,Any?>):String = if(req["action"]=="begin")
        echo(req,"\"result\":\"opened\",\"ticket_id\":\"$ticket\",\"revision\":\"0\",\"current_status_id\":null")
    else echo(req,"\"result\":\"committed\",\"revision\":\"1\"")
    for (mode in listOf("commit","uncertain","refused","exception","wrong-session","day-changed","scope-lost","cancelled")) {
        val root=Files.createTempDirectory("bound-edit-recovery-").toFile()
        try {
            M.forTest(root,BoundRecoveryKeys()).use { m ->
                val account=Q.AccountScope(org,actor)
                val s=m.open(account,if(mode=="wrong-session") id(99) else sid,yes,true,true,0)
                var visible=true
                var today=day
                var reservations=0
                val calls=mutableListOf<RecoveryEditFake>()
                val a=A(config,{1000L}) { req,_ ->
                    val payload=when {
                        req.method=="POST" -> sessionReply
                        req.url.endsWith("/auth/v1/user") -> identity
                        req.url.contains("/at_memberships?") -> """[{"organization_id":"$org","user_id":"$actor","role":"supervisor","active":true}]"""
                        req.url.contains("/at_statuses?") -> catalog
                        req.url.contains("/at_attendance?") -> "[]"
                        req.url.contains("order=id.asc") -> """[{"organization_id":"$org","id":"$employee","employee_code":"101","full_name":"أحمد","rank":"TEST","shift_id":"$ticket","active":true}]"""
                        req.url.contains("/at_employees?") -> if(visible) """[{"organization_id":"$org","id":"$employee"}]""" else "[]"
                        else -> error("unexpected route")
                    }
                    T.Result.Reply(200,payload.toByteArray())
                }
                val role=S.MembershipRole.SUPERVISOR
                check(a.loginForOrganization("ahmed","test123",org) is A.Result.MembershipObserved)
                val board=a.readDailyBoard(org,role,day) as A.Result.DailyBoardObserved
                val review=checkNotNull(a.reviewDailyEdit(board,employee,status,day))
                val reserve: (OrdinaryEditReservation)->Boolean = { r ->
                    reservations++
                    check(calls.size==1)
                    check(r.organizationId==org && r.actorId==actor && r.sessionId==sid &&
                        r.employeeId==employee && r.day==day && r.ticketId==ticket &&
                        r.baseRevision==0L && r.statusId==status)
                    when(mode) {
                        "refused" -> false
                        "exception" -> throw java.io.IOException("synthetic disk failure")
                        else -> {
                            val saved=s.reserveBoundOrdinaryReview(r,context,today)
                            if(mode=="day-changed") today=day.plusDays(1)
                            if(mode=="cancelled") a.clear()
                            saved
                        }
                    }
                }
                check(a.prepareRecoverableReviewedEdit(review,origin,{today},reserve)==null)
                val edit=checkNotNull(a.prepareRecoverableReviewedEdit(review,origin,{today},reserve) { url ->
                    if(calls.isNotEmpty()) {
                        check(s.recoveryRequests().single().operationId==operation)
                        check(s.snapshot(key)?.state==Q.State.REVIEW)
                    }
                    RecoveryEditFake(url,::good).apply {
                        if(calls.isNotEmpty() && mode=="uncertain") this.status=503
                    }.also { calls.add(it) }
                })
                check(edit.open()===A.ReviewOutcome.Ready && reservations==0 && calls.size==1)
                if(mode=="scope-lost") visible=false
                val result=edit.save()
                when(mode) {
                    "commit" -> check(result==A.ReviewOutcome.Saved(1L) && calls.size==2)
                    "uncertain" -> check(result===A.ReviewOutcome.Unconfirmed && calls.size==2)
                    else -> check(result===A.ReviewOutcome.NotSent && calls.size==1)
                }
                check(reservations==if(mode=="scope-lost") 0 else 1)
                check(edit.save()===A.ReviewOutcome.NotSent)
                val next=m.open(account,id(100),yes,false,false,0)
                if(mode in listOf("commit","uncertain","day-changed","cancelled")) {
                    val r=next.recoveryRequests().single()
                    check(r.actorId==actor && r.operationId==operation && r.action==Q.RecoveryAction.LOOKUP_RECEIPT)
                } else check(next.keys().isEmpty())
            }
        } finally { root.deleteRecursively() }
        println("PASS guarded recovery $mode")
    }
}
