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

private class OwnedBaselineKeys : K.KeyBackend {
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
    val other=Q.AccountScope(key.organizationId,id(8))
    val status=id(5);val yes=P.Evidence.CONFIRMED
    val digest=P.statusDigest(status).digest
    val operation=P.operationId(key,"0",digest)
    val ctx=P.WriteContext(key,operation,day,yes,yes,yes,yes,yes,account.actorId)
    val read=Q.ReadContext(key,operation,account.actorId,yes,yes)
    val local=P.Observation(key,P.Content.Present(digest))
    val remote=P.Remote(local,"1")
    val root=Files.createTempDirectory("owned-baseline-").toFile()
    try {
        val keys=OwnedBaselineKeys()
        val factory=K.forTest(root,keys)
        M.forTest(root,keys).use { m ->
            val s=m.open(account,id(4),yes,true,true,0,createBaseline=true)
            check(runCatching{factory.openBaseline(account,false)}.isFailure)
            check(s.reserveOrdinaryReview(key,0,status,ctx,day))
            val entry=s.recoveryRequests().single().entryId
            val attempt=checkNotNull(s.beginReceiptLookup(key,entry,read))
            val raw=(W.receiptRequest(attempt).toString(Charsets.US_ASCII).dropLast(1)+
                ",\"result\":\"committed\",\"revision\":\"1\"}").toByteArray()
            val channel=W.VerifiedChannel(attempt.sessionId,account,yes,yes,
                attempt.lookup.nonce,MessageDigest.getInstance("SHA-256").digest(raw))
            check(s.reconcileReceiptReply(attempt,read,channel,200,"application/json",raw))
            lateinit var replacement:M.Session
            check(!s.completeOwnedBaseline(key,entry,{read},{local},{
                replacement=m.open(account,id(6),yes,false,false,0,createBaseline=false)
                remote
            }))
            check(replacement.snapshot(key)?.state==Q.State.ACKNOWLEDGED)
            check(!s.completeOwnedBaseline(key,entry,{read},{local},{remote}))
            check(!s.connectionLost())
            check(runCatching{factory.openBaseline(account,false)}.isFailure)
            check(replacement.completeOwnedBaseline(key,entry,{read},{local},{remote}))
            check(replacement.snapshot(key)==null)
            val switched=m.open(other,id(7),yes,true,true,0,createBaseline=true)
            check(!replacement.completeOwnedBaseline(key,entry,{read},{local},{remote}))
            factory.openBaseline(account,false).use { store ->
                check(store.read(key)?.revision=="1")
            }
            check(runCatching{factory.openBaseline(other,false)}.isFailure)
            check(switched.connectionLost())
            factory.openBaseline(other,false).use { check(it.read(key)==null) }
            val old=m.open(account,id(9),yes,false,false,0,createBaseline=false)
            // Duplicate provisioning must invalidate the previous session and release all locks.
            check(runCatching{m.open(account,id(10),yes,false,false,0,createBaseline=true)}.isFailure)
            check(!old.connectionLost())
            factory.openBaseline(account,false).use { check(it.read(key)?.revision=="1") }
            val reopened=m.open(account,id(11),yes,false,false,0,createBaseline=false)
            check(reopened.snapshot(key)==null)
            reopened.close()
            factory.openBaseline(account,false).use { check(it.read(key)?.revision=="1") }
            val legacy=m.open(account,id(12),yes,false,false,0)
            check(!legacy.completeOwnedBaseline(key,entry,{read},{local},{remote}))
        }
    } finally {root.deleteRecursively()}
    println("PASS session-owned baseline, replacement, account switch, failed open and lock release")
}
