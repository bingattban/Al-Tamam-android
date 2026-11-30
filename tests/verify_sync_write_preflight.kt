import com.altamam.app.security.AttendanceSyncPreflight as P
import com.altamam.app.security.AttendanceSyncQueue as Q
import java.time.LocalDate
import java.util.UUID

fun main() {
    val today = LocalDate.of(2026, 12, 9)
    val key = P.Key(UUID(1,1), UUID(2,2), today.minusDays(9))
    val a = P.Content.Present("a".repeat(64)); val b = P.Content.Present("b".repeat(64))
    val base = P.Observation(key,a); val local = P.Observation(key,b); val remote = P.Remote(base,"v1")
    val id = checkNotNull(P.plan(local,remote,base).operationId)
    val yes = P.Evidence.CONFIRMED; val no = P.Evidence.DENIED; val unknown = P.Evidence.UNKNOWN
    fun context(k: P.Key = key, operation: String = id, date: LocalDate = today,
                facts: List<P.Evidence> = List(5){yes}) = P.WriteContext(k,operation,date,facts[0],facts[1],facts[2],facts[3],facts[4],UUID(5,5))
    fun queue() = Q().also { check(it.enqueue(local,remote,base)==Q.Enqueue.ADDED) }
    var count = 0
    fun test(name: String, block: () -> Unit) { block(); count++; println("PASS $name") }
    test("day nine allowed across month boundary") { check(queue().claim(local,remote,base,context(),0,today)!=null) }
    test("day ten holds even with confirmed evidence") { val q=queue(); check(q.claim(local,remote,base,context(date=today.plusDays(1)),0,today.plusDays(1))==null); check(q.snapshot(key)?.state==Q.State.REVIEW) }
    test("future record denied") { check(P.writeDecision(key,id,context(),key.officialDate.minusDays(1))==P.WriteDecision.REVIEW) }
    test("all ordinary dates and boundaries") { for (d in -1L..11L) { val t=key.officialDate.plusDays(d); val expected=if(d in 0L..9L) P.WriteDecision.ELIGIBLE else P.WriteDecision.REVIEW; check(P.writeDecision(key,id,context(date=t),t)==expected) } }
    test("missing context does not consume attempt") { val q=queue(); check(q.claim(local,remote,base,null,0,today)==null); check(q.snapshot(key)?.attempts==0 && q.snapshot(key)?.state==Q.State.WAITING) }
    test("wrong employee organization or date holds") { for (k in listOf(key.copy(employeeId=UUID(3,3)),key.copy(organizationId=UUID(4,4)),key.copy(officialDate=key.officialDate.minusDays(1)))) { val q=queue(); check(q.claim(local,remote,base,context(k=k),0,today)==null); check(q.snapshot(key)?.state==Q.State.REVIEW) } }
    test("wrong operation holds") { val q=queue(); check(q.claim(local,remote,base,context(operation="wrong"),0,today)==null); check(q.snapshot(key)?.state==Q.State.REVIEW) }
    test("each denied fact holds without attempt") { for (i in 0..4) { val q=queue(); val facts=MutableList(5){yes}; facts[i]=no; check(q.claim(local,remote,base,context(facts=facts),0,today)==null); check(q.snapshot(key)?.state==Q.State.REVIEW && q.snapshot(key)?.attempts==0) } }
    test("each unknown fact waits without attempt") { for (i in 0..4) { val q=queue(); val facts=MutableList(5){yes}; facts[i]=unknown; check(q.claim(local,remote,base,context(facts=facts),0,today)==null); check(q.snapshot(key)?.state==Q.State.WAITING && q.snapshot(key)?.attempts==0) } }
    test("denial takes precedence over unknown") { check(P.writeDecision(key,id,context(facts=listOf(unknown,no,yes,yes,yes)),today)==P.WriteDecision.REVIEW) }
    test("stale date evidence waits within window") { val q=queue(); check(q.claim(local,remote,base,context(date=today.minusDays(1)),0,today)==null); check(q.snapshot(key)?.state==Q.State.WAITING); check(q.claim(local,remote,base,context(),0,today)!=null) }
    test("retry after midnight holds previous evidence") { val q=queue(); val c=checkNotNull(q.claim(local,remote,base,context(),0,today)); check(q.recordFailure(c,0,Q.Failure.VERIFIED_ROLLBACK,"55P03")); check(q.claim(local,remote,base,context(),2000,today.plusDays(1))==null); check(q.snapshot(key)?.state==Q.State.REVIEW) }
    test("redacted diagnostic") { val s=context().toString(); check(!s.contains(key.employeeId.toString()) && !s.contains(id)) }
    println("Sync write preflight: $count cases passed")
}
