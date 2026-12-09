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

private class MutationKeys : K.KeyBackend {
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
    fun test(name:String,body:(M,MutationKeys,File)->Unit) {
        val root=Files.createTempDirectory("mutation-session-").toFile()
        try { val keys=MutationKeys(); M.forTest(root,keys).use { body(it,keys,root) }; passed++; println("PASS $name") }
        finally { root.deleteRecursively() }
    }
    test("switch account and organization closes both handles and preserves records") { m,keys,_ ->
        val s=m.open(a,session,yes,true,true,0)
        check(s.enqueue(local,remote,base)==Q.Enqueue.ADDED); check(s.reserveOverride(request,context,today)===request)
        val t=m.open(b,newer,yes,true,true,0); fails { s.keys() }; fails { s.pendingOverrides() }
        check(t.keys().isEmpty() && t.pendingOverrides().isEmpty()); check(t.reserveOverride(request,context,today)==null)
        val u=m.open(c,newer,yes,true,true,0); fails { t.overrideUsage() }; check(u.keys().isEmpty())
        val r=m.open(a,newer,yes,false,false,0); check(r.keys()==listOf(queueKey) && r.pendingOverrides().single().operationId==request.operationId)
        check(keys.entries.size==6)
    }
    test("stale close cannot close newer session") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); val t=m.open(a,newer,yes,false,false,0)
        s.close(); check(t.keys().isEmpty() && t.overrideUsage().pending==0)
        t.close(); t.close(); fails { t.keys() }; fails { t.overrideUsage() }
        m.open(a,session,yes,false,false,0).close()
    }
    test("invalid switch closes both without provisioning") { m,keys,_ ->
        val s=m.open(a,session,yes,true,true,0)
        fails { m.open(b,newer,P.Evidence.UNKNOWN,true,true,0) }; fails { s.keys() }; fails { s.overrideUsage() }
        fails { m.open(b,UUID(0,0),yes,true,true,0) }; fails { m.open(b,newer,yes,true,true,-1) }
        check(keys.entries.size==2); m.open(a,newer,yes,false,false,0).close()
    }
    test("second store fails after queue opens; release first lock and preserve files") { m,keys,root ->
        val old=m.open(a,session,yes,true,true,0)
        keys.failAlias=J.aliasFor(b)
        fails { m.open(b,newer,yes,true,true,0) }; fails { old.keys() }; fails { old.overrideUsage() }
        check(keys.entries.size==3)
        K.forTest(root,keys).openAccount(b,false,0).use { check(it.keys().isEmpty()) }
        keys.failAlias=null
        val recovered=m.open(b,newer,yes,false,true,0); check(recovered.keys().isEmpty() && recovered.overrideUsage().pending==0)
        check(keys.entries.size==4)
    }
    test("first store fails without opening or creating journal") { m,keys,_ ->
        val s=m.open(a,session,yes,true,true,0)
        keys.failAlias=K.aliasFor(K.accountIdentity(b)); fails { m.open(b,newer,yes,true,true,0) }
        fails { s.keys() }; fails { s.overrideUsage() }; check(!keys.exists(J.aliasFor(b)))
    }
    test("old claim and lookup rejected after same account session replacement") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); check(s.enqueue(local,remote,base)==Q.Enqueue.ADDED)
        val claim=checkNotNull(s.claim(local,remote,base,write,0,today))
        check(s.reserveOverride(request,context,today)===request)
        val lookup=checkNotNull(s.beginOverrideLookup(request.operationId,read))
        val t=m.open(a,newer,yes,false,false,0)
        fails { s.hold(claim) }; fails { s.reconcileOverride(lookup,receipt,read,settlement) }
        check(!t.hold(claim) && t.snapshot(queueKey)?.state==Q.State.REVIEW)
        check(!t.reconcileOverride(lookup,receipt,read,settlement) && t.reserveOverride(request,context,today)==null)
        check(t.reconcileOverride(checkNotNull(t.beginOverrideLookup(request.operationId,read)),receipt,read,settlement))
        check(t.overrideUsage().confirmed==1)
    }
    test("operation exception invalidates both and reopening preserves records") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); check(s.enqueue(local,remote,base)==Q.Enqueue.ADDED)
        fails { s.claim(local,remote,base,write,-1,today) }; fails { s.keys() }; fails { s.overrideUsage() }
        val t=m.open(a,newer,yes,false,false,0); check(t.keys()==listOf(queueKey) && t.overrideUsage().pending==0)
    }
    test("failed second open with competing journal releases queue") { m,keys,root ->
        m.open(a,session,yes,true,true,0).close()
        J.forTest(root,keys).use { other ->
            other.openSession(a,session,yes,false)
            fails { m.open(a,newer,yes,false,false,0) }
            K.forTest(root,keys).openAccount(a,false,0).use { check(it.keys().isEmpty()) }
        }
        m.open(a,newer,yes,false,false,0).close()
    }
    val sameBase = P.Observation(key,base.content)
    val sameLocal = P.Observation(key,local.content)
    val sameRemote = P.Remote(sameBase,"2")
    val sameWrite = P.WriteContext(key,P.operationId(key,"2",(sameLocal.content as P.Content.Present).digest),today,yes,yes,yes,yes,yes,a.actorId)
    test("queue owns key through waiting in-flight review and restart") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0)
        check(s.enqueue(sameLocal,sameRemote,sameBase)==Q.Enqueue.ADDED)
        check(s.writeBlockers(key)==setOf(M.WriteBlocker.QUEUE_ENTRY))
        check(s.reserveOverride(request,context,today)==null && s.overrideUsage().pending==0)
        val claim=checkNotNull(s.claim(sameLocal,sameRemote,sameBase,sameWrite,0,today))
        check(s.reserveOverride(request,context,today)==null)
        check(s.hold(claim)); check(s.reserveOverride(request,context,today)==null)
        val t=m.open(a,session,yes,false,false,0)
        check(t.snapshot(key)?.state==Q.State.REVIEW)
        check(t.reserveOverride(request,context,today)==null)
        check(!t.removeTerminal(key,checkNotNull(t.snapshot(key)).entryId))
    }
    test("acknowledged queue blocks until matching baseline removal") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0)
        check(s.enqueue(sameLocal,sameRemote,sameBase)==Q.Enqueue.ADDED)
        val claim=checkNotNull(s.claim(sameLocal,sameRemote,sameBase,sameWrite,0,today))
        val qReceipt=Q.Receipt(key,claim.operationId,sameLocal.content as P.Content.Present,"3",a.actorId,"2",yes)
        val qRead=Q.ReadContext(key,claim.operationId,a.actorId,yes,yes)
        check(s.acknowledge(claim,qReceipt)); check(s.reserveOverride(request,context,today)==null)
        val entry=checkNotNull(s.snapshot(key)).entryId
        check(!s.removeAcknowledged(key,entry,sameBase,sameRemote,qRead))
        check(s.removeAcknowledged(key,entry,sameLocal,P.Remote(sameLocal,"3"),qRead))
        check(s.writeBlockers(key).isEmpty()); check(s.reserveOverride(request,context,today)===request)
    }
    test("pending override blocks queue across restart until matching receipt") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0)
        check(s.reserveOverride(request,context,today)===request)
        check(s.writeBlockers(key)==setOf(M.WriteBlocker.PENDING_OVERRIDE))
        check(s.enqueue(sameLocal,sameRemote,sameBase)==Q.Enqueue.CONFLICT)
        check(s.claim(sameLocal,sameRemote,sameBase,sameWrite,0,today)==null)
        check(s.enqueue(local,remote,base)==Q.Enqueue.ADDED)
        val t=m.open(a,newer,yes,false,false,0)
        check(t.enqueue(sameLocal,sameRemote,sameBase)==Q.Enqueue.CONFLICT)
        check(!t.reconcileOverride(checkNotNull(t.beginOverrideLookup(request.operationId,read)),null,read))
        check(t.writeBlockers(key)==setOf(M.WriteBlocker.PENDING_OVERRIDE))
        check(t.reconcileOverride(checkNotNull(t.beginOverrideLookup(request.operationId,read)),receipt,read,settlement))
        check(t.writeBlockers(key).isEmpty()); check(t.overrideUsage().confirmed==1)
        check(t.enqueue(sameLocal,sameRemote,sameBase)==Q.Enqueue.ADDED)
    }
    test("receipt without verified baseline keeps both write paths blocked after restart") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0)
        check(s.reserveOverride(request,context,today)===request)
        check(!s.reconcileOverride(checkNotNull(s.beginOverrideLookup(request.operationId,read)),receipt,read))
        val t=m.open(a,newer,yes,false,false,0)
        check(t.pendingOverrides().single().operationId==request.operationId)
        check(t.enqueue(sameLocal,sameRemote,sameBase)==Q.Enqueue.CONFLICT)
        check(t.claim(sameLocal,sameRemote,sameBase,sameWrite,0,today)==null)
        check(t.reconcileOverride(checkNotNull(t.beginOverrideLookup(request.operationId,read)),receipt,read,settlement))
        check(t.writeBlockers(key).isEmpty())
    }
    test("legacy overlap allows lookup but never a new claim") { m,keys,root ->
        K.forTest(root,keys).openAccount(a,true,0).use { q ->
            check(q.enqueue(sameLocal,sameRemote,sameBase)==Q.Enqueue.ADDED)
        }
        J.forTest(root,keys).use { j ->
            check(j.openSession(a,session,yes,true).reserve(request,context,today)===request)
        }
        val s=m.open(a,session,yes,false,false,0)
        check(s.writeBlockers(key)==setOf(M.WriteBlocker.QUEUE_ENTRY,M.WriteBlocker.PENDING_OVERRIDE))
        check(s.enqueue(sameLocal,sameRemote,sameBase)==Q.Enqueue.CONFLICT)
        check(s.claim(sameLocal,sameRemote,sameBase,sameWrite,0,today)==null)
        check(s.snapshot(key)?.attempts==0)
        check(s.reconcileOverride(checkNotNull(s.beginOverrideLookup(request.operationId,read)),receipt,read,settlement))
        check(s.writeBlockers(key)==setOf(M.WriteBlocker.QUEUE_ENTRY))
        check(s.snapshot(key)?.state==Q.State.REVIEW)
        check(s.claim(sameLocal,sameRemote,sameBase,sameWrite,0,today)==null)
        check(s.removeTerminal(key,checkNotNull(s.snapshot(key)).entryId))
        check(s.writeBlockers(key).isEmpty())
    }
    test("concurrent competing reservations allow only one owner") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0)
        val start=java.util.concurrent.CountDownLatch(1)
        val executor=java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val q=executor.submit<Boolean> { start.await(); s.enqueue(sameLocal,sameRemote,sameBase)==Q.Enqueue.ADDED }
            val j=executor.submit<Boolean> { start.await(); s.reserveOverride(request,context,today)!=null }
            start.countDown()
            check(q.get(10,java.util.concurrent.TimeUnit.SECONDS) xor j.get(10,java.util.concurrent.TimeUnit.SECONDS))
            check(s.writeBlockers(key).size==1)
        } finally { executor.shutdownNow() }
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
    test("recovery metadata survives rejection and restart") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0)
        check(s.enqueue(local,remote,base)==Q.Enqueue.ADDED && s.recoveryRequests().isEmpty())
        val claim=checkNotNull(s.claim(local,remote,base,write,0,today))
        check(s.recoveryRequests().isEmpty())
        check(s.recordFailure(claim,1,Q.Failure.REJECTED))
        val t=m.open(a,newer,yes,false,false,0)
        val r=t.recoveryRequests().single()
        check(r.action==Q.RecoveryAction.LOOKUP_RECEIPT && r.key==queueKey && r.operationId==claim.operationId &&
            r.digest==claim.digest && r.expectedRevision==claim.expectedRevision && r.actorId==a.actorId && r.attempts==1)
        check(!r.toString().contains(r.operationId))
        val ctx=Q.ReadContext(r.key,r.operationId,checkNotNull(r.actorId),yes,yes)
        check(!t.reconcile(checkNotNull(t.beginLookup(r.key,r.entryId,ctx)),ctx,null))
        check(!t.removeTerminal(r.key,r.entryId) && t.recoveryRequests().single().operationId==r.operationId)
        check(t.claim(local,remote,base,write,100000,today)==null)
    }
    test("unattempted recovery does not invent actor") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0)
        check(s.enqueue(local,remote,base)==Q.Enqueue.ADDED)
        val denied=P.WriteContext(queueKey,write.operationId,today,yes,P.Evidence.DENIED,yes,yes,yes,a.actorId)
        check(s.claim(local,remote,base,denied,0,today)==null)
        val r=s.recoveryRequests().single()
        check(r.action==Q.RecoveryAction.DISCARD_UNATTEMPTED && r.actorId==null && r.attempts==0)
        check(s.removeTerminal(r.key,r.entryId) && s.recoveryRequests().isEmpty())
    }
    test("unknown outcome requires exact receipt before supersession") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0)
        check(s.enqueue(sameLocal,sameRemote,sameBase)==Q.Enqueue.ADDED)
        val claim=checkNotNull(s.claim(sameLocal,sameRemote,sameBase,sameWrite,0,today))
        val t=m.open(a,newer,yes,false,false,0)
        val r=t.recoveryRequests().single()
        val ctx=Q.ReadContext(key,r.operationId,a.actorId,yes,yes)
        val fresh=P.Observation(key,P.Content.Present("c".repeat(64)))
        val observed=P.Remote(fresh,"4")
        fun release()=t.removeSupersededAcknowledged(key,r.entryId,fresh,fresh,observed,ctx,yes,true)
        check(!release())
        val wrong=Q.Receipt(key,r.operationId,sameLocal.content as P.Content.Present,"3",b.actorId,"2",yes)
        check(!t.reconcile(checkNotNull(t.beginLookup(key,r.entryId,ctx)),ctx,wrong)); check(!release())
        val good=Q.Receipt(key,claim.operationId,sameLocal.content as P.Content.Present,"3",a.actorId,"2",yes)
        check(t.reconcile(checkNotNull(t.beginLookup(key,r.entryId,ctx)),ctx,good))
        check(t.recoveryRequests().single().action==Q.RecoveryAction.VERIFY_BASELINE)
        check(release()); check(t.writeBlockers(key).isEmpty()); check(t.recoveryRequests().isEmpty())
        val u=m.open(a,session,yes,false,false,0); check(u.snapshot(key)==null)
    }
    test("supersession rejects stale or invalid revision and mismatched evidence") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0)
        check(s.enqueue(local,remote,base)==Q.Enqueue.ADDED)
        val claim=checkNotNull(s.claim(local,remote,base,write,0,today))
        val ctx=Q.ReadContext(queueKey,claim.operationId,a.actorId,yes,yes)
        check(s.acknowledge(claim,Q.Receipt(queueKey,claim.operationId,local.content as P.Content.Present,"3",a.actorId,"2",yes)))
        val id=s.recoveryRequests().single().entryId
        val fresh=P.Observation(queueKey,P.Content.Present("c".repeat(64)))
        fun release(rev:String?, l:P.Observation=fresh, bl:P.Observation=fresh,
                    observation:P.Observation=fresh, read:Q.ReadContext=ctx, evidence:P.Evidence=yes,
                    confirm:Boolean=true, entry:UUID=id)=s.removeSupersededAcknowledged(queueKey,entry,l,bl,P.Remote(observation,rev),read,evidence,confirm)
        listOf(null,"0","2","3","04","+4","v4","9223372036854775808").forEach { check(!release(it)) }
        check(!release("4",l=local)); check(!release("4",bl=base)); check(!release("4",observation=base))
        val absent=P.Observation(queueKey,P.Content.Absent)
        check(!release("4",l=absent,bl=absent,observation=absent))
        check(!release("4",read=Q.ReadContext(queueKey,claim.operationId,b.actorId,yes,yes)))
        check(!release("4",read=Q.ReadContext(queueKey,claim.operationId,a.actorId,yes,P.Evidence.UNKNOWN)))
        check(!release("4",read=Q.ReadContext(queueKey,"wrong",a.actorId,yes,yes)))
        check(!release("4",entry=UUID(11,11))); check(!release("4",evidence=P.Evidence.UNKNOWN)); check(!release("4",confirm=false))
        check(s.snapshot(queueKey)?.state==Q.State.ACKNOWLEDGED)
        check(release("4")); check(s.snapshot(queueKey)==null)
    }
    test("inconsistent historical receipt cannot use numeric supersession") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0)
        check(s.enqueue(local,remote,base)==Q.Enqueue.ADDED)
        val claim=checkNotNull(s.claim(local,remote,base,write,0,today))
        val ctx=Q.ReadContext(queueKey,claim.operationId,a.actorId,yes,yes)
        check(!s.acknowledge(claim,Q.Receipt(queueKey,claim.operationId,local.content as P.Content.Present,"5",a.actorId,"2",yes)))
        val r=s.recoveryRequests().single()
        check(!s.removeSupersededAcknowledged(queueKey,r.entryId,local,local,P.Remote(local,"6"),ctx,yes,true))
        check(s.snapshot(queueKey)?.state==Q.State.REVIEW)
    }
    fun prepareFence(s:M.Session):Q.RecoveryRequest {
        check(s.enqueue(local,remote,base)==Q.Enqueue.ADDED)
        val claim=checkNotNull(s.claim(local,remote,base,write,0,today))
        check(s.recordFailure(claim,1,Q.Failure.INDETERMINATE))
        return s.recoveryRequests().single()
    }
    fun fc(r:Q.RecoveryRequest,sid:UUID=session,actor:UUID=a.actorId,confirm:Boolean=true,evidence:P.Evidence=yes)=
        Q.FenceContext(Q.ReadContext(r.key,r.operationId,actor,evidence,yes),sid,confirm)
    fun fp(r:Q.RecoveryRequest,actor:UUID=a.actorId,op:String=r.operationId,digest:String=r.digest,
           rev:String=r.expectedRevision,k:P.Key=r.key,evidence:P.Evidence=yes)=Q.FenceProof(k,op,rev,digest,actor,evidence)
    test("fence requires persisted baseline and survives restart") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); val r=prepareFence(s); val ctx=fc(r)
        val f=checkNotNull(s.beginFence(r.key,r.entryId,ctx))
        check(f.operationId==r.operationId && f.digest==r.digest && f.actorId==a.actorId && f.sessionId==session)
        check(!f.toString().contains(r.operationId))
        check(!s.reconcileFenced(f,ctx,fp(r),local,base,remote,yes))
        check(!s.reconcileFenced(f,ctx,fp(r),base,base,remote,yes))
        val t=m.open(a,newer,yes,false,false,0); val next=fc(r,newer)
        check(!t.reconcileFenced(f,next,fp(r),base,base,remote,yes))
        val f2=checkNotNull(t.beginFence(r.key,r.entryId,next))
        check(t.reconcileFenced(f2,next,fp(r),base,base,remote,yes))
        check(!t.reconcileFenced(f2,next,fp(r),base,base,remote,yes))
        check(t.writeBlockers(r.key).isEmpty()); check(m.open(a,session,yes,false,false,0).snapshot(r.key)==null)
    }
    test("fence rejects identity, proof, session and consent mismatches") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); val r=prepareFence(s); val ctx=fc(r)
        listOf(fc(r,newer),fc(r,actor=b.actorId),fc(r,confirm=false),fc(r,evidence=P.Evidence.UNKNOWN)).forEach { check(s.beginFence(r.key,r.entryId,it)==null) }
        for (p in listOf(null,fp(r,actor=b.actorId),fp(r,op="x"),fp(r,digest="c".repeat(64)),fp(r,rev="02"),fp(r,k=key),fp(r,evidence=P.Evidence.UNKNOWN))) {
            val f=checkNotNull(s.beginFence(r.key,r.entryId,ctx))
            check(!s.reconcileFenced(f,ctx,p,base,base,remote,yes)); check(!s.reconcileFenced(f,ctx,fp(r),base,base,remote,yes))
        }
        check(s.snapshot(r.key)?.state==Q.State.REVIEW)
    }
    test("fence and lookup invalidate each other; commit wins") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); val r=prepareFence(s); val ctx=fc(r)
        val l=checkNotNull(s.beginLookup(r.key,r.entryId,ctx.read)); val f=checkNotNull(s.beginFence(r.key,r.entryId,ctx))
        val good=Q.Receipt(r.key,r.operationId,local.content as P.Content.Present,"3",a.actorId,"2",yes)
        check(!s.reconcile(l,ctx.read,good))
        val l2=checkNotNull(s.beginLookup(r.key,r.entryId,ctx.read)); check(!s.reconcileFenceCommitted(f,ctx,good))
        val f2=checkNotNull(s.beginFence(r.key,r.entryId,ctx)); val f3=checkNotNull(s.beginFence(r.key,r.entryId,ctx))
        check(!s.reconcile(l2,ctx.read,good)); check(!s.reconcileFenced(f2,ctx,fp(r),base,base,remote,yes))
        check(s.reconcileFenceCommitted(f3,ctx,good)); check(s.snapshot(r.key)?.state==Q.State.ACKNOWLEDGED)
        check(s.removeAcknowledged(r.key,r.entryId,local,P.Remote(local,"3"),ctx.read))
    }
    test("fence rejects invalid commit and baseline revisions") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); val r=prepareFence(s); val ctx=fc(r)
        fun begin()=checkNotNull(s.beginFence(r.key,r.entryId,ctx))
        for (rev in listOf("2","4","03","v3")) check(!s.reconcileFenceCommitted(begin(),ctx,Q.Receipt(r.key,r.operationId,local.content as P.Content.Present,rev,a.actorId,"2",yes)))
        for (rev in listOf(null,"0","1","02","+2","9223372036854775808")) check(!s.reconcileFenced(begin(),ctx,fp(r),base,base,P.Remote(base,rev),yes))
        for (content in listOf(P.Content.Unknown,P.Content.Absent)) {
            val obs=P.Observation(r.key,content); check(!s.reconcileFenced(begin(),ctx,fp(r),obs,obs,P.Remote(obs,"2"),yes))
        }
        check(!s.reconcileFenced(begin(),ctx,fp(r),base,base,remote,P.Evidence.UNKNOWN))
        val fresh=P.Observation(r.key,P.Content.Present("c".repeat(64)))
        check(s.reconcileFenced(begin(),ctx,fp(r),fresh,fresh,P.Remote(fresh,"4"),yes))
    }
    test("cancelled creation requires confirmed absence at revision zero") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0)
        val absent=P.Observation(queueKey,P.Content.Absent); val initial=P.Remote(absent,"0")
        check(s.enqueue(local,initial,null)==Q.Enqueue.ADDED)
        val op=P.operationId(queueKey,"0",(local.content as P.Content.Present).digest)
        val w=P.WriteContext(queueKey,op,today,yes,yes,yes,yes,yes,a.actorId)
        check(s.hold(checkNotNull(s.claim(local,initial,null,w,0,today))))
        val r=s.recoveryRequests().single(); val ctx=fc(r)
        check(!s.reconcileFenced(checkNotNull(s.beginFence(r.key,r.entryId,ctx)),ctx,fp(r),absent,absent,P.Remote(absent,"1"),yes))
        check(s.reconcileFenced(checkNotNull(s.beginFence(r.key,r.entryId,ctx)),ctx,fp(r),absent,absent,initial,yes))
    }
    test("fence excludes waiting, in-flight and override-only entries") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0)
        check(s.reserveOverride(request,context,today)===request)
        check(s.beginFence(key,UUID(44,44),Q.FenceContext(read,session,true))==null)
        check(s.enqueue(local,remote,base)==Q.Enqueue.ADDED)
        val id=checkNotNull(s.snapshot(queueKey)).entryId
        val ctx=Q.FenceContext(Q.ReadContext(queueKey,write.operationId,a.actorId,yes,yes),session,true)
        check(s.beginFence(queueKey,id,ctx)==null)
        val claim=checkNotNull(s.claim(local,remote,base,write,0,today)); check(s.beginFence(queueKey,id,ctx)==null)
        check(s.hold(claim)); check(s.beginFence(queueKey,id,ctx)!=null); check(s.pendingOverrides().size==1)
    }
    test("legacy attempted overlap cannot fence pending override") { m,keys,root ->
        K.forTest(root,keys).openAccount(a,true,0).use { q ->
            check(q.enqueue(sameLocal,sameRemote,sameBase)==Q.Enqueue.ADDED)
            check(q.hold(checkNotNull(q.claim(sameLocal,sameRemote,sameBase,sameWrite,0,today))))
        }
        J.forTest(root,keys).use { j -> check(j.openSession(a,session,yes,true).reserve(request,context,today)===request) }
        val s=m.open(a,session,yes,false,false,0); val r=s.recoveryRequests().single(); val ctx=fc(r)
        check(s.beginFence(key,r.entryId,ctx)==null)
        check(s.beginLookup(key,r.entryId,ctx.read)!=null)
        check(s.reconcileOverride(checkNotNull(s.beginOverrideLookup(request.operationId,read)),receipt,read,settlement))
        check(s.beginFence(key,r.entryId,ctx)!=null)
    }
    fun wire(f:Q.FenceAttempt,result:String="fenced",revision:String?=null):String =
        W.request(f).toString(Charsets.US_ASCII).replace("\"action\":\"fence\"", "\"result\":\"$result\"" +
            (revision?.let { ",\"revision\":\"$it\"" } ?: ""))
    fun channel(f:Q.FenceAttempt, bytes:ByteArray=wire(f).toByteArray(), sid:UUID=session,
        account:Q.AccountScope=a,auth:P.Evidence=yes,commit:P.Evidence=yes)=
        W.VerifiedChannel(sid,account,auth,commit,f.lookup.nonce,
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes))
    test("wire fenced reply is single-use") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); val r=prepareFence(s); val ctx=fc(r)
        val f=checkNotNull(s.beginFence(r.key,r.entryId,ctx)); val bytes=wire(f).toByteArray()
        check(s.reconcileFenceReply(f,ctx,channel(f),200,"application/json",bytes,base,base,remote,yes))
        check(!s.reconcileFenceReply(f,ctx,channel(f),200,"application/json",bytes,base,base,remote,yes))
        check(s.snapshot(r.key)==null)
    }
    test("wire committed reply checks exact revision and preserves acknowledgement") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); val r=prepareFence(s); val ctx=fc(r)
        for (rev in listOf("2","4","03","+3","9223372036854775808")) {
            val f=checkNotNull(s.beginFence(r.key,r.entryId,ctx))
            check(!s.reconcileFenceReply(f,ctx,channel(f,wire(f,"committed",rev).toByteArray()),200,"application/json",wire(f,"committed",rev).toByteArray(),base,base,remote,yes))
        }
        val f=checkNotNull(s.beginFence(r.key,r.entryId,ctx))
        check(s.reconcileFenceReply(f,ctx,channel(f,wire(f,"committed","3").toByteArray()),200,"application/json",wire(f,"committed","3").toByteArray(),base,base,remote,yes))
        check(s.snapshot(r.key)?.state==Q.State.ACKNOWLEDGED)
    }
    test("wire rejects unverified channel and HTTP metadata") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); val r=prepareFence(s); val ctx=fc(r)
        val f=checkNotNull(s.beginFence(r.key,r.entryId,ctx)); val bytes=wire(f).toByteArray()
        for (ch in listOf(null,channel(f,sid=newer),channel(f,account=b),channel(f,account=c),channel(f,auth=P.Evidence.UNKNOWN),channel(f,commit=P.Evidence.DENIED)))
            check(W.decode(f,ch,200,"application/json",bytes)==null)
        for (status in listOf(201,204,301,400,409,500)) check(W.decode(f,channel(f),status,"application/json",bytes)==null)
        for (type in listOf(null,"text/html","application/json; charset=iso-8859-1")) check(W.decode(f,channel(f),200,type,bytes)==null)
        check(!s.reconcileFenceReply(f,ctx,null,200,"application/json",bytes,base,base,remote,yes))
        check(!s.reconcileFenceReply(f,ctx,channel(f),200,"application/json",bytes,base,base,remote,yes))
        check(s.snapshot(r.key)?.state==Q.State.REVIEW)
    }
    test("wire rejects identity substitution and unknown fields") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); val r=prepareFence(s); val ctx=fc(r)
        val f=checkNotNull(s.beginFence(r.key,r.entryId,ctx)); val text=wire(f)
        for (value in listOf(f.lookup.nonce.toString(),session.toString(),a.actorId.toString(),r.key.employeeId.toString(),r.key.organizationId.toString(),r.key.officialDate.toString(),r.operationId,r.digest,"attendance-fence-v1"))
            check(W.decode(f,channel(f,text.replace(value,"wrong").toByteArray()),200,"application/json",text.replace(value,"wrong").toByteArray())==null)
        for (bad in listOf(text.replace("\"expected_revision\":\"2\"","\"expected_revision\":\"02\""),wire(f,"unknown"),wire(f,"fenced","3"),wire(f,"committed"),text.dropLast(1)+",\"extra\":\"x\"}"))
            check(W.decode(f,channel(f,bad.toByteArray()),200,"application/json",bad.toByteArray())==null)
    }
    test("wire rejects malformed and ambiguous JSON") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); val r=prepareFence(s); val ctx=fc(r)
        val f=checkNotNull(s.beginFence(r.key,r.entryId,ctx)); val text=wire(f)
        for (bad in listOf("", "{}",text+"{}",text.dropLast(1)+",\"result\":\"fenced\"}",text.dropLast(1)+",}",text.replace("\"fenced\"","null"),text.replace("\"fenced\"","[\"fenced\"]"),text.replace("\"fenced\"","\"fenc\\u0065d\""),"\uFEFF"+text,text+" ".repeat(W.MAX_BYTES),text.replace("fenced","fénced")))
            check(W.decode(f,channel(f,bad.toByteArray()),200,"application/json",bad.toByteArray())==null)
        check(W.decode(f,channel(f,(" \n"+text+"\t ").toByteArray()),200,"APPLICATION/JSON",(" \n"+text+"\t ").toByteArray()) is W.Outcome.Fenced)
        check(s.snapshot(r.key)?.state==Q.State.REVIEW)
    }
    test("wire late reply cannot settle replacement attempt or session") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); val r=prepareFence(s); val ctx=fc(r)
        val f=checkNotNull(s.beginFence(r.key,r.entryId,ctx)); val bytes=wire(f).toByteArray()
        val f2=checkNotNull(s.beginFence(r.key,r.entryId,ctx))
        check(!s.reconcileFenceReply(f,ctx,channel(f),200,"application/json",bytes,base,base,remote,yes))
        check(!s.reconcileFenceReply(f2,ctx,channel(f2),200,"application/json",bytes,base,base,remote,yes))
        val f3=checkNotNull(s.beginFence(r.key,r.entryId,ctx)); val next=m.open(a,newer,yes,false,false,0); val newCtx=fc(r,newer)
        check(!next.reconcileFenceReply(f3,newCtx,channel(f3),200,"application/json",wire(f3).toByteArray(),base,base,remote,yes))
        val f4=checkNotNull(next.beginFence(r.key,r.entryId,newCtx))
        check(next.reconcileFenceReply(f4,newCtx,channel(f4,sid=newer),200,"application/json",wire(f4).toByteArray(),base,base,remote,yes))
    }
    test("commit evidence binds exact reply bytes and attempt") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); val r=prepareFence(s); val ctx=fc(r)
        val f=checkNotNull(s.beginFence(r.key,r.entryId,ctx)); val bytes=wire(f).toByteArray()
        val ch=channel(f,bytes)
        val alternative=wire(f,"committed","3").toByteArray()
        check(W.decode(f,ch,200,"application/json",alternative)==null)
        check(W.decode(f,ch,200,"application/json",bytes+byteArrayOf(32))==null)
        val f2=checkNotNull(s.beginFence(r.key,r.entryId,ctx))
        check(W.decode(f2,ch,200,"application/json",wire(f2).toByteArray())==null)
        check(W.decode(f,ch,200,"application/json",bytes) is W.Outcome.Fenced)
        check(W.decode(f,ch,200,"application/json",bytes)==null)
        check(s.snapshot(r.key)?.state==Q.State.REVIEW)
    }
    test("commit evidence is consumed once under concurrent decoding") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); val r=prepareFence(s); val ctx=fc(r)
        val f=checkNotNull(s.beginFence(r.key,r.entryId,ctx)); val bytes=wire(f).toByteArray()
        val hash=java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        val ch=W.VerifiedChannel(session,a,yes,yes,f.lookup.nonce,hash)
        hash.fill(0)
        val count=java.util.concurrent.atomic.AtomicInteger()
        val start=java.util.concurrent.CountDownLatch(1)
        val threads=List(16) { Thread { start.await(); if(W.decode(f,ch,200,"application/json",bytes)!=null) count.incrementAndGet() } }
        threads.forEach { it.start() }; start.countDown(); threads.forEach { it.join() }
        check(count.get()==1)
        fails { W.VerifiedChannel(session,a,yes,yes,f.lookup.nonce,ByteArray(31)) }
    }
    test("fenced fingerprint stays blocked after restart and account switching") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); val r=prepareFence(s); val ctx=fc(r)
        check(s.reconcileFenced(checkNotNull(s.beginFence(r.key,r.entryId,ctx)),ctx,fp(r),base,base,remote,yes))
        check(s.fenceCount()==1 && s.keys().isEmpty())
        check(s.enqueue(local,remote,base)==Q.Enqueue.FENCED)
        val other=m.open(b,newer,yes,true,true,0)
        check(other.fenceCount()==0 && other.enqueue(local,remote,base)==Q.Enqueue.ADDED)
        val next=m.open(a,newer,yes,false,false,0)
        check(next.fenceCount()==1 && next.enqueue(local,remote,base)==Q.Enqueue.FENCED)
        check(next.enqueue(local,P.Remote(base,"3"),base)==Q.Enqueue.ADDED)
    }
    test("invalid fence and committed result do not create tombstones") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); val r=prepareFence(s); val ctx=fc(r)
        check(!s.reconcileFenced(checkNotNull(s.beginFence(r.key,r.entryId,ctx)),ctx,fp(r,op="wrong"),base,base,remote,yes))
        check(s.fenceCount()==0)
        val receipt=Q.Receipt(r.key,r.operationId,local.content as P.Content.Present,"3",a.actorId,"2",yes)
        check(s.reconcileFenceCommitted(checkNotNull(s.beginFence(r.key,r.entryId,ctx)),ctx,receipt))
        check(s.fenceCount()==0)
    }
    test("override fence blocks ordinary queue fingerprint across restart") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0)
        check(s.reserveOverride(request,context,today)===request)
        val fc=Q.FenceContext(read,session,true)
        val f=checkNotNull(s.beginOverrideFence(request.operationId,fc))
        val baseline=P.Observation(key,P.Content.Present("a".repeat(64)))
        val remoteBase=P.Remote(baseline,"7")
        val stable=com.altamam.app.security.ConfirmedOverrideJournal.Settlement(baseline,baseline,remoteBase,yes,false)
        val proof=com.altamam.app.security.ConfirmedOverrideJournal.FenceProof(key,request.operationId,"7",request.content,a.actorId,session,p.ticketId,session,f.nonce,yes)
        check(s.reconcileOverrideFenced(f,fc,proof,stable))
        check(s.overrideUsage().fenced==1 && s.enqueue(settled,remoteBase,baseline)==Q.Enqueue.FENCED)
        val other=m.open(b,newer,yes,true,true,0); check(other.enqueue(settled,remoteBase,baseline)==Q.Enqueue.ADDED)
        val next=m.open(a,newer,yes,false,false,0)
        check(next.overrideUsage().fenced==1 && next.enqueue(settled,remoteBase,baseline)==Q.Enqueue.FENCED)
        check(next.enqueue(settled,P.Remote(baseline,"8"),baseline)==Q.Enqueue.ADDED)
    }
    fun ow(f:com.altamam.app.security.ConfirmedOverrideJournal.FenceAttempt, result:String="fenced", revision:String?=null):ByteArray =
        W.overrideRequest(f).toString(Charsets.US_ASCII).replace("\"action\":\"fence\"", "\"result\":\"$result\"" +
            (revision?.let { ",\"revision\":\"$it\"" } ?: "")).toByteArray(Charsets.US_ASCII)
    fun oc(f:com.altamam.app.security.ConfirmedOverrideJournal.FenceAttempt, bytes:ByteArray,
        sid:UUID=f.sessionId, account:Q.AccountScope=a, commit:P.Evidence=yes) =
        W.VerifiedChannel(sid,account,yes,commit,f.nonce,java.security.MessageDigest.getInstance("SHA-256").digest(bytes))
    test("override wire rejects altered identity and malformed results") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); check(s.reserveOverride(request,context,today)===request)
        val fc=Q.FenceContext(read,session,true); val f=checkNotNull(s.beginOverrideFence(request.operationId,fc))
        val text=ow(f).toString(Charsets.US_ASCII)
        for (field in listOf("protocol","request_id","session_id","organization_id","actor_user_id","employee_id","official_date","operation_id","content_digest","expected_revision","original_session_id","ticket_id","status_id","base_revision")) {
            val bad=text.replace(Regex("\"$field\":\"[^\"]*\""), "\"$field\":\"wrong\"").toByteArray()
            check(W.decodeOverride(f,oc(f,bad),200,"application/json",bad)==null)
        }
        for (bad in listOf(text+"{}",text.dropLast(1)+",\"ticket_id\":\"duplicate\"}",text.dropLast(1)+",\"extra\":\"x\"}",text.replace("fenced","unknown"),text.replace("\"fenced\"","null"),text+" ".repeat(W.MAX_BYTES))) {
            val bytes=bad.toByteArray(); check(W.decodeOverride(f,oc(f,bytes),200,"application/json",bytes)==null)
        }
        val bytes=ow(f); check(W.decodeOverride(f,null,200,"application/json",bytes)==null)
        check(W.decodeOverride(f,oc(f,bytes,account=b),200,"application/json",bytes)==null)
        check(W.decodeOverride(f,oc(f,bytes,commit=P.Evidence.UNKNOWN),200,"application/json",bytes)==null)
        check(W.decodeOverride(f,oc(f,bytes),500,"application/json",bytes)==null)
        check(W.decodeOverride(f,oc(f,bytes),200,"text/plain",bytes)==null)
        val committed=ow(f,"committed","8")
        check(W.decodeOverride(f,oc(f,bytes),200,"application/json",committed)==null)
        for(rev in listOf(null,"7","9","08")) { val v=ow(f,"committed",rev); check(W.decodeOverride(f,oc(f,v),200,"application/json",v)==null) }
        check(s.pendingOverrides().size==1)
    }
    test("override wire committed requires baseline and consumes attempt") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); check(s.reserveOverride(request,context,today)===request)
        val fc=Q.FenceContext(read,session,true); val f=checkNotNull(s.beginOverrideFence(request.operationId,fc)); val bytes=ow(f,"committed","8")
        val ch=oc(f,bytes)
        check(!s.reconcileOverrideFenceReply(f,fc,ch,200,"application/json",bytes,null))
        check(!s.reconcileOverrideFenceReply(f,fc,oc(f,bytes),200,"application/json",bytes,settlement))
        check(s.pendingOverrides().size==1)
        val next=checkNotNull(s.beginOverrideFence(request.operationId,fc)); val reply=ow(next,"committed","8")
        check(!s.reconcileOverrideFenceReply(f,fc,oc(f,bytes),200,"application/json",bytes,settlement))
        check(s.reconcileOverrideFenceReply(next,fc,oc(next,reply),200,"application/json",reply,settlement))
        check(s.overrideUsage().confirmed==1 && s.overrideUsage().fenced==0)
    }
    test("override wire cancellation bound to current and original sessions across restart") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0); check(s.reserveOverride(request,context,today)===request)
        val fc=Q.FenceContext(read,session,true); val old=checkNotNull(s.beginOverrideFence(request.operationId,fc)); val oldBytes=ow(old)
        val next=m.open(a,newer,yes,false,false,0); val current=Q.FenceContext(read,newer,true)
        val f=checkNotNull(next.beginOverrideFence(request.operationId,current)); check(f.originalSessionId==session && f.sessionId==newer)
        val baseline=P.Observation(key,P.Content.Present("a".repeat(64)))
        val stable=com.altamam.app.security.ConfirmedOverrideJournal.Settlement(baseline,baseline,P.Remote(baseline,"7"),yes,false)
        check(!next.reconcileOverrideFenceReply(old,current,oc(old,oldBytes),200,"application/json",oldBytes,stable))
        val bytes=ow(f); check(W.decodeOverride(f,oc(f,bytes,sid=session),200,"application/json",bytes)==null)
        val ch=oc(f,bytes)
        check(next.reconcileOverrideFenceReply(f,current,ch,200,"application/json",bytes,stable))
        check(W.decodeOverride(f,ch,200,"application/json",bytes)==null)
        val reopened=m.open(a,session,yes,false,false,0); check(reopened.overrideUsage().fenced==1)
        check(reopened.enqueue(settled,P.Remote(baseline,"7"),baseline)==Q.Enqueue.FENCED)
    }
    test("scoped queue rejects noncanonical or exhausted expected revisions") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0)
        for (rev in listOf("v2","02","+2","-1","9223372036854775807","9223372036854775808")) {
            check(s.enqueue(local,P.Remote(base,rev),base)==Q.Enqueue.NOT_CANDIDATE)
            check(s.snapshot(queueKey)==null)
        }
        check(s.enqueue(local,remote,base)==Q.Enqueue.ADDED)
    }
    test("scoped receipt and lookup require exact canonical successor") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0)
        check(s.enqueue(local,remote,base)==Q.Enqueue.ADDED)
        val claim=checkNotNull(s.claim(local,remote,base,write,0,today))
        fun proof(rev:String)=Q.Receipt(queueKey,claim.operationId,local.content as P.Content.Present,rev,a.actorId,"2",yes)
        check(!s.acknowledge(claim,proof("4")))
        val readCtx=Q.ReadContext(queueKey,claim.operationId,a.actorId,yes,yes)
        val entry=checkNotNull(s.snapshot(queueKey)).entryId
        for (rev in listOf("0","1","2","04","03","+3","v3","9223372036854775808")) {
            check(!s.reconcile(checkNotNull(s.beginLookup(queueKey,entry,readCtx)),readCtx,proof(rev)))
            check(s.snapshot(queueKey)?.state==Q.State.REVIEW)
        }
        check(s.reconcile(checkNotNull(s.beginLookup(queueKey,entry,readCtx)),readCtx,proof("3")))
        check(s.snapshot(queueKey)?.acknowledgedRevision=="3")
    }
    test("connection loss persists uncertainty and invalidates both stores") { m,keys,root ->
        val s=m.open(a,session,yes,true,true,0)
        check(s.enqueue(local,remote,base)==Q.Enqueue.ADDED)
        val claim=checkNotNull(s.claim(local,remote,base,write,0,today))
        check(s.reserveOverride(request,context,today)===request)
        val oldLookup=checkNotNull(s.beginOverrideLookup(request.operationId,read))
        check(s.connectionLost()); check(!s.connectionLost())
        val identity=K.accountIdentity(a)
        val file=File(root,"sync_checkpoints/$identity.sync")
        com.altamam.app.security.SyncQueueCheckpoint(file,checkNotNull(keys.load(K.aliasFor(identity)))).use {
            val persisted=it.load().records.single()
            check(persisted.state==Q.State.REVIEW && persisted.attempts==1)
        }
        val qReceipt=Q.Receipt(queueKey,claim.operationId,local.content as P.Content.Present,"3",a.actorId,"2",yes)
        fails { s.acknowledge(claim,qReceipt) }
        fails { s.reconcileOverride(oldLookup,receipt,read,settlement) }
        val t=m.open(a,newer,yes,false,false,1000)
        val snap=checkNotNull(t.snapshot(queueKey))
        check(snap.state==Q.State.REVIEW && snap.attempts==1)
        check(t.claim(local,remote,base,write,1000,today)==null)
        check(!t.acknowledge(claim,qReceipt))
        check(!t.reconcileOverride(oldLookup,receipt,read,settlement))
        check(t.pendingOverrides().size==1)
        val qRead=Q.ReadContext(queueKey,claim.operationId,a.actorId,yes,yes)
        check(t.reconcile(checkNotNull(t.beginLookup(queueKey,snap.entryId,qRead)),qRead,qReceipt))
        check(t.reconcileOverride(checkNotNull(t.beginOverrideLookup(request.operationId,read)),receipt,read,settlement))
    }
    test("late disconnect does not invalidate replacement or discard waiting operations") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0)
        check(s.enqueue(local,remote,base)==Q.Enqueue.ADDED)
        val t=m.open(a,newer,yes,false,false,0)
        check(!s.connectionLost()); check(t.snapshot(queueKey)?.state==Q.State.WAITING)
        check(t.connectionLost())
        val u=m.open(a,session,yes,false,false,1000)
        check(u.snapshot(queueKey)?.state==Q.State.WAITING)
        check(u.snapshot(queueKey)?.attempts==0)
        check(u.claim(local,remote,base,write,1000,today)!=null)
    }
    test("disconnect invalidates outstanding cancellation attempt without releasing pending override") { m,_,_ ->
        val s=m.open(a,session,yes,true,true,0)
        check(s.reserveOverride(request,context,today)===request)
        val fc=Q.FenceContext(read,session,true)
        val old=checkNotNull(s.beginOverrideFence(request.operationId,fc)); val bytes=ow(old)
        check(s.connectionLost())
        val t=m.open(a,newer,yes,false,false,0)
        val baseline=P.Observation(key,P.Content.Present("a".repeat(64)))
        val stable=com.altamam.app.security.ConfirmedOverrideJournal.Settlement(baseline,baseline,P.Remote(baseline,"7"),yes,false)
        val current=Q.FenceContext(read,newer,true)
        check(!t.reconcileOverrideFenceReply(old,current,oc(old,bytes),200,"application/json",bytes,stable))
        check(t.pendingOverrides().size==1)
        val next=checkNotNull(t.beginOverrideFence(request.operationId,current)); val reply=ow(next)
        check(t.reconcileOverrideFenceReply(next,current,oc(next,reply),200,"application/json",reply,stable))
        check(t.overrideUsage().fenced==1)
    }
    println("Attendance mutation session: $passed cases passed")
}
