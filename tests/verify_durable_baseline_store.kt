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

private class DurableBaselineKeys : K.KeyBackend {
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
    val good=P.Observation(key,P.Content.Present(digest))
    val bad=P.Observation(key,P.statusDigest(id(9)))
    val exact=P.Remote(good,"1")
    val root=Files.createTempDirectory("durable-baseline-").toFile()
    try {
        val keys=DurableBaselineKeys()
        val factory=K.forTest(root,keys)
        check(runCatching{factory.openBaseline(account,false)}.isFailure)
        factory.openBaseline(account,true).use { store ->
            check(store.read(key)==null)
            check(runCatching{factory.openBaseline(account,true)}.isFailure)
            check(runCatching{factory.openBaseline(account,false)}.isFailure)
            check(!store.persist(exact){false})
            check(store.read(key)==null)
            check(store.persist(exact){true})
            check(store.read(key)?.observation?.content==good.content)
            check(!store.persist(P.Remote(bad,"1")){true})
            check(!store.persist(P.Remote(good,"01")){true})
            check(!store.persist(P.Remote(good,"0")){true})
            check(!store.persist(P.Remote(P.Observation(P.Key(id(99),id(2),day),good.content),"1")){true})
            check(store.persist(P.Remote(good,"2")){true})
            check(!store.persist(exact){true})
        }
        factory.openBaseline(account,false).use { store ->
            check(store.read(key)?.revision=="2")
            check(store.read(key)?.observation?.content==good.content)
        }
        factory.openBaseline(other,true).use { check(it.read(key)==null) }
        val secondKey=P.Key(key.organizationId,id(10),day)
        val secondDigest=P.statusDigest(status).digest
        val secondOperation=P.operationId(secondKey,"0",secondDigest)
        val secondCtx=P.WriteContext(secondKey,secondOperation,day,yes,yes,yes,yes,yes,account.actorId)
        val secondRead=Q.ReadContext(secondKey,secondOperation,account.actorId,yes,yes)
        val secondLocal=P.Observation(secondKey,P.Content.Present(secondDigest))
        val secondRemote=P.Remote(secondLocal,"1")
        M.forTest(root,keys).use { m ->
            val s=m.open(account,id(4),yes,true,true,0)
            check(s.reserveOrdinaryReview(secondKey,0,status,secondCtx,day))
            val entry=s.recoveryRequests().single().entryId
            val attempt=checkNotNull(s.beginReceiptLookup(secondKey,entry,secondRead))
            val raw=(W.receiptRequest(attempt).toString(Charsets.US_ASCII).dropLast(1)+
                ",\"result\":\"committed\",\"revision\":\"1\"}").toByteArray(Charsets.US_ASCII)
            val channel=W.VerifiedChannel(attempt.sessionId,account,yes,yes,
                attempt.lookup.nonce,MessageDigest.getInstance("SHA-256").digest(raw))
            check(s.reconcileReceiptReply(attempt,secondRead,channel,200,"application/json",raw))
            factory.openBaseline(other,false).use { wrong ->
                check(!s.completeWithBaselineStore(secondKey,entry,wrong,{secondRead},{secondLocal},{secondRemote}))
                check(wrong.read(secondKey)==null)
            }
            factory.openBaseline(account,false).use { store ->
                check(s.completeWithBaselineStore(secondKey,entry,store,{secondRead},{secondLocal},{secondRemote}))
                check(store.read(secondKey)?.revision=="1")
            }
            val reopened=m.open(account,id(6),yes,false,false,0)
            check(reopened.snapshot(secondKey)==null)
        }
        factory.openBaseline(account,false).use { store ->
            check(store.read(secondKey)?.observation?.content==secondLocal.content)
            check(store.read(secondKey)?.revision=="1")
        }
        val files=root.resolve("attendance_baselines").listFiles()!!.filter{it.name.endsWith(".baseline")}
        check(files.size==2)
        for(file in files){
            val bytes=file.readBytes()
            check(bytes.copyOfRange(0,4).contentEquals("ATBE".toByteArray()))
            check(!bytes.toString(Charsets.ISO_8859_1).contains(digest))
        }
        val accountFile=root.resolve("attendance_baselines").resolve(K.accountIdentity(account)+".baseline")
        val raw=accountFile.readBytes()
        raw[raw.lastIndex]=(raw.last().toInt() xor 1).toByte()
        accountFile.writeBytes(raw)
        check(runCatching{factory.openBaseline(account,false)}.isFailure)
        factory.openBaseline(other,false).use { check(it.read(key)==null) }
    } finally {root.deleteRecursively()}
    println("PASS encrypted baseline persistence, account isolation, revision guard and durable completion")
}
