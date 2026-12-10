import com.altamam.app.security.AttendanceMutationSession as M
import com.altamam.app.security.AttendanceFenceWire as W
import com.altamam.app.security.AttendanceSyncQueue as Q
import com.altamam.app.security.AttendanceSyncPreflight as P
import com.altamam.app.security.AttendanceOverridePreflight as O
import com.altamam.app.security.SyncQueueKeyStore as K
import com.altamam.app.security.OverrideJournalKeyStore as J
import com.altamam.app.security.CloudEditPolicy as C
import com.altamam.app.model.UserRole
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

private class OrdinaryReviewRecoveryKeys : K.KeyBackend {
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
    val today = LocalDate.parse("2026-11-29")
    val key = P.Key(UUID(1,1), UUID(2,2),today)
    val a = Q.AccountScope(key.organizationId,UUID(3,3)); val b = Q.AccountScope(key.organizationId,UUID(8,8))
    val c = Q.AccountScope(UUID(9,9),a.actorId)
    val session = UUID(4,4); val newer = UUID(5,5); val yes = P.Evidence.CONFIRMED
    val p = O.Proposal(key,a.actorId,session,UUID(6,6),UUID(7,7),2)
    val conflict = C.Conflict(p.ticketId,7,UserRole.SUPERVISOR,"attendance",true)
    val context = P.WriteContext(key,P.operationId(key,"7",P.statusDigest(p.statusId).digest),today,yes,yes,yes,yes,yes,a.actorId)
    val request = checkNotNull(O.confirm(checkNotNull(O.review(p,conflict,UserRole.ADMIN,yes)),p,conflict,UserRole.ADMIN,context,today,true))
    val read = Q.ReadContext(key,request.operationId,a.actorId,yes,yes)
    val receipt = Q.Receipt(key,request.operationId,request.content,"8",a.actorId,"7",yes)
    val settled = P.Observation(key,request.content)
    val settlement = com.altamam.app.security.ConfirmedOverrideJournal.Settlement(settled,settled,P.Remote(settled,"8"),yes,false)
    val queueKey = key.copy(employeeId = UUID(10,10))
    val base = P.Observation(queueKey,P.Content.Present("a".repeat(64)))
    val local = P.Observation(queueKey,P.Content.Present("b".repeat(64)))
    val remote = P.Remote(base,"2")
    val write = P.WriteContext(queueKey,P.operationId(queueKey,"2",(local.content as P.Content.Present).digest),today,yes,yes,yes,yes,yes,a.actorId)
    var passed=0
    fun fails(block:()->Unit) = check(runCatching(block).isFailure)
    fun test(name:String,body:(M,OrdinaryReviewRecoveryKeys,File)->Unit) {
        val root=Files.createTempDirectory("mutation-session-").toFile()
        try { val keys=OrdinaryReviewRecoveryKeys(); M.forTest(root,keys).use { body(it,keys,root) }; passed++; println("PASS $name") }
        finally { root.deleteRecursively() }
    }
    test("ordinary review reservation is durable and never sendable") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0)
        val desired=UUID(11,11)
        val digest=P.statusDigest(desired).digest
        val operation=P.operationId(key,"0",digest)
        val ctx=P.WriteContext(key,operation,today,yes,yes,yes,yes,yes,a.actorId)
        val foreign=P.WriteContext(key,operation,today,yes,yes,yes,yes,yes,b.actorId)
        val unknown=P.WriteContext(key,operation,today,yes,P.Evidence.UNKNOWN,yes,yes,yes,a.actorId)
        val stale=P.WriteContext(key,operation,today.minusDays(1),yes,yes,yes,yes,yes,a.actorId)
        check(!s.reserveOrdinaryReview(key,0,desired,foreign,today))
        check(!s.reserveOrdinaryReview(key,0,desired,unknown,today))
        check(!s.reserveOrdinaryReview(key,0,desired,stale,today))
        check(!s.reserveOrdinaryReview(key,1,desired,ctx,today))
        check(!s.reserveOrdinaryReview(key,0,UUID(0,0),ctx,today))
        check(!s.reserveOrdinaryReview(key,Long.MAX_VALUE,desired,ctx,today))
        check(s.keys().isEmpty())
        check(s.reserveOrdinaryReview(key,0,desired,ctx,today))
        check(!s.reserveOrdinaryReview(key,0,desired,ctx,today))
        check(s.reserveOverride(request,context,today)==null)
        val t=m.open(a,newer,yes,false,false,0)
        val r=t.recoveryRequests().single()
        check(r.key==key && r.actorId==a.actorId && r.operationId==operation && r.digest==digest)
        check(r.expectedRevision=="0" && r.attempts==1 && r.action==Q.RecoveryAction.LOOKUP_RECEIPT)
        check(t.snapshot(key)?.state==Q.State.REVIEW)
        val proposed=P.Observation(key,P.statusDigest(desired))
        val absent=P.Remote(P.Observation(key,P.Content.Absent),"0")
        check(t.claim(proposed,absent,null,ctx,100000,today)==null)
        val rc=Q.ReadContext(key,operation,a.actorId,yes,yes)
        check(!t.reconcile(checkNotNull(t.beginLookup(key,r.entryId,rc)),rc,null))
        check(!t.removeTerminal(key,r.entryId))
        val wrong=Q.Receipt(key,operation,P.statusDigest(desired),"2",a.actorId,"0",yes)
        check(!t.reconcile(checkNotNull(t.beginLookup(key,r.entryId,rc)),rc,wrong))
        val exact=Q.Receipt(key,operation,P.statusDigest(desired),"1",a.actorId,"0",yes)
        check(t.reconcile(checkNotNull(t.beginLookup(key,r.entryId,rc)),rc,exact))
        check(t.recoveryRequests().single().action==Q.RecoveryAction.VERIFY_BASELINE)
        check(!t.reserveOrdinaryReview(key,0,desired,ctx,today))
    }
    test("ordinary review cannot overlap override or another account") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0)
        val desired=UUID(11,11)
        val ctx=P.WriteContext(key,P.operationId(key,"0",P.statusDigest(desired).digest),today,yes,yes,yes,yes,yes,a.actorId)
        check(s.reserveOverride(request,context,today)===request)
        check(!s.reserveOrdinaryReview(key,0,desired,ctx,today))
        check(s.keys().isEmpty())
        val t=m.open(b,newer,yes,true,true,0)
        check(!t.reserveOrdinaryReview(key,0,desired,ctx,today))
        check(t.keys().isEmpty())
    }
    println("PASS ordinary review recovery: $passed groups")
}
