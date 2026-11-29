import com.altamam.app.security.SyncQueueKeyStore as K
import com.altamam.app.security.AttendanceSyncQueue as Q
import com.altamam.app.security.AttendanceSyncPreflight as P
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.util.UUID
import javax.crypto.SecretKey
import javax.crypto.KeyGenerator

private class SyncTestKeys : K.KeyBackend {
    val entries = mutableMapOf<String, SecretKey>()
    var created = 0
    var failLoad = false
    override fun exists(alias: String) = entries.containsKey(alias)
    override fun load(alias: String) = if (failLoad) null else entries[alias]
    override fun create(alias: String): SecretKey {
        check(!exists(alias))
        created++
        return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { entries[alias] = it }
    }
}

fun main() {
    var passed = 0
    val id = "test-queue"
    val alias = K.aliasFor(id)
    val key = P.Key(UUID(1, 1), UUID(2, 2), LocalDate.of(2026, 11, 27))
    val base = P.Observation(key, P.Content.Present("a".repeat(64)))
    val local = P.Observation(key, P.Content.Present("b".repeat(64)))
    val remote = P.Remote(base, "v1")
    fun test(name: String, block: (K, SyncTestKeys, File) -> Unit) {
        val dir = Files.createTempDirectory("sync-key-test-").toFile()
        try { val keys = SyncTestKeys(); block(K.forTest(dir, keys), keys, File(dir,"sync_checkpoints/$id.sync")); passed++; println("PASS $name") }
        finally { dir.deleteRecursively() }
    }
    fun fails(block: () -> Unit) = check(runCatching(block).isFailure)
    test("create and reopen with stable dedicated key") { f, keys, file ->
        val entry = f.open(id,true,0).use { q -> check(q.enqueue(local,remote,base)==Q.Enqueue.ADDED); q.snapshot(key)!!.entryId }
        f.open(id,false,0).use { check(it.snapshot(key)!!.entryId==entry) }
        check(keys.created==1 && file.readBytes().copyOfRange(0,4).toString(Charsets.US_ASCII)=="ATQE")
    }
    test("missing checkpoint never creates key on reopen") { f, keys, _ -> fails { f.open(id,false,0).close() }; check(keys.created==0) }
    test("missing key cannot replace existing checkpoint") { f, keys, file ->
        f.open(id,true,0).close(); val bytes=file.readBytes(); keys.entries.clear()
        fails { f.open(id,false,0).close() }; fails { f.open(id,true,0).close() }
        check(keys.created==1 && file.readBytes().contentEquals(bytes))
    }
    test("orphan alias cannot be overwritten") { f, keys, file ->
        keys.create(alias); fails { f.open(id,true,0).close() }; fails { f.open(id,false,0).close() }
        check(keys.created==1 && !file.exists())
    }
    test("unavailable key does not regenerate") { f, keys, file ->
        f.open(id,true,0).close(); val bytes=file.readBytes(); keys.failLoad=true
        fails { f.open(id,false,0).close() }; check(keys.created==1 && file.readBytes().contentEquals(bytes))
    }
    test("duplicate create and concurrent open rejected") { f, keys, _ ->
        f.open(id,true,0).use { fails { f.open(id,true,0).close() }; fails { f.open(id,false,0).close() } }
        f.open(id,false,0).close(); check(keys.created==1)
    }
    test("identity and arguments checked before key creation") { f, keys, _ ->
        for (bad in listOf("", "../x", "a/b", "a b", "x".repeat(81))) fails { f.open(bad,true,0).close() }
        fails { f.open(id,true,-1).close() }; fails { f.open(id,true,0,0).close() }; check(keys.created==0)
    }
    test("different queue identities use different keys") { f, keys, _ ->
        f.open(id,true,0).close(); f.open("other",true,0).close(); check(keys.entries.size==2)
        check(!keys.entries[alias]!!.encoded.contentEquals(keys.entries[K.aliasFor("other")]!!.encoded))
    }
    test("checkpoint corruption cannot trigger reset") { f, keys, file ->
        f.open(id,true,0).close(); val bytes=file.readBytes(); bytes[bytes.lastIndex]=(bytes.last().toInt() xor 1).toByte(); file.writeBytes(bytes)
        fails { f.open(id,false,0).close() }; fails { f.open(id,true,0).close() }
        check(keys.created==1 && file.readBytes().contentEquals(bytes))
    }
    val account = Q.AccountScope(key.organizationId, UUID(5,5))
    val other = Q.AccountScope(key.organizationId, UUID(6,6))
    val otherOrg = Q.AccountScope(UUID(7,7), account.actorId)
    val yes = P.Evidence.CONFIRMED
    fun evidence(actor: UUID = account.actorId) = P.WriteContext(key, P.plan(local,remote,base).operationId!!,
        key.officialDate,yes,yes,yes,yes,yes,actor)
    test("account partition isolates users and organizations, including unsent proposals") { f, keys, _ ->
        val a = f.openAccount(account,true,0)
        check(a.enqueue(local,remote,base)==Q.Enqueue.ADDED)
        val entry = a.snapshot(key)!!.entryId
        val b = f.openAccount(other,true,0)
        fails { a.keys() }; check(b.keys().isEmpty())
        check(b.enqueue(local,remote,base)==Q.Enqueue.ADDED)
        check(b.snapshot(key)!!.entryId != entry)
        val c = f.openAccount(otherOrg,true,0)
        fails { b.keys() }; check(c.keys().isEmpty())
        check(c.enqueue(local,remote,base)==Q.Enqueue.NOT_CANDIDATE)
        check(keys.created==3)
        val restored = f.openAccount(account,false,0)
        fails { c.keys() }; check(restored.snapshot(key)!!.entryId==entry)
        check(restored.snapshot(key)!!.attempts==0)
        f.closeAccount()
    }
    test("wrong actor cannot claim even before first attempt") { f, _, _ ->
        val q = f.openAccount(account,true,0)
        check(q.enqueue(local,remote,base)==Q.Enqueue.ADDED)
        check(q.claim(local,remote,base,evidence(other.actorId),0,key.officialDate)==null)
        check(q.snapshot(key)!!.attempts==0 && q.snapshot(key)!!.state==Q.State.WAITING)
        check(q.claim(local,remote,base,evidence(),0,key.officialDate)!!.actorId==account.actorId)
        f.closeAccount()
    }
    test("switch invalidates old claims and preserves unresolved request") { f, _, _ ->
        val q = f.openAccount(account,true,0)
        q.enqueue(local,remote,base)
        val claim = q.claim(local,remote,base,evidence(),0,key.officialDate)!!
        val receipt = Q.Receipt(key,claim.operationId,local.content as P.Content.Present,"v2",account.actorId,"v1",yes)
        val b = f.openAccount(other,true,0)
        fails { q.acknowledge(claim,receipt) }; check(!b.acknowledge(claim,receipt))
        val restored = f.openAccount(account,false,0)
        check(restored.snapshot(key)!!.state==Q.State.REVIEW)
        check(!restored.acknowledge(claim,receipt))
        val read = Q.ReadContext(key,claim.operationId,account.actorId,yes,yes)
        val lookup = restored.beginLookup(key,restored.snapshot(key)!!.entryId,read)!!
        check(restored.reconcile(lookup,read,receipt))
        f.closeAccount()
    }
    test("failed switch and logout invalidate old handles without resetting files") { f, keys, _ ->
        val q = f.openAccount(account,true,0); q.enqueue(local,remote,base)
        fails { f.openAccount(other,false,0) }
        fails { q.keys() }; check(keys.created==1)
        val reopened = f.openAccount(account,false,0); check(reopened.keys()==listOf(key))
        f.closeAccount(); f.closeAccount(); fails { reopened.keys() }
    }
    test("legacy namespace cannot open account checkpoint and legacy data is not imported") { f, keys, _ ->
        f.open(id,true,0).use { it.enqueue(local,remote,base) }
        val q = f.openAccount(account,true,0); check(q.keys().isEmpty())
        val scopedId = K.accountIdentity(account)
        check(scopedId.length<=80 && scopedId != K.accountIdentity(other) && scopedId != K.accountIdentity(otherOrg))
        fails { f.open(scopedId,false,0) }; fails { f.open(scopedId,true,0) }
        f.closeAccount(); f.open(id,false,0).use { check(it.keys()==listOf(key)) }; check(keys.created==2)
    }
    test("scoped restore rejects wrong organization or attempted actor without rewriting") { f, keys, file ->
        for (scope in listOf(account,otherOrg)) {
            val scopedId=K.accountIdentity(scope)
            val target=File(file.parentFile,"$scopedId.sync")
            check(target.parentFile.isDirectory || target.parentFile.mkdirs())
            val k=keys.create(K.aliasFor(scopedId))
            Q.encryptedDurable(target,true,0,k).use { q ->
                q.enqueue(local,remote,base)
                check(q.claim(local,remote,base,evidence(other.actorId),0,key.officialDate)!=null)
            }
            val original=target.readBytes()
            fails { f.openAccount(scope,false,0) }
            check(target.readBytes().contentEquals(original))
        }
    }
    test("zero account identifiers rejected") { _, keys, _ ->
        fails { Q.AccountScope(UUID(0,0),account.actorId) }
        fails { Q.AccountScope(account.organizationId,UUID(0,0)) }
        check(keys.created==0)
    }
    println("$passed sync key store checks passed")
}
