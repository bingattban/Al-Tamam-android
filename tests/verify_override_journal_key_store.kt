import com.altamam.app.model.UserRole
import com.altamam.app.security.OverrideJournalKeyStore as K
import com.altamam.app.security.SyncQueueKeyStore as S
import com.altamam.app.security.AttendanceOverridePreflight as O
import com.altamam.app.security.AttendanceSyncPreflight as P
import com.altamam.app.security.AttendanceSyncQueue as Q
import com.altamam.app.security.CloudEditPolicy as C
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

private class OverrideTestKeys : S.KeyBackend {
    val entries = mutableMapOf<String, SecretKey>()
    var created = 0
    var failLoad = false
    override fun exists(alias: String) = alias in entries
    override fun load(alias: String) = if (failLoad) null else entries[alias]
    override fun create(alias: String): SecretKey {
        check(!exists(alias)); created++
        return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { entries[alias] = it }
    }
}
fun main() {
    val today=LocalDate.parse("2026-11-28")
    val key=P.Key(UUID(1,1),UUID(2,2),today)
    val p=O.Proposal(key,UUID(3,3),UUID(4,4),UUID(5,5),UUID(6,6),2)
    val a=Q.AccountScope(key.organizationId,p.actorId)
    val b=Q.AccountScope(key.organizationId,UUID(7,7))
    val c=Q.AccountScope(UUID(8,8),p.actorId)
    val yes=P.Evidence.CONFIRMED
    val conflict=C.Conflict(p.ticketId,7,UserRole.SUPERVISOR,"attendance",true)
    val context=P.WriteContext(key,P.operationId(key,"7",P.statusDigest(p.statusId).digest),today,yes,yes,yes,yes,yes,p.actorId)
    val r=checkNotNull(O.confirm(checkNotNull(O.review(p,conflict,UserRole.ADMIN,yes)),p,conflict,UserRole.ADMIN,context,today,true))
    val read=Q.ReadContext(key,r.operationId,p.actorId,yes,yes)
    val receipt=Q.Receipt(key,r.operationId,r.content,"8",p.actorId,"7",yes)
    val settled = P.Observation(key,r.content)
    val settlement = com.altamam.app.security.ConfirmedOverrideJournal.Settlement(settled,settled,P.Remote(settled,"8"),yes,false)
    val newer=UUID(9,9)
    var passed=0
    fun fails(block:()->Unit) = check(runCatching(block).isFailure)
    fun test(name:String,body:(K,OverrideTestKeys,File)->Unit) {
        val root=Files.createTempDirectory("override-key-test").toFile()
        try { val keys=OverrideTestKeys(); K.forTest(root,keys).use { body(it,keys,root) }; passed++; println("PASS $name") }
        finally { root.deleteRecursively() }
    }
    fun file(root:File)=File(root,"override_journals/${K.accountIdentity(a)}.override")
    test("separate accounts, organizations and queue namespace") { f,keys,root ->
        val s=f.openSession(a,p.sessionId,yes,true)
        check(s.reserve(r,context,today)===r)
        val second=f.openSession(b,newer,yes,true); fails { s.pendingRequests() }
        check(second.pendingRequests().isEmpty() && second.reserve(r,context,today)==null)
        val third=f.openSession(c,newer,yes,true); fails { second.pendingRequests() }
        check(third.pendingRequests().isEmpty())
        val reopened=f.openSession(a,newer,yes,false); fails { third.pendingRequests() }
        check(reopened.pendingRequests().single().operationId==r.operationId)
        check(keys.created==3 && file(root).isFile)
        check(K.aliasFor(a)!=S.aliasFor(S.accountIdentity(a)))
        check(keys.entries.values.map { it.encoded.toList() }.distinct().size==3)
    }
    test("session binding, old callbacks and retention counts") { f,_,_ ->
        val s=f.openSession(a,p.sessionId,yes,true)
        check(s.usage().pending==0 && s.usage().capacity==256)
        check(s.reserve(r,context,today)===r)
        val old=checkNotNull(s.beginLookup(r.operationId,read))
        val next=f.openSession(a,newer,yes,false)
        fails { s.reconcile(old,receipt,read,settlement) }
        check(!next.reconcile(old,receipt,read,settlement) && next.reserve(r,context,today)==null)
        check(next.usage().pending==1 && next.usage().confirmed==0)
        check(next.reconcile(checkNotNull(next.beginLookup(r.operationId,read)),receipt,read,settlement))
        check(next.usage().pending==0 && next.usage().confirmed==1)
        f.closeSession(); f.closeSession(); fails { next.usage() }
        val reopened=f.openSession(a,p.sessionId,yes,false)
        check(reopened.usage().confirmed==1 && reopened.reserve(r,context,today)==null)
    }
    test("old confirmation rejected before first reserve in new session") { f,_,_ ->
        val s=f.openSession(a,newer,yes,true)
        check(s.reserve(r,context,today)==null && s.usage().pending==0)
    }
    test("failed switch closes previous handle, invalid evidence creates nothing") { f,keys,_ ->
        val s=f.openSession(a,p.sessionId,yes,true)
        fails { f.openSession(b,newer,P.Evidence.UNKNOWN,true) }; fails { s.pendingRequests() }
        fails { f.openSession(b,UUID(0,0),yes,true) }; check(keys.created==1)
        val reopened=f.openSession(a,newer,yes,false)
        fails { f.openSession(b,newer,yes,false) }; fails { reopened.usage() }; check(keys.created==1)
    }
    test("missing and unavailable key never reset journal") { f,keys,root ->
        f.openSession(a,p.sessionId,yes,true).close(); val original=file(root).readBytes()
        keys.failLoad=true; fails { f.openSession(a,newer,yes,false) }; keys.failLoad=false
        keys.entries.clear(); fails { f.openSession(a,newer,yes,false) }; fails { f.openSession(a,newer,yes,true) }
        check(keys.created==1 && file(root).readBytes().contentEquals(original))
    }
    test("orphan key and missing file fail closed") { f,keys,root ->
        fails { f.openSession(a,newer,yes,false) }; check(keys.created==0)
        keys.create(K.aliasFor(a)); fails { f.openSession(a,newer,yes,true) }; fails { f.openSession(a,newer,yes,false) }
        check(keys.created==1 && !file(root).exists())
    }
    test("exclusive journal across factories") { f,keys,root ->
        val s=f.openSession(a,p.sessionId,yes,true)
        K.forTest(root,keys).use { other ->
            fails { other.openSession(a,newer,yes,false) }; fails { other.openSession(a,newer,yes,true) }
            check(s.usage().pending==0); f.closeSession(); other.openSession(a,newer,yes,false).close()
        }; check(keys.created==1)
    }
    test("tampered journal never recreated") { f,keys,root ->
        f.openSession(a,p.sessionId,yes,true).close(); val data=file(root).readBytes()
        data[data.lastIndex]=(data.last().toInt() xor 1).toByte(); file(root).writeBytes(data)
        fails { f.openSession(a,newer,yes,false) }; fails { f.openSession(a,newer,yes,true) }
        check(keys.created==1 && file(root).readBytes().contentEquals(data))
    }
    test("symlink journal and locks rejected before key generation") { f,keys,root ->
        val folder=file(root).parentFile; check(folder.mkdirs()); val outside=File(root,"outside").apply { writeText("untouched") }
        for (name in listOf(file(root).name,"${K.accountIdentity(a)}.provision.lock","${file(root).name}.lock")) {
            val link=File(folder,name); Files.createSymbolicLink(link.toPath(),outside.toPath())
            fails { f.openSession(a,p.sessionId,yes,true) }; check(outside.readText()=="untouched" && keys.created==0)
            Files.delete(link.toPath())
        }
    }
    println("Override journal key store: $passed cases passed")
}
