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

private class BaselineCompletionKeys : K.KeyBackend {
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
    fun id(n:Long)=UUID(0,n)
    val day=LocalDate.parse("2026-12-10")
    val key=P.Key(id(1),id(2),day)
    val account=Q.AccountScope(key.organizationId,id(3))
    val status=id(5);val yes=P.Evidence.CONFIRMED
    val digest=P.statusDigest(status).digest
    val operation=P.operationId(key,"0",digest)
    val ctx=P.WriteContext(key,operation,day,yes,yes,yes,yes,yes,account.actorId)
    val read=Q.ReadContext(key,operation,account.actorId,yes,yes)
    val good=P.Observation(key,P.Content.Present(digest))
    val different=P.Observation(key,P.statusDigest(id(9)))
    val exact=P.Remote(good,"1")
    val root=Files.createTempDirectory("baseline-completion-").toFile()
    try {
        M.forTest(root,BaselineCompletionKeys()).use { m ->
            val s=m.open(account,id(4),yes,true,true,0)
            check(s.reserveOrdinaryReview(key,0,status,ctx,day))
            val entry=s.recoveryRequests().single().entryId
            var local:P.Observation?=good
            var remote:P.Remote?=exact
            var context:Q.ReadContext?=read
            var persisted:P.Remote?=null
            var calls=0
            var mode="good"
            fun persist(value:P.Remote,current:()->Boolean):Boolean {
                calls++
                check(current())
                if(mode=="write-failure") return false
                persisted=value
                if(mode=="after-local-change") local=different
                if(mode=="after-remote-change") remote=P.Remote(good,"2")
                if(mode=="after-scope-loss") context=null
                if(mode=="readback-mismatch") persisted=P.Remote(different,"1")
                if(mode=="readback-missing") persisted=null
                return true
            }
            fun complete(session:M.Session=s)=session.completeAcknowledgedBaseline(key,entry,
                {context},{local},{remote},::persist,{persisted})
            check(!complete() && calls==0)
            val attempt=checkNotNull(s.beginReceiptLookup(key,entry,read))
            val raw=(W.receiptRequest(attempt).toString(Charsets.US_ASCII).dropLast(1)+
                ",\"result\":\"committed\",\"revision\":\"1\"}").toByteArray()
            val channel=W.VerifiedChannel(attempt.sessionId,account,yes,yes,
                attempt.lookup.nonce,MessageDigest.getInstance("SHA-256").digest(raw))
            check(s.reconcileReceiptReply(attempt,read,channel,200,"application/json",raw))
            fun pending(){check(s.snapshot(key)?.state==Q.State.ACKNOWLEDGED)}
            local=different;check(!complete() && calls==0);pending()
            local=good
            for(bad in listOf<P.Remote?>(null,P.Remote(different,"1"),P.Remote(good,"2"),P.Remote(good,"01"))){
                remote=bad;check(!complete() && calls==0);pending()
            }
            remote=exact;context=null;check(!complete() && calls==0);pending()
            context=read
            for(failure in listOf("write-failure","readback-mismatch","readback-missing",
                "after-local-change","after-remote-change","after-scope-loss")){
                mode=failure;local=good;remote=exact;context=read;persisted=null
                val before=calls
                check(!complete() && calls==before+1);pending()
            }
            local=good;remote=exact;context=read;mode="good"
            check(!s.completeAcknowledgedBaseline(key,id(99),{read},{good},{exact},::persist,{persisted}))
            check(!s.completeAcknowledgedBaseline(key,entry,{read},{good},{exact},{_,_->throw IllegalStateException("test")},{exact}))
            pending()
            // A second completion cannot acquire the same entry while the first is active.
            check(!s.completeAcknowledgedBaseline(key,entry,{read},{good},{exact},{_,_->
                check(!complete());false
            },{exact}))
            pending()
            lateinit var replacement:M.Session
            check(!s.completeAcknowledgedBaseline(key,entry,{read},{good},{exact},{_,current->
                replacement=m.open(account,id(7),yes,false,false,0)
                check(!current());false
            },{exact}))
            check(replacement.snapshot(key)?.state==Q.State.ACKNOWLEDGED)
            // Fixture baseline persistence is injected, not a production database adapter.
            check(complete(replacement))
            check(replacement.snapshot(key)==null)
            check(replacement.recoveryRequests().isEmpty())
            val reopened=m.open(account,id(8),yes,false,false,0)
            check(reopened.snapshot(key)==null)
            check(!complete(reopened))
        }
    } finally {root.deleteRecursively()}
    println("PASS baseline completion requires independent matching reads, persisted baseline readback and current session")
}
