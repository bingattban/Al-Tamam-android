import com.altamam.app.model.UserRole
import com.altamam.app.security.AttendanceOverridePreflight as O
import com.altamam.app.security.AttendanceSyncPreflight as P
import com.altamam.app.security.AttendanceSyncQueue as Q
import com.altamam.app.security.CloudEditPolicy as C
import java.time.LocalDate
import java.util.UUID

fun main() {
    var passed = 0
    fun test(name: String, body: () -> Unit) { body(); passed++; println("PASS $name") }
    val today = LocalDate.parse("2026-11-28")
    val key = P.Key(UUID(1,1), UUID(2,2), today)
    val proposal = O.Proposal(key, UUID(3,3), UUID(5,5), UUID(6,6), UUID(4,4), 2)
    val conflict = C.Conflict(proposal.ticketId, 7, UserRole.SUPERVISOR, "التمام اليومي", true)
    val role = UserRole.ADMIN
    val yes = P.Evidence.CONFIRMED
    val review = checkNotNull(O.review(proposal, conflict, role, yes))
    val digest = "d490723591bcdede22582a37cdc824218273164205417640b9efa639463663d1"
    val op = "ad99f85cd6fde78467994fa2577776ba0583229d41d6b9ee4d1bf1847353fba9"
    fun ctx(actor: UUID = proposal.actorId, opId: String = op, k: P.Key = key, day: LocalDate = today,
            evidence: P.Evidence = yes) = P.WriteContext(k,opId,day,evidence,evidence,evidence,evidence,evidence,actor)
    fun confirm(p: O.Proposal = proposal, c: C.Conflict = conflict, r: UserRole = role,
                context: P.WriteContext? = ctx(), day: LocalDate = today, explicit: Boolean = true) =
        O.confirm(review,p,c,r,context,day,explicit)
    val final = checkNotNull(confirm())
    fun receipt(k: P.Key = key, actor: UUID = proposal.actorId, operation: String = op,
                content: P.Content.Present = P.Content.Present(digest), expected: String = "7", revision: String = "8",
                verified: P.Evidence = yes) = Q.Receipt(k,operation,content,revision,actor,expected,verified)
    test("canonical final operation and status fingerprint") {
        check(final.content.digest == digest && final.operationId == op && final.expectedRevision == 7L && final.resultingRevision == "8")
        check(P.operationId(key,"2",digest) != op)
    }
    test("explicit approval required") { check(confirm(explicit=false)==null) }
    test("all role combinations and server veto") {
        for (actor in UserRole.entries) for (previous in UserRole.entries) for (allowed in listOf(false,true)) {
            val expected=allowed && (actor==UserRole.SUPER_ADMIN || (actor==UserRole.ADMIN && previous==UserRole.SUPERVISOR))
            check((O.review(proposal,conflict.copy(previousRole=previous,serverAllowsOverride=allowed),actor,yes)!=null)==expected)
        }
        check(O.review(proposal, conflict.copy(previousRole=null),UserRole.SUPER_ADMIN,yes)==null)
    }
    test("unverified or unrelated review rejected") {
        for (e in listOf(P.Evidence.UNKNOWN,P.Evidence.DENIED)) check(O.review(proposal,conflict,role,e)==null)
        check(O.review(proposal,conflict.copy(ticketId=UUID.randomUUID()),role,yes)==null)
        for (rev in listOf(1L,2L,Long.MAX_VALUE)) check(O.review(proposal,conflict.copy(currentRevision=rev),role,yes)==null)
    }
    test("changed proposal invalidates review") {
        for (p in listOf(proposal.copy(actorId=UUID.randomUUID()),proposal.copy(sessionId=UUID.randomUUID()),
            proposal.copy(ticketId=UUID.randomUUID()),proposal.copy(statusId=UUID.randomUUID()),proposal.copy(baseRevision=3),
            proposal.copy(key=key.copy(organizationId=UUID.randomUUID())),proposal.copy(key=key.copy(employeeId=UUID.randomUUID())),
            proposal.copy(key=key.copy(officialDate=today.minusDays(1))))) check(confirm(p=p)==null)
    }
    test("changed conflict or role requires fresh review") {
        for (c in listOf(conflict.copy(currentRevision=8),conflict.copy(previousRole=UserRole.ADMIN),
            conflict.copy(serverAllowsOverride=false),conflict.copy(operationLabel="changed"))) check(confirm(c=c)==null)
        check(confirm(r=UserRole.SUPER_ADMIN)==null)
    }
    test("fresh exact write context required") {
        for (context in listOf(null,ctx(actor=UUID.randomUUID()),ctx(opId=P.operationId(key,"2",digest)),
            ctx(k=key.copy(employeeId=UUID.randomUUID())),ctx(day=today.minusDays(1)),ctx(evidence=P.Evidence.DENIED),
            ctx(evidence=P.Evidence.UNKNOWN))) check(confirm(context=context)==null)
        check(confirm(day=today.plusDays(1),context=ctx(day=today.plusDays(1)))==null)
    }
    test("exact authenticated receipt") { check(final.matchesReceipt(receipt())) }
    test("reject unrelated and old receipts") {
        for (r in listOf(receipt(actor=UUID.randomUUID()),receipt(operation=P.operationId(key,"2",digest)),
            receipt(content=P.Content.Present("a".repeat(64))),receipt(expected="2"),receipt(revision="9"),receipt(revision="08"),
            receipt(verified=P.Evidence.UNKNOWN),receipt(verified=P.Evidence.DENIED),receipt(k=key.copy(employeeId=UUID.randomUUID())),
            receipt(k=key.copy(organizationId=UUID.randomUUID())))) check(!final.matchesReceipt(r))
    }
    test("ordinary outbox does not become override candidate") {
        val old=P.Content.Present("a".repeat(64)); val changed=P.Content.Present("b".repeat(64))
        val plan=P.plan(P.Observation(key,final.content),P.Remote(P.Observation(key,changed),"7"),P.Observation(key,old))
        check(plan.decision==P.Decision.REVIEW && plan.operationId==null)
    }
    test("invalid identity and redacted diagnostics") {
        check(runCatching { proposal.copy(sessionId=UUID(0,0)) }.isFailure)
        check(runCatching { proposal.copy(baseRevision=Long.MAX_VALUE) }.isFailure)
        for (v in listOf(proposal,review,final)) {
            check(!v.toString().contains(proposal.actorId.toString()) && !v.toString().contains(op))
        }
    }
    println("Attendance override preflight: $passed cases passed")
}
