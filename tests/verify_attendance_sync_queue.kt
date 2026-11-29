import com.altamam.app.security.AttendanceSyncPreflight as P
import com.altamam.app.security.AttendanceSyncQueue as Q
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

fun main() {
    var passed = 0
    fun test(name: String, block: () -> Unit) { block(); passed++; println("PASS $name") }
    val key = P.Key(UUID(1,1), UUID(2,2), LocalDate.of(2026,11,27))
    val a = P.Content.Present("a".repeat(64)); val b = P.Content.Present("b".repeat(64)); val c = P.Content.Present("c".repeat(64))
    fun o(value: P.Content, k: P.Key = key) = P.Observation(k,value)
    val local = o(b); val base = o(a); val remote = P.Remote(base,"v1")
    fun queue() = Q().also { check(it.enqueue(local,remote,base) == Q.Enqueue.ADDED) }
    val actor = UUID(5,5); val otherActor = UUID(6,6)
    val yes = P.Evidence.CONFIRMED
    fun readContext(who: UUID = actor, k: P.Key = key, op: String = P.plan(local,remote,base).operationId!!,
                    session: P.Evidence = yes, scope: P.Evidence = yes) = Q.ReadContext(k,op,who,session,scope)
    fun evidence(allowed: Boolean = true, who: UUID = actor) = P.WriteContext(key, checkNotNull(P.plan(local,remote,base).operationId),
        key.officialDate, P.Evidence.CONFIRMED, if (allowed) P.Evidence.CONFIRMED else P.Evidence.DENIED,
        P.Evidence.CONFIRMED, P.Evidence.CONFIRMED, P.Evidence.CONFIRMED, who)
    fun claim(q: Q, at: Long = 0) = checkNotNull(q.claim(local,remote,base,evidence(),at,key.officialDate))
    fun receipt(claim: Q.Claim, k: P.Key = key, id: String = claim.operationId, content: P.Content.Present = b, rev: String = "v2", who: UUID = claim.actorId, expected: String = claim.expectedRevision,
                verification: P.Evidence = yes) = Q.Receipt(k,id,content,rev,who,expected,verification)
    test("only uploads accepted") { check(Q().enqueue(base,remote,base) == Q.Enqueue.NOT_CANDIDATE) }
    test("duplicate enqueue idempotent") { check(queue().enqueue(local,remote,base) == Q.Enqueue.ALREADY_PENDING) }
    test("different proposal same key not overwritten") { val q=queue(); check(q.enqueue(o(c),remote,base)==Q.Enqueue.CONFLICT); check(claim(q).digest==b.digest) }
    test("capacity and separate identity") { val q=Q(1); check(q.enqueue(local,remote,base)==Q.Enqueue.ADDED); val k=key.copy(employeeId=UUID(3,3)); check(q.enqueue(o(b,k),P.Remote(o(a,k),"v1"),o(a,k))==Q.Enqueue.FULL) }
    test("invalid capacity") { for (n in listOf(0,1025)) check(runCatching { Q(n) }.isFailure) }
    test("claim only once") { val q=queue(); claim(q); check(q.claim(local,remote,base,evidence(),0,key.officialDate)==null) }
    test("concurrent claim single winner") { val q=queue(); val gate=CountDownLatch(1); val count=AtomicInteger(); val ts=List(16){Thread{gate.await(); if(q.claim(local,remote,base,evidence(),0,key.officialDate)!=null)count.incrementAndGet()}}; ts.forEach{it.start()}; gate.countDown(); ts.forEach{it.join()}; check(count.get()==1) }
    test("closed month or denied permission holds") { val q=queue(); check(q.claim(local,remote,base,evidence(false),0,key.officialDate)==null); check(q.snapshot(key)?.state==Q.State.REVIEW) }
    test("changed local record holds") { val q=queue(); check(q.claim(o(c),remote,base,evidence(),0,key.officialDate)==null); check(q.snapshot(key)?.state==Q.State.REVIEW) }
    test("changed remote revision holds") { val q=queue(); check(q.claim(local,P.Remote(base,"v2"),base,evidence(),0,key.officialDate)==null); check(q.snapshot(key)?.state==Q.State.REVIEW) }
    test("remote now matches local after verified rollback holds") { val q=queue(); check(q.recordFailure(claim(q),0,Q.Failure.VERIFIED_ROLLBACK,"55P03")); check(q.claim(local,P.Remote(local,"v2"),base,evidence(),2000,key.officialDate)==null); check(q.snapshot(key)?.state==Q.State.REVIEW) }
    test("indeterminate response never retries even with unchanged remote") {
        for (code in listOf(null,"55P03","40001","40P01","08006")) {
            val q=queue(); val x=claim(q); check(q.recordFailure(x,1,Q.Failure.INDETERMINATE,code))
            check(q.snapshot(key)?.state==Q.State.REVIEW)
            check(q.claim(local,remote,base,evidence(),100000,key.officialDate)==null)
            check(!q.recordFailure(x,100000,Q.Failure.VERIFIED_ROLLBACK,"55P03"))
        }
    }
    test("only exact verified transient rollback codes permit retry") {
        for (code in listOf(null,"55P03","40001","40P01","42501","23514","22023","08006","57014","55p03"," 55P03")) {
            val q=queue(); check(q.recordFailure(claim(q),0,Q.Failure.VERIFIED_ROLLBACK,code))
            val expected=if(code in setOf("55P03","40001","40P01")) Q.State.WAITING else Q.State.REVIEW
            check(q.snapshot(key)?.state==expected)
        }
    }
    test("pre-send proof and rejected outcomes are distinct") {
        for (failure in listOf(Q.Failure.NOT_SENT,Q.Failure.REJECTED)) for (code in listOf(null,"55P03")) {
            val q=queue(); check(q.recordFailure(claim(q),0,failure,code))
            check(q.snapshot(key)?.state==(if(failure==Q.Failure.NOT_SENT && code==null) Q.State.WAITING else Q.State.REVIEW))
        }
    }
    test("unknown remote stays waiting without attempt") { val q=queue(); check(q.claim(local,P.Remote(o(P.Content.Unknown),null),base,evidence(),0,key.officialDate)==null); check(q.snapshot(key)?.attempts==0 && q.snapshot(key)?.state==Q.State.WAITING) }
    test("backoff and identical operation") { val q=queue(); val x=claim(q,100); check(q.recordFailure(x,120,Q.Failure.VERIFIED_ROLLBACK,"55P03")); check(q.claim(local,remote,base,evidence(),2119,key.officialDate)==null); val y=claim(q,2120); check(x.operationId==y.operationId && x.lease!=y.lease); check(q.snapshot(key)?.attempts==2) }
    test("stale completion cannot affect next attempt") { val q=queue(); val x=claim(q); check(q.recordFailure(x,0,Q.Failure.VERIFIED_ROLLBACK,"55P03")); val y=claim(q,2000); check(!q.acknowledge(x,receipt(x))); check(!q.hold(x)); check(!q.recordFailure(x,2000,Q.Failure.VERIFIED_ROLLBACK,"55P03")); check(q.acknowledge(y,receipt(y))) }
    test("bounded attempts exponential delays") { val q=queue(); var now=0L; repeat(5){i-> val x=claim(q,now); check(q.recordFailure(x,now,Q.Failure.VERIFIED_ROLLBACK,"55P03")); if(i<4){now += 2000L shl i; check(q.snapshot(key)?.readyAtMs==now)} }; check(q.snapshot(key)?.state==Q.State.REVIEW); check(q.claim(local,remote,base,evidence(),now,key.officialDate)==null) }
    test("clock rollback cannot mutate lease") { val q=queue(); val x=claim(q,100); check(!q.recordFailure(x,99,Q.Failure.VERIFIED_ROLLBACK,"55P03")); check(q.snapshot(key)?.state==Q.State.IN_FLIGHT); check(q.recordFailure(x,100,Q.Failure.VERIFIED_ROLLBACK,"55P03")) }
    test("retry time saturates") { val q=queue(); check(q.recordFailure(claim(q,Long.MAX_VALUE-1),Long.MAX_VALUE-1,Q.Failure.VERIFIED_ROLLBACK,"55P03")); check(q.snapshot(key)?.readyAtMs==Long.MAX_VALUE) }
    test("negative time rejected") { val q=queue(); check(runCatching{q.claim(local,remote,base,evidence(),-1,key.officialDate)}.isFailure); check(q.snapshot(key)?.attempts==0) }
    test("valid receipt terminal") { val q=queue(); val x=claim(q); check(q.acknowledge(x,receipt(x))); check(q.snapshot(key)?.state==Q.State.ACKNOWLEDGED); check(!q.acknowledge(x,receipt(x))) }
    test("invalid receipts hold for review") { for(i in 0..5){val q=queue(); val x=claim(q); val r=when(i){0->receipt(x,k=key.copy(employeeId=UUID(3,3)));1->receipt(x,id="wrong");2->receipt(x,content=c);3->receipt(x,rev="v1");4->receipt(x,rev="bad\n");else->receipt(x,rev="")}; check(!q.acknowledge(x,r)); check(q.snapshot(key)?.state==Q.State.REVIEW)} }
    test("only never attempted review may be removed with exact generation") { val q=queue(); val first=q.snapshot(key)!!.entryId; check(!q.removeTerminal(key,first)); check(q.claim(local,remote,base,evidence(false),0,key.officialDate)==null); check(q.removeTerminal(key,first)); check(q.enqueue(local,remote,base)==Q.Enqueue.ADDED); val y=claim(q); check(q.hold(y)); check(!q.removeTerminal(key,first)); check(!q.removeTerminal(key,q.snapshot(key)!!.entryId)); check(q.enqueue(local,remote,base)==Q.Enqueue.ALREADY_PENDING) }
    test("diagnostics redact operation and identity") { val q=queue(); val x=claim(q); for(v in listOf(x,receipt(x),q.snapshot(key))){ val s=v.toString(); check(!s.contains(key.employeeId.toString()) && !s.contains(x.operationId) && !s.contains(b.digest)) } }
    test("acknowledgement removal requires matching baseline and remote revision") {
        val q=queue(); val x=claim(q); check(q.acknowledge(x,receipt(x))); val snap=q.snapshot(key)!!
        check(snap.acknowledgedRevision=="v2"); check(!q.removeTerminal(key,snap.entryId))
        check(!q.removeAcknowledged(key,UUID(4,4),local,P.Remote(local,"v2"),readContext()))
        check(!q.removeAcknowledged(key,snap.entryId,base,P.Remote(local,"v2"),readContext()))
        check(!q.removeAcknowledged(key,snap.entryId,local,P.Remote(base,"v2"),readContext()))
        check(!q.removeAcknowledged(key,snap.entryId,local,P.Remote(local,null),readContext()))
        check(!q.removeAcknowledged(key,snap.entryId,local,P.Remote(local,"v3"),readContext()))
        check(!q.removeAcknowledged(key,snap.entryId,o(b,key.copy(employeeId=UUID(3,3))),P.Remote(local,"v2"),readContext()))
        check(!q.removeAcknowledged(key,snap.entryId,local,P.Remote(o(b,key.copy(employeeId=UUID(3,3))),"v2"),readContext()))
        check(q.removeAcknowledged(key,snap.entryId,local,P.Remote(local,"v2"),readContext())); check(q.keys().isEmpty())
    }
    test("retry cannot switch actor") { val q=queue(); val x=claim(q); check(q.recordFailure(x,0,Q.Failure.NOT_SENT)); check(q.claim(local,remote,base,evidence(who=otherActor),2000,key.officialDate)==null); check(q.snapshot(key)!!.attempts==1); check(claim(q,2000).actorId==actor) }
    test("receipt requires actor, precondition and verified evidence") {
        for(i in 0..3) { val q=queue(); val x=claim(q); val r=when(i){0->receipt(x,who=otherActor);1->receipt(x,expected="other");2->receipt(x,verification=P.Evidence.UNKNOWN);else->receipt(x,verification=P.Evidence.DENIED)}; check(!q.acknowledge(x,r)); check(q.snapshot(key)!!.state==Q.State.REVIEW) }
    }
    test("lookup requires exact generation, actor, scope and session") {
        val q=queue(); val x=claim(q); check(q.hold(x)); val id=q.snapshot(key)!!.entryId
        for (ctx in listOf(null,readContext(otherActor),readContext(k=key.copy(organizationId=UUID(9,9))),readContext(op="wrong"),readContext(session=P.Evidence.UNKNOWN),readContext(scope=P.Evidence.DENIED))) check(q.beginLookup(key,id,ctx)==null)
        check(q.beginLookup(key,UUID(9,9),readContext())==null); check(q.beginLookup(key,id,readContext())!=null)
    }
    test("unknown lookup cannot discard or retry; nonce is consumed") {
        val q=queue(); val x=claim(q); check(q.recordFailure(x,0,Q.Failure.INDETERMINATE)); val id=q.snapshot(key)!!.entryId
        val l=checkNotNull(q.beginLookup(key,id,readContext())); check(!q.reconcile(l,readContext(),null)); check(!q.reconcile(l,readContext(),receipt(x))); check(!q.removeTerminal(key,id)); check(q.claim(local,remote,base,evidence(),100000,key.officialDate)==null)
        val fresh=checkNotNull(q.beginLookup(key,id,readContext())); check(q.reconcile(fresh,readContext(),receipt(x))); check(q.snapshot(key)!!.acknowledgedRevision=="v2"); check(!q.reconcile(fresh,readContext(),receipt(x)))
    }
    test("lookup rejects stale nonce and all mismatched receipt fields") {
        val q=queue(); val x=claim(q); check(q.hold(x)); val id=q.snapshot(key)!!.entryId
        fun lookup()=checkNotNull(q.beginLookup(key,id,readContext()))
        val old=lookup(); val newer=lookup(); check(!q.reconcile(old,readContext(),receipt(x))); check(!q.reconcile(newer,readContext(otherActor),receipt(x)))
        for (r in listOf(receipt(x,who=otherActor),receipt(x,expected="other"),receipt(x,id="wrong"),receipt(x,k=key.copy(employeeId=UUID(9,9))),receipt(x,content=c),receipt(x,rev="v1"),receipt(x,verification=P.Evidence.UNKNOWN))) { check(!q.reconcile(lookup(),readContext(),r)); check(q.snapshot(key)!!.state==Q.State.REVIEW) }
        check(q.reconcile(lookup(),readContext(),receipt(x))); check(!q.removeAcknowledged(key,id,local,P.Remote(local,"v2"),readContext(otherActor))); check(!q.removeAcknowledged(key,id,local,P.Remote(local,"v2"),readContext(scope=P.Evidence.UNKNOWN))); check(q.removeAcknowledged(key,id,local,P.Remote(local,"v2"),readContext()))
    }
    println("Attendance sync queue: $passed cases passed")
}
