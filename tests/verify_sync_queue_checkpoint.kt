import com.altamam.app.security.AttendanceSyncPreflight as P
import com.altamam.app.security.AttendanceSyncQueue as Q
import java.nio.file.Files
import java.io.File
import java.time.LocalDate
import java.util.UUID

fun main() {
    val key = P.Key(UUID(1,1), UUID(2,2), LocalDate.of(2026,11,27))
    val a = P.Content.Present("a".repeat(64)); val b = P.Content.Present("b".repeat(64))
    val base = P.Observation(key,a); val local = P.Observation(key,b); val remote = P.Remote(base,"v1")
    var passed = 0
    fun test(name: String, block: (File) -> Unit) {
        val dir = Files.createTempDirectory("atq_test").toFile()
        try { block(File(dir,"queue.sync")); passed++; println("PASS $name") } finally { dir.deleteRecursively() }
    }
    fun create(f: File) = Q.durable(f,true,0)
    fun open(f: File, now: Long = 0) = Q.durable(f,false,now)
    fun add(q: Q) { check(q.enqueue(local,remote,base)==Q.Enqueue.ADDED) }
    val actor = UUID(5,5); val otherActor = UUID(6,6)
    val yes = P.Evidence.CONFIRMED
    fun readContext(who: UUID = actor, k: P.Key = key, op: String = P.plan(local,remote,base).operationId!!,
                    session: P.Evidence = yes, scope: P.Evidence = yes) = Q.ReadContext(k,op,who,session,scope)
    fun evidence(allowed: Boolean = true, who: UUID = actor) = P.WriteContext(key, checkNotNull(P.plan(local,remote,base).operationId),
        key.officialDate, P.Evidence.CONFIRMED, if (allowed) P.Evidence.CONFIRMED else P.Evidence.DENIED,
        P.Evidence.CONFIRMED, P.Evidence.CONFIRMED, P.Evidence.CONFIRMED, who)
    fun claim(q: Q, now: Long = 0) = checkNotNull(q.claim(local,remote,base,evidence(),now,key.officialDate))
    fun receipt(c: Q.Claim) = Q.Receipt(key,c.operationId,b,"v2",c.actorId,c.expectedRevision,yes)
    test("waiting survives reopening") { f ->
        val id = create(f).use { add(it); it.snapshot(key)!!.entryId }
        open(f).use { check(it.keys()==listOf(key)); check(it.snapshot(key)!!.entryId==id); check(it.enqueue(local,remote,base)==Q.Enqueue.ALREADY_PENDING); claim(it) }
    }
    test("inflight goes to review and stale claim rejected") { f ->
        val c = create(f).use { add(it); claim(it) }
        repeat(2) { open(f).use { check(it.snapshot(key)!!.state==Q.State.REVIEW); check(it.snapshot(key)!!.attempts==1); check(!it.acknowledge(c,receipt(c))); check(it.claim(local,remote,base,evidence(),0,key.officialDate)==null) } }
    }
    test("retry delay restarts after reboot with same operation ID") { f ->
        val c = create(f).use { add(it); val x=claim(it,50000); check(it.recordFailure(x,50001,Q.Failure.VERIFIED_ROLLBACK,"55P03")); x }
        open(f,100).use { check(it.snapshot(key)!!.readyAtMs==2100L); check(it.claim(local,remote,base,evidence(),2099,key.officialDate)==null); val next=claim(it,2100); check(next.operationId==c.operationId && next.lease!=c.lease); check(it.snapshot(key)!!.attempts==2) }
    }
    test("acknowledged and explicit removal survive restart") { f ->
        create(f).use { add(it); val c=claim(it); check(it.acknowledge(c,receipt(c))) }
        open(f).use { val snap = it.snapshot(key)!!; check(snap.state==Q.State.ACKNOWLEDGED && snap.acknowledgedRevision == "v2")
            check(!it.removeTerminal(key,snap.entryId)); check(it.removeAcknowledged(key,snap.entryId,local,P.Remote(local,"v2"),readContext())) }
        open(f).use { check(it.keys().isEmpty()) }
    }
    test("permission denial durable") { f -> create(f).use { add(it); check(it.claim(local,remote,base,evidence(false),0,key.officialDate)==null) }; open(f).use { check(it.snapshot(key)!!.state==Q.State.REVIEW) } }
    test("exclusive owner and close") { f -> create(f).use { check(runCatching { open(f) }.isFailure) }; open(f).use { }; val q=open(f); q.close(); q.close(); check(runCatching { q.keys() }.isFailure) }
    test("no implicit creation or overwrite") { f -> check(runCatching { open(f) }.isFailure); create(f).use { add(it) }; check(runCatching { create(f) }.isFailure); open(f).use { check(it.keys()==listOf(key)) } }
    test("checksum rejects corruption") { f -> create(f).use { add(it) }; val bytes=f.readBytes(); bytes[10]=(bytes[10].toInt() xor 1).toByte(); f.writeBytes(bytes); check(runCatching { open(f) }.isFailure); check(f.readBytes().contentEquals(bytes)) }
    test("truncation rejected") { f -> create(f).close(); f.writeBytes(f.readBytes().copyOf(20)); check(runCatching { open(f) }.isFailure) }
    test("oversized checkpoint rejected") { f -> create(f).close(); java.io.RandomAccessFile(f,"rw").use { it.setLength(1024L*1024+1) }; check(runCatching { open(f) }.isFailure) }
    test("capacity mismatch does not discard records") { f -> create(f).use { add(it); val k=key.copy(employeeId=UUID(3,3)); val bb=P.Observation(k,a); check(it.enqueue(P.Observation(k,b),P.Remote(bb,"v1"),bb)==Q.Enqueue.ADDED) }; check(runCatching { Q.durable(f,false,0,1) }.isFailure); open(f).use { check(it.keys().size==2) } }
    test("failed atomic publication poisons live queue") { f -> create(f).use { q -> check(f.delete()); check(f.mkdir()); File(f,"blocker").writeText("x"); check(runCatching { add(q) }.isFailure); check(runCatching { q.snapshot(key) }.isFailure); check(runCatching { q.claim(local,remote,base,evidence(),0,key.officialDate) }.isFailure) } }
    test("reopened retry rechecks permission") { f -> create(f).use { add(it); check(it.recordFailure(claim(it),0,Q.Failure.VERIFIED_ROLLBACK,"55P03")) }; open(f).use { check(it.claim(local,remote,base,evidence(false),2000,key.officialDate)==null); check(it.snapshot(key)!!.state==Q.State.REVIEW) } }
    fun legacy(f: File, state: Q.State, attempts: Int, version: Int = 0x41545131, receiptRevision: String? = null) {
        val bytes = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(bytes).use { out ->
            out.writeInt(version); out.writeInt(1)
            listOf(key.organizationId.toString(), key.employeeId.toString(), key.officialDate.toString(), UUID(4,4).toString(),
                checkNotNull(P.plan(local,remote,base).operationId), "v1", b.digest, state.name).forEach(out::writeUTF)
            out.writeInt(attempts)
            if (version != 0x41545131) { out.writeBoolean(receiptRevision != null); receiptRevision?.let(out::writeUTF) }
            if (version == 0x41545134) { out.writeBoolean(attempts > 0); if (attempts > 0) out.writeUTF(actor.toString()) }
        }
        val body=bytes.toByteArray()
        f.writeBytes(body + java.security.MessageDigest.getInstance("SHA-256").digest(body))
    }
    test("legacy acknowledgement without receipt revision becomes review") { f ->
        legacy(f,Q.State.ACKNOWLEDGED,1)
        repeat(2) { open(f).use { q -> val snap=q.snapshot(key)!!; check(snap.state==Q.State.REVIEW && snap.acknowledgedRevision==null && snap.entryId==UUID(4,4)); check(!q.removeAcknowledged(key,snap.entryId,local,P.Remote(local,"v2"),readContext())) } }
        check(java.io.DataInputStream(f.inputStream()).use { it.readInt() } == 0x41545135)
    }
    test("legacy attempted waiting requires review without losing identity") { f ->
        for (version in listOf(0x41545131,0x41545132,0x41545133)) {
            legacy(f,Q.State.WAITING,1,version)
            repeat(2) { open(f,100).use { q -> val snap=q.snapshot(key)!!; check(snap.entryId==UUID(4,4) && snap.attempts==1 && snap.state==Q.State.REVIEW); check(q.claim(local,remote,base,evidence(),100000,key.officialDate)==null) } }
        }
    }
    test("legacy never attempted waiting remains eligible") { f ->
        for (version in listOf(0x41545131,0x41545132,0x41545133)) {
            legacy(f,Q.State.WAITING,0,version)
            open(f).use { q -> check(q.snapshot(key)!!.state==Q.State.WAITING); check(claim(q).operationId==P.plan(local,remote,base).operationId) }
        }
    }
    test("v2 acknowledged receipt retains its revision") { f ->
        legacy(f,Q.State.ACKNOWLEDGED,1,0x41545132,"v2")
        repeat(2) { open(f).use { q -> check(q.snapshot(key)!!.state==Q.State.ACKNOWLEDGED && q.snapshot(key)!!.acknowledgedRevision=="v2") } }
    }
    test("legacy malformed attempted waiting rejected before conversion") { f ->
        legacy(f,Q.State.WAITING,5,0x41545132)
        val before=f.readBytes(); check(runCatching { open(f) }.isFailure); check(before.contentEquals(f.readBytes()))
    }
    test("indeterminate result remains held after reopening") { f ->
        create(f).use { q -> add(q); check(q.recordFailure(claim(q),0,Q.Failure.INDETERMINATE)) }
        repeat(2) { open(f).use { q -> check(q.snapshot(key)!!.state==Q.State.REVIEW); check(q.claim(local,remote,base,evidence(),100000,key.officialDate)==null) } }
    }
    test("legacy invalid acknowledgement rejected") { f -> legacy(f,Q.State.ACKNOWLEDGED,0); check(runCatching { open(f) }.isFailure) }
    test("receipt revision cannot be lost after failed reconciliation") { f ->
        create(f).use { q -> add(q); check(q.acknowledge(claim(q),Q.Receipt(key,P.plan(local,remote,base).operationId!!,b,"secret-revision",actor,"v1",yes))) }
        open(f).use { q -> val snap=q.snapshot(key)!!; check(snap.acknowledgedRevision=="secret-revision"); check(!snap.toString().contains("secret-revision")); check(!q.removeAcknowledged(key,snap.entryId,local,P.Remote(local,"v3"),readContext())) }
        open(f).use { q -> val snap=q.snapshot(key)!!; check(q.removeAcknowledged(key,snap.entryId,local,P.Remote(local,"secret-revision"),readContext())) }
    }
    val secret = javax.crypto.spec.SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
    val wrong = javax.crypto.spec.SecretKeySpec(ByteArray(32) { (it + 2).toByte() }, "AES")
    fun encrypted(f: File, create: Boolean = false, k: javax.crypto.SecretKey = secret) = Q.encryptedDurable(f,create,0,k)
    test("encrypted empty and populated checkpoints reopen") { f ->
        encrypted(f,true).close(); encrypted(f).use { check(it.keys().isEmpty()); add(it) }
        encrypted(f).use { q -> check(q.keys()==listOf(key)); val c=claim(q); check(q.acknowledge(c,receipt(c))) }
        encrypted(f).use { q -> check(q.snapshot(key)!!.acknowledgedRevision=="v2") }
        check(f.readBytes().copyOfRange(0,4).toString(Charsets.US_ASCII)=="ATQE")
        check(!f.readBytes().toString(Charsets.ISO_8859_1).contains(key.employeeId.toString()))
    }
    test("wrong key does not overwrite checkpoint") { f ->
        encrypted(f,true).use { add(it) }; val before=f.readBytes()
        check(runCatching { encrypted(f,k=wrong) }.isFailure); check(before.contentEquals(f.readBytes()))
        encrypted(f).use { check(it.keys()==listOf(key)) }
    }
    test("ciphertext nonce tag and header tampering rejected") { f ->
        encrypted(f,true).use { add(it) }; val before=f.readBytes()
        for (index in listOf(0,4,16,before.lastIndex)) {
            val tampered=before.copyOf(); tampered[index]=(tampered[index].toInt() xor 1).toByte(); f.writeBytes(tampered)
            check(runCatching { encrypted(f) }.isFailure); check(f.readBytes().contentEquals(tampered))
        }; f.writeBytes(before); encrypted(f).use { check(it.keys()==listOf(key)) }
    }
    test("no implicit plaintext fallback or migration") { f ->
        create(f).use { add(it) }; val plain=f.readBytes(); check(runCatching { encrypted(f) }.isFailure)
        check(plain.contentEquals(f.readBytes())); check(f.delete()); encrypted(f,true).use { add(it) }
        val cipher=f.readBytes(); check(runCatching { open(f) }.isFailure); check(cipher.contentEquals(f.readBytes()))
    }
    test("ciphertext cannot be moved to another checkpoint path") { f ->
        encrypted(f,true).use { add(it) }; val other=File(f.parentFile,"other.sync"); f.copyTo(other)
        check(runCatching { encrypted(other) }.isFailure); encrypted(f).use { check(it.keys()==listOf(key)) }
    }
    test("fresh nonce for successive saves and recovery") { f ->
        encrypted(f,true).use { add(it) }; val before=f.readBytes().copyOfRange(4,16)
        encrypted(f).close(); check(!before.contentEquals(f.readBytes().copyOfRange(4,16)))
    }
    test("encrypted in flight restored to review") { f ->
        encrypted(f,true).use { add(it); claim(it) }; encrypted(f).use { check(it.snapshot(key)!!.state==Q.State.REVIEW) }
    }
    test("encrypted truncation rejected without replacement") { f ->
        encrypted(f,true).use { add(it) }; val truncated=f.readBytes().dropLast(1).toByteArray(); f.writeBytes(truncated)
        check(runCatching { encrypted(f) }.isFailure); check(truncated.contentEquals(f.readBytes()))
    }
    test("reopen preserves original actor and refuses account switching") { f ->
        create(f).use { q -> add(q); check(q.recordFailure(claim(q),0,Q.Failure.NOT_SENT)) }
        open(f).use { q -> check(q.claim(local,remote,base,evidence(who=otherActor),2000,key.officialDate)==null); check(q.snapshot(key)!!.attempts==1); check(claim(q,2000).actorId==actor) }
    }
    test("reconciliation survives crash but old lookup nonce does not") { f ->
        lateinit var old: Q.Lookup; lateinit var r: Q.Receipt
        create(f).use { q -> add(q); val x=claim(q); r=receipt(x); check(q.hold(x)); old=checkNotNull(q.beginLookup(key,q.snapshot(key)!!.entryId,readContext())) }
        open(f).use { q -> val snap=q.snapshot(key)!!; check(!q.reconcile(old,readContext(),r)); check(q.beginLookup(key,snap.entryId,readContext(otherActor))==null); val fresh=checkNotNull(q.beginLookup(key,snap.entryId,readContext())); check(q.reconcile(fresh,readContext(),r)) }
        open(f).use { q -> val snap=q.snapshot(key)!!; check(snap.state==Q.State.ACKNOWLEDGED && snap.acknowledgedRevision=="v2"); check(!q.removeAcknowledged(key,snap.entryId,local,P.Remote(local,"v2"),readContext(otherActor))); check(q.removeAcknowledged(key,snap.entryId,local,P.Remote(local,"v2"),readContext())) }
    }
    test("legacy attempted request has no invented actor") { f ->
        for (state in listOf(Q.State.WAITING,Q.State.IN_FLIGHT,Q.State.REVIEW)) {
            legacy(f,state,1,0x41545133)
            repeat(2) { open(f).use { q -> val snap=q.snapshot(key)!!; check(snap.state==Q.State.REVIEW); check(q.beginLookup(key,snap.entryId,readContext())==null); check(!q.removeTerminal(key,snap.entryId)); check(q.claim(local,remote,base,evidence(),100000,key.officialDate)==null) } }
        }
    }
    test("legacy acknowledged receipt retains revision but cannot be removed without actor") { f ->
        for (version in listOf(0x41545132,0x41545133)) {
            legacy(f,Q.State.ACKNOWLEDGED,1,version,"v2")
            repeat(2) { open(f).use { q -> val snap=q.snapshot(key)!!; check(snap.state==Q.State.ACKNOWLEDGED && snap.acknowledgedRevision=="v2"); check(!q.removeAcknowledged(key,snap.entryId,local,P.Remote(local,"v2"),readContext())) } }
        }
    }
    test("ATQ4 preserves actor identity when migrated to ATQ5") { f ->
        legacy(f,Q.State.IN_FLIGHT,1,0x41545134)
        open(f).use { q -> check(q.recoveryRequests().single().actorId==actor); check(q.fenceCount()==0) }
        open(f).use { q -> check(q.recoveryRequests().single().actorId==actor) }
    }
    test("full encrypted fence history preserves pending operation") { f ->
        val secret=javax.crypto.spec.SecretKeySpec(ByteArray(32){42},"AES")
        val scope=Q.AccountScope(key.organizationId,actor)
        val max=com.altamam.app.security.SyncQueueCheckpoint.MAX_FENCES
        val id=P.operationId(key,"2",b.digest)
        val records=listOf(com.altamam.app.security.SyncQueueCheckpoint.Record(key,UUID(4,4),id,"2",b.digest,Q.State.REVIEW,1,null,actor))
        val fences=(1..max).map { n -> com.altamam.app.security.SyncQueueCheckpoint.FenceRecord(key.organizationId,actor,n.toString(16).padStart(64,'0')) }
        com.altamam.app.security.SyncQueueCheckpoint(f,secret).use { it.save(records,fences) }
        val sid=UUID(7,7); val ctx=Q.FenceContext(Q.ReadContext(key,id,actor,yes,yes),sid,true)
        Q.encryptedDurableForAccount(f,false,0,secret,256,scope).use { q ->
            val entry=q.recoveryRequests().single()
            val attempt=checkNotNull(q.beginFence(key,entry.entryId,ctx,sid))
            check(!q.reconcileFenced(attempt,ctx,sid,Q.FenceProof(key,id,"2",b.digest,actor,yes),base,base,P.Remote(base,"2"),yes))
            check(q.fenceCount()==max && q.snapshot(key)?.state==Q.State.REVIEW)
        }
        Q.encryptedDurableForAccount(f,false,0,secret,256,scope).use { q -> check(q.keys()==listOf(key) && q.fenceCount()==max) }
        check(runCatching { Q.encryptedDurableForAccount(f,false,0,secret,256,Q.AccountScope(key.organizationId,otherActor)) }.isFailure)
    }
    test("scoped restore quarantines legacy incompatible revisions without dropping records") { f ->
        val scope=Q.AccountScope(key.organizationId,actor)
        val cases=listOf(Triple("v1",Q.State.WAITING,null), Triple("2",Q.State.ACKNOWLEDGED,"4"), Triple("2",Q.State.ACKNOWLEDGED,"03"), Triple("2",Q.State.ACKNOWLEDGED,"3"))
        for ((i,case) in cases.withIndex()) {
            val (expected,state,ack)=case
            val target=java.io.File(f.parentFile,"revision-$i.sync")
            val op=P.operationId(key,expected,b.digest)
            val record=com.altamam.app.security.SyncQueueCheckpoint.Record(key,UUID(4,4),op,expected,b.digest,state,1,ack,actor)
            com.altamam.app.security.SyncQueueCheckpoint(target,secret).use { it.save(listOf(record),emptyList()) }
            repeat(2) {
                Q.encryptedDurableForAccount(target,false,0,secret,256,scope).use { q ->
                    val snap=checkNotNull(q.snapshot(key))
                    check(snap.entryId==UUID(4,4) && snap.attempts==1)
                    check(snap.state==(if (i==3) Q.State.ACKNOWLEDGED else Q.State.REVIEW))
                    check(snap.acknowledgedRevision==(if (i==3) "3" else null))
                    check(!q.removeTerminal(key,snap.entryId))
                }
            }
        }
    }
    println("Sync checkpoint: $passed cases passed")
}
