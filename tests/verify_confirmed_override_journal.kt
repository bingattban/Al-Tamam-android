import com.altamam.app.model.UserRole
import com.altamam.app.security.AttendanceOverridePreflight as O
import com.altamam.app.security.AttendanceSyncPreflight as P
import com.altamam.app.security.AttendanceSyncQueue as Q
import com.altamam.app.security.CloudEditPolicy as C
import com.altamam.app.security.ConfirmedOverrideJournal as J
import java.time.LocalDate
import java.util.UUID
import java.io.File
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec

fun main() {
    val root=Files.createTempDirectory("override-test").toFile()
    val secret=SecretKeySpec(ByteArray(32){ 7 },"AES")
    val today=LocalDate.parse("2026-11-28")
    val key=P.Key(UUID(1,1),UUID(2,2),today)
    val p=O.Proposal(key,UUID(3,3),UUID(4,4),UUID(5,5),UUID(6,6),2)
    val account=Q.AccountScope(key.organizationId,p.actorId)
    val yes=P.Evidence.CONFIRMED
    fun ctx(proposal: O.Proposal=p, expected: Long=7, evidence: P.Evidence=yes): P.WriteContext = P.WriteContext(proposal.key,P.operationId(proposal.key,expected.toString(),P.statusDigest(proposal.statusId).digest),today,evidence,evidence,evidence,evidence,evidence,proposal.actorId)
    fun final(proposal: O.Proposal=p, expected: Long=7): O.FinalRequest {
        val c=C.Conflict(proposal.ticketId,expected,UserRole.SUPERVISOR,"attendance",true)
        return checkNotNull(O.confirm(checkNotNull(O.review(proposal,c,UserRole.ADMIN,yes)),proposal,c,UserRole.ADMIN,ctx(proposal,expected),today,true))
    }
    val r=final(); val read=Q.ReadContext(key,r.operationId,p.actorId,yes,yes)
    val receipt=Q.Receipt(key,r.operationId,r.content,"8",p.actorId,"7",yes)
    val settled=P.Observation(key,r.content)
    val settlement=J.Settlement(settled,settled,P.Remote(settled,"8"),yes,false)
    val file=File(root,"account.override")
    var passed=0
    fun test(name:String,body:()->Unit){body();passed++;println("PASS $name")}
    try {
        J(file,secret,account,true).use { j ->
            test("reject stale session or unverified write") {
                check(j.reserve(r,UUID.randomUUID(),ctx(),today)==null)
                check(j.reserve(r,p.sessionId,ctx(evidence=P.Evidence.UNKNOWN),today)==null)
                check(j.pendingRequests().map { it.operationId }.isEmpty())
            }
            test("persist before returning and reject duplicate ticket") {
                check(j.reserve(r,p.sessionId,ctx(),today)===r)
                check(j.pendingRequests().map { it.operationId }==listOf(r.operationId))
                check(j.reserve(r,p.sessionId,ctx(),today)==null)
                check(j.reserve(final(expected=9),p.sessionId,ctx(expected=9),today)==null)
                val other=p.copy(ticketId=UUID.randomUUID(),statusId=UUID.randomUUID())
                check(j.reserve(final(other),p.sessionId,ctx(other),today)==null)
            }
            test("exclusive ownership") { check(runCatching { J(file,secret,account,false) }.isFailure) }
            test("reject wrong actor or unverified read") {
                check(j.beginLookup(r.operationId,Q.ReadContext(key,r.operationId,UUID.randomUUID(),yes,yes),p.sessionId)==null)
                check(j.beginLookup(r.operationId,Q.ReadContext(key,r.operationId,p.actorId,yes,P.Evidence.UNKNOWN),p.sessionId)==null)
            }
        }
        test("encrypted file and account binding") {
            check(!file.readBytes().toString(Charsets.ISO_8859_1).contains(p.actorId.toString()))
            check(runCatching { J(file,secret,Q.AccountScope(key.organizationId,UUID.randomUUID()),false) }.isFailure)
            check(runCatching { J(file,SecretKeySpec(ByteArray(32){ 8 },"AES"),account,false) }.isFailure)
        }
        J(file,secret,account,false).use { j ->
            val session=UUID.randomUUID()
            test("restart does not resend even after a new session") {
                val pending=j.pendingRequests().single()
                check(pending.operationId==r.operationId && pending.key==key && pending.actorId==p.actorId &&
                    pending.expectedRevision=="7" && pending.content==r.content)
                check(j.reserve(r,p.sessionId,ctx(),today)==null)
                val new=p.copy(sessionId=session)
                check(j.reserve(final(new),session,ctx(new),today)==null)
            }
            test("superseded lookup and changed session rejected") {
                val a=checkNotNull(j.beginLookup(r.operationId,read,session)); val b=checkNotNull(j.beginLookup(r.operationId,read,session))
                check(!j.reconcile(a,receipt,read,session,settlement)); check(!j.reconcile(b,receipt,read,p.sessionId,settlement))
                check(!j.reconcile(b,receipt,read,session,settlement))
            }
            test("absent or mismatched receipt stays pending") {
                for (bad in listOf(null,Q.Receipt(key,r.operationId,r.content,"9",p.actorId,"7",yes),Q.Receipt(key,r.operationId,r.content,"8",p.actorId,"7",P.Evidence.UNKNOWN))) {
                    check(!j.reconcile(checkNotNull(j.beginLookup(r.operationId,read,session)),bad,read,session,settlement))
                    check(j.pendingRequests().map { it.operationId }==listOf(r.operationId))
                }
            }
            test("receipt alone and invalid baseline stay pending") {
                val other=P.Observation(key,P.Content.Present("a".repeat(64)))
                val foreign=P.Observation(key.copy(employeeId=UUID.randomUUID()),r.content)
                val bad=listOf(null,
                    J.Settlement(settled,settled,P.Remote(settled,"8"),P.Evidence.UNKNOWN,false),
                    J.Settlement(other,settled,P.Remote(settled,"8"),yes,false),
                    J.Settlement(foreign,settled,P.Remote(settled,"8"),yes,false),
                    J.Settlement(settled,foreign,P.Remote(settled,"8"),yes,false),
                    J.Settlement(settled,settled,P.Remote(foreign,"8"),yes,false),
                    J.Settlement(other,other,P.Remote(other,"8"),yes,true),
                    J.Settlement(settled,settled,P.Remote(settled,"7"),yes,true),
                    J.Settlement(settled,settled,P.Remote(settled,"08"),yes,true),
                    J.Settlement(settled,settled,P.Remote(settled,null),yes,true),
                    J.Settlement(settled,settled,P.Remote(other,"9"),yes,true),
                    J.Settlement(other,other,P.Remote(other,"9"),yes,false))
                for (s in bad) {
                    val lookup=checkNotNull(j.beginLookup(r.operationId,read,session))
                    check(!j.reconcile(lookup,receipt,read,session,s))
                    check(!j.reconcile(lookup,receipt,read,session,settlement))
                    check(j.usage().pending==1)
                }
            }
            test("exact receipt confirms without resending") {
                val lookup=checkNotNull(j.beginLookup(r.operationId,read,session))
                check(j.reconcile(lookup,receipt,read,session,settlement)); check(j.pendingRequests().map { it.operationId }.isEmpty())
                check(!j.reconcile(lookup,receipt,read,session,settlement))
            }
        }
        test("confirmed tombstone survives reopen") {
            J(file,secret,account,false).use { j ->
                check(j.pendingRequests().map { it.operationId }.isEmpty()); check(j.reserve(r,p.sessionId,ctx(),today)==null)
                check(j.beginLookup(r.operationId,read,p.sessionId)==null)
            }
        }
        test("superseded commit requires explicit review and survives restart") {
            val second=File(root,"second.override")
            J(second,secret,account,true).use { j ->
                check(j.reserve(r,p.sessionId,ctx(),today)===r)
                val lookup=checkNotNull(j.beginLookup(r.operationId,read,p.sessionId))
                check(!j.reconcile(lookup,receipt,read,p.sessionId))
            }
            val session=UUID.randomUUID()
            J(second,secret,account,false).use { j ->
                check(j.pendingRequests().single().operationId==r.operationId)
                val newest=P.Observation(key,P.Content.Present("b".repeat(64)))
                val reviewed=J.Settlement(newest,newest,P.Remote(newest,"12"),yes,true)
                check(j.reconcile(checkNotNull(j.beginLookup(r.operationId,read,session)),receipt,read,session,reviewed))
                check(j.usage().confirmed==1)
            }
            J(second,secret,account,false).use { j -> check(j.usage().pending==0 && j.usage().confirmed==1) }
        }
        test("exact cancellation survives restart and rejects stale or foreign proofs") {
            val f=File(root,"fence.override")
            val session=UUID.randomUUID(); val fc=Q.FenceContext(read,session,true)
            val base=P.Observation(key,P.Content.Present("c".repeat(64)))
            val matching=J.Settlement(base,base,P.Remote(base,"7"),yes,false)
            fun proof(a:J.FenceAttempt,ticket:UUID=p.ticketId)=J.FenceProof(key,r.operationId,"7",r.content,p.actorId,p.sessionId,ticket,session,a.nonce,yes)
            J(f,secret,account,true).use { j -> check(j.reserve(r,p.sessionId,ctx(),today)===r) }
            J(f,secret,account,false).use { j ->
                val pending=j.pendingRequests().single()
                check(pending.ticketId==p.ticketId && pending.originalSessionId==p.sessionId && pending.statusId==p.statusId && pending.baseRevision==p.baseRevision)
                check(j.beginFence(r.operationId,Q.FenceContext(read,session,false),session)==null)
                val a=checkNotNull(j.beginFence(r.operationId,fc,session)); val b=checkNotNull(j.beginFence(r.operationId,fc,session))
                check(!j.reconcileFenced(a,fc,session,proof(a),matching))
                check(!j.reconcileFenced(b,fc,session,proof(b,UUID.randomUUID()),matching))
                val c=checkNotNull(j.beginFence(r.operationId,fc,session))
                check(!j.reconcileFenced(c,fc,session,proof(c),J.Settlement(base,base,P.Remote(base,"6"),yes,true)))
                check(j.usage().pending==1)
                val d=checkNotNull(j.beginFence(r.operationId,fc,session)); check(j.reconcileFenced(d,fc,session,proof(d),matching))
                check(!j.reconcileFenced(d,fc,session,proof(d),matching)); check(j.usage().fenced==1 && j.usage().confirmed==0)
            }
            J(f,secret,account,false).use { j -> check(j.isFenced(r.operationId)); check(j.pendingRequests().isEmpty()); check(j.reserve(r,p.sessionId,ctx(),today)==null) }
        }
        test("ATO1 pending and committed records retain identity when upgraded") {
            for (committed in listOf(false,true)) {
                val legacy=File(root,"legacy-$committed.override")
                val header="ATOE".toByteArray(Charsets.US_ASCII)
                val bytes=java.io.ByteArrayOutputStream()
                java.io.DataOutputStream(bytes).use { out ->
                    out.writeInt(0x41544F31); out.writeInt(1)
                    listOf(key.organizationId,key.employeeId,key.officialDate,p.actorId,p.sessionId,p.ticketId,p.statusId).forEach { out.writeUTF(it.toString()) }
                    out.writeLong(p.baseRevision); out.writeLong(7); out.writeBoolean(committed)
                }
                val cipher=javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,secret)
                listOf(header,legacy.canonicalPath.toByteArray(Charsets.UTF_8),account.organizationId.toString().toByteArray(Charsets.US_ASCII),account.actorId.toString().toByteArray(Charsets.US_ASCII)).forEach { cipher.updateAAD(it) }
                legacy.writeBytes(header+cipher.iv+cipher.doFinal(bytes.toByteArray()))
                J(legacy,secret,account,false).use { j ->
                    check(j.usage().confirmed==(if (committed) 1 else 0)); check(!j.isFenced(r.operationId))
                    if (!committed) {
                        check(j.pendingRequests().single().ticketId==p.ticketId)
                        check(j.reconcile(checkNotNull(j.beginLookup(r.operationId,read,p.sessionId)),receipt,read,p.sessionId,settlement))
                    } else {
                        val fresh=p.copy(key=key.copy(employeeId=UUID.randomUUID()),ticketId=UUID.randomUUID())
                        check(j.reserve(final(fresh),fresh.sessionId,ctx(fresh),today)!=null)
                    }
                }
                J(legacy,secret,account,false).use { j -> check(j.usage().confirmed==1 && !j.isFenced(r.operationId)); check(j.reserve(r,p.sessionId,ctx(),today)==null) }
            }
        }
        test("tampering fails closed without overwriting") {
            val bytes=file.readBytes(); bytes[bytes.lastIndex]=(bytes.last().toInt() xor 1).toByte(); file.writeBytes(bytes)
            check(runCatching { J(file,secret,account,false) }.isFailure)
            check(file.readBytes().contentEquals(bytes)); check(runCatching { J(file,secret,account,true) }.isFailure)
        }
    } finally { root.deleteRecursively() }
    println("Confirmed override journal: $passed cases passed")
}
