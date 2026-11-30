import com.altamam.app.data.local.MigrationFieldProjection as F
import com.altamam.app.data.local.MigrationIntegratedReview as G
import com.altamam.app.data.local.MigrationIdentityMap as M
import com.altamam.app.data.local.MigrationSourceSnapshot as S
import com.altamam.app.data.local.MigrationApprovalKeyStore as K
import com.altamam.app.data.local.MigrationApprovalStore as Store
import com.altamam.app.data.local.MigrationApprovalReference as R
import com.altamam.app.data.local.MigrationAdministrativeReview as A
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import com.altamam.app.data.local.MigrationCalendarPreview as C
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
private class Keys : K.KeyBackend {
    @Volatile var key: SecretKey? = null
    var creates = 0
    var fail = false
    override fun exists(alias: String): Boolean { check(alias == K.ALIAS); return key != null }
    override fun load(alias: String): SecretKey? { check(alias == K.ALIAS); return key }
    override fun create(alias: String): SecretKey {
        check(alias == K.ALIAS && key == null); creates++
        if (fail) error("private provider failure")
        return newKey().also { key = it }
    }
}
private fun newKey() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
fun main() {
    val scope=M.Scope(UUID(1,2),UUID(3,4)); val sid=UUID(5,6)
    val columns=S.projectionColumns()
    fun row(t:String,vararg f:Pair<String,Any?>)=S.Row(columns.getValue(t).associateWith{"original"}+f)
    val source=S.Snapshot(columns.keys.associateWith{t->when(t){
        "shifts"->listOf(row(t,"id" to "sh","is_default_unassigned" to 1L))
        "statuses"->listOf(row(t,"id" to "st","is_system" to 1L,"is_smart_pending" to 0L,"is_archived" to 0L,"sort_order" to -5L,"color_hex" to "#123456","text_color_hex" to "#123456"))
        "employees"->listOf(row(t,"id" to "0007","shift_id" to "sh","employee_code" to "00007","joined_date" to "2024-01-01","is_active" to 1L,"removed_date" to null,"imported_unknown_shift_name" to "قديم","version" to 9L))
        "employee_code_registry"->listOf(row(t,"employee_code" to "00007","employee_id" to "0007","registered_at" to "2024-01-01 03:00:00+03:00"))
        "employee_membership_periods"->listOf(row(t,"employee_id" to "0007","start_date" to "2024-01-01","end_date" to null))
        "users"->listOf(row(t,"id" to "local-user","username" to "Example","full_name" to "اسم رباعي","role" to "super_admin","linked_employee_id" to null,"is_active" to 1L,"is_protected_root" to 1L))
        "system_meta"->listOf(row(t,"meta_key" to "dataset_kind","meta_value" to "DEMO_LOCAL_ONLY"),row(t,"meta_key" to "last_rollover_date","meta_value" to "2026-11-29"),row(t,"meta_key" to "audit_deleted_sha256:"+"a".repeat(64),"meta_value" to "2"))
        else->emptyList()
    }})
    val bindings = listOf(F.AccountBinding("local-user", UUID(7,8), "super_admin", true, null, null))
    fun plan(s: M.Scope = scope, id: UUID = sid) = C.reviewPlan(G.approve(s,source){},source,id,bindings,
        emptyMap(),emptySet(),LocalDate.parse("2026-11-30")){}
    val p = plan()
    fun reject(action: () -> Unit) { check(runCatching(action).exceptionOrNull() is Store.Rejected) }
    var n = 0
    fun test(name: String, action: (File, Keys) -> Unit) {
        val root = Files.createTempDirectory("migration-key-test-").toFile().canonicalFile
        try { action(root, Keys()); n++; println("PASS: $name") } finally { root.deleteRecursively() }
    }
    fun folder(root: File) = root.resolve(K.DIRECTORY)
    fun file(root: File) = folder(root).resolve("migration-approval.v1")
    test("first explicit provision and reopen; no replacement") { root, keys ->
        val a = K.forTest(root, keys); a.initializePlan(scope,p){}
        val before = file(root).readBytes()
        K.forTest(root,keys).requireApprovedPlan(scope,plan()){}
        reject { a.initializePlan(scope,p){} }; reject { a.requireApprovedPlan(scope,plan(id=UUID(9,10))){} }
        check(keys.creates == 1 && before.contentEquals(file(root).readBytes()))
    }
    test("scope mismatch rejected before provisioning and on verification") { root, keys ->
        val a = K.forTest(root,keys); val other = scope.copy(organization=UUID(9,10))
        reject { a.initializePlan(other,p){} }; check(root.listFiles()!!.isEmpty() && keys.creates==0)
        a.initializePlan(scope,p){}
        reject { a.requireApprovedPlan(other,p){} }; reject { a.requireApprovedPlan(other,plan(other)){} }
        reject { a.initializePlan(other,plan(other)){} }; check(keys.creates==1)
    }
    test("verify missing state has no side effects; lost file or folder cannot be recreated") { root, keys ->
        val a = K.forTest(root,keys)
        reject { a.requireApprovedPlan(scope,p){} }; check(root.listFiles()!!.isEmpty() && keys.creates==0)
        a.initializePlan(scope,p){}; check(file(root).delete())
        reject { a.requireApprovedPlan(scope,p){} }; reject { a.initializePlan(scope,p){} }
        check(folder(root).delete()); reject { a.initializePlan(scope,p){} }
        check(keys.creates==1 && !folder(root).exists())
    }
    test("missing or wrong key never replaced") { root, keys ->
        val a = K.forTest(root,keys); a.initializePlan(scope,p){}
        val before=file(root).readBytes(); keys.key=null
        reject { a.requireApprovedPlan(scope,p){} }; reject { a.initializePlan(scope,p){} }
        keys.key=newKey(); reject { a.requireApprovedPlan(scope,p){} }
        check(keys.creates==1 && before.contentEquals(file(root).readBytes()))
    }
    test("failed provisioning consumes slot") { root, keys ->
        val a = K.forTest(root,keys); keys.fail=true
        reject { a.initializePlan(scope,p){} }; check(folder(root).isDirectory && keys.creates==1)
        keys.fail=false; reject { a.initializePlan(scope,p){} }; reject { a.requireApprovedPlan(scope,p){} }; check(keys.creates==1)
    }
    test("cancellation before versus after provisioning boundary") { root, keys ->
        val a=K.forTest(root,keys)
        reject { a.initializePlan(scope,p){error("cancel")} }; check(!folder(root).exists())
        var calls=0; reject { a.initializePlan(scope,p){if(++calls==2)error("cancel")} }
        check(folder(root).isDirectory && keys.creates==0); reject { a.initializePlan(scope,p){} }
    }
    test("symlink slot and root rejected without creating key") { root, keys ->
        val other=root.resolve("other").apply{mkdir()}
        Files.createSymbolicLink(folder(root).toPath(),other.toPath())
        val a=K.forTest(root,keys)
        reject { a.initializePlan(scope,p){} }; reject { a.requireApprovedPlan(scope,p){} }
        val link=root.resolve("root-link"); Files.createSymbolicLink(link.toPath(),other.toPath())
        reject { K.forTest(link,keys).initializePlan(scope,p){} }
        check(keys.creates==0 && other.listFiles()!!.isEmpty())
        Files.delete(link.toPath()); Files.delete(folder(root).toPath())
    }
    test("trusted Context parent alias resolves but root symlink and arbitrary alias reject") { root, _ ->
        val parent = root.resolve("real-parent").apply { mkdir() }
        val dir = parent.resolve("no_backup").apply { mkdir() }
        val alias = root.resolve("parent-alias")
        Files.createSymbolicLink(alias.toPath(), parent.toPath())
        val throughAlias = alias.resolve("no_backup")
        check(K.resolveRoot(throughAlias, true) == dir.toPath())
        check(runCatching { K.resolveRoot(throughAlias, false) }.isFailure)
        val leaf = root.resolve("leaf-alias")
        Files.createSymbolicLink(leaf.toPath(), dir.toPath())
        check(runCatching { K.resolveRoot(leaf, true) }.isFailure)
        Files.delete(leaf.toPath()); Files.delete(alias.toPath())
    }
    test("provider failure is classified without leaking exception messages") { root, keys ->
        keys.fail = true
        val failure = runCatching { K.forTest(root, keys).initializePlan(scope,p){} }.exceptionOrNull()
        check(failure is Store.Rejected && failure.stage == Store.Failure.KEY_PROVIDER)
        check(failure.message == "Migration approval store rejected" && failure.cause == null)
        check(folder(root).isDirectory && keys.creates == 1)
    }
    test("concurrent provisioners create exactly one key and approval") { root, keys ->
        val start=CountDownLatch(1); val success=AtomicInteger(); val refused=AtomicInteger()
        val threads=List(8){Thread { start.await(); try { K.forTest(root,keys).initializePlan(scope,p){}; success.incrementAndGet() }
            catch (_: Store.Rejected) { refused.incrementAndGet() } }}
        threads.forEach{it.start()};start.countDown();threads.forEach{it.join()}
        check(success.get()==1 && refused.get()==7 && keys.creates==1); K.forTest(root,keys).requireApprovedPlan(scope,p){}
    }
    val issuer = KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair()
    val publicKey = issuer.public as RSAPublicKey
    fun challenge(candidate: C.Plan = p) = R.challenge(publicKey, scope, candidate) {}
    fun sign(c: R.Challenge, state: R.State): ByteArray = Signature.getInstance("SHA256withRSA").run {
        initSign(issuer.private); update(c.requestBytes()); update(state.wire); sign()
    }
    fun decision(a: K, state: R.State, candidate: C.Plan = p): R.Decision {
        val c = challenge(candidate); return c.assess(state, sign(c,state),a){}
    }
    fun rejectReference(action: () -> Unit) { check(runCatching(action).exceptionOrNull() is R.Rejected) }
    test("independent reserved state does not provision an empty slot") { root, keys ->
        val a=K.forTest(root,keys)
        check(decision(a,R.State.RESERVED)==R.Decision.INITIAL_REVIEW_REQUIRED)
        check(root.listFiles()!!.isEmpty() && keys.creates==0)
    }
    test("full local loss cannot be treated as new when authority says approved") { root, keys ->
        val a=K.forTest(root,keys); a.initializePlan(scope,p){}
        check(decision(a,R.State.APPROVED)==R.Decision.MATCH_CONFIRMED)
        check(folder(root).deleteRecursively()); keys.key=null
        check(decision(a,R.State.APPROVED)==R.Decision.RECOVERY_REQUIRED)
        check(root.listFiles()!!.isEmpty() && keys.creates==1)
    }
    test("partial state and mismatched plan are never initial review") { root,keys ->
        val a=K.forTest(root,keys); a.initializePlan(scope,p){}
        val before=file(root).readBytes()
        check(decision(a,R.State.RESERVED)==R.Decision.RECOVERY_REQUIRED)
        check(decision(a,R.State.APPROVED,plan(id=UUID(9,10)))==R.Decision.RECOVERY_REQUIRED)
        check(before.contentEquals(file(root).readBytes()))
        keys.key=null
        check(decision(a,R.State.RESERVED)==R.Decision.RECOVERY_REQUIRED)
        check(decision(a,R.State.APPROVED)==R.Decision.RECOVERY_REQUIRED)
        check(keys.creates==1 && before.contentEquals(file(root).readBytes()))
    }
    test("revoked or conflicting authority state always blocks") { root,keys ->
        val a=K.forTest(root,keys); a.initializePlan(scope,p){}
        for (state in listOf(R.State.REVOKED,R.State.CONFLICT)) check(decision(a,state)==R.Decision.BLOCKED)
        check(keys.creates==1)
    }
    test("reference binds nonce, plan, state, and is consumed after failure") { root,keys ->
        val a=K.forTest(root,keys); val c=challenge(); val sig=sign(c,R.State.RESERVED)
        val second=challenge(); check(!c.requestBytes().contentEquals(second.requestBytes()))
        rejectReference { second.assess(R.State.RESERVED,sig,a){} }
        rejectReference { second.assess(R.State.RESERVED,sign(second,R.State.RESERVED),a){} }
        rejectReference { c.assess(R.State.APPROVED,sig,a){} }
        rejectReference { c.assess(R.State.RESERVED,sig,a){} }
        val altered=challenge(plan(id=UUID(9,10)))
        rejectReference { altered.assess(R.State.RESERVED,sig,a){} }
        check(root.listFiles()!!.isEmpty())
    }
    test("wrong signer, weak key, wrong scope, modified signature rejected") { root,keys ->
        val a=K.forTest(root,keys); val other=KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair()
        val c=R.challenge(other.public as RSAPublicKey,scope,p){}
        rejectReference { c.assess(R.State.RESERVED,sign(c,R.State.RESERVED),a){} }
        val weak=KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        rejectReference { R.challenge(weak.public as RSAPublicKey,scope,p){} }
        rejectReference { R.challenge(publicKey,scope.copy(organization=UUID(9,10)),p){} }
        val d=challenge(); val sig=sign(d,R.State.RESERVED); sig[0]=(sig[0].toInt() xor 1).toByte()
        rejectReference { d.assess(R.State.RESERVED,sig,a){} }; check(keys.creates==0)
    }
    test("challenge bytes are copied and one concurrent consumer succeeds") { root,keys ->
        val a=K.forTest(root,keys); val c=challenge(); val sig=sign(c,R.State.RESERVED)
        c.requestBytes().fill(0)
        val start=CountDownLatch(1); val success=AtomicInteger(); val refused=AtomicInteger()
        val threads=List(8){Thread { start.await(); try {
            check(c.assess(R.State.RESERVED,sig,a){}==R.Decision.INITIAL_REVIEW_REQUIRED); success.incrementAndGet()
        } catch (_:R.Rejected){refused.incrementAndGet()} }}
        threads.forEach{it.start()}; start.countDown();threads.forEach{it.join()}
        check(success.get()==1 && refused.get()==7 && keys.creates==0)
    }
    test("cancelled reference check is consumed and does not provision") { root,keys ->
        val a=K.forTest(root,keys); val c=challenge(); val sig=sign(c,R.State.RESERVED)
        rejectReference { c.assess(R.State.RESERVED,sig,a){error("cancel")} }
        rejectReference { c.assess(R.State.RESERVED,sig,a){} }; check(keys.creates==0 && root.listFiles()!!.isEmpty())
    }
    val actor=bindings.single().authId;val ticket=UUID(11,12);val reason=ByteArray(32){17}
    fun recovery()=A.recoveryChallenge(publicKey,scope,p,actor,ticket,reason){}
    fun signed(request:ByteArray,payload:ByteArray)=Signature.getInstance("SHA256withRSA").run{initSign(issuer.private);update(request);update(payload);sign()}
    fun rejectAdmin(action:()->Unit){check(runCatching(action).exceptionOrNull() is A.Rejected)}
    test("signed recovery review is one-use and has no mutations"){root,keys->
        val a=K.forTest(root,keys);val c=recovery();val sig=signed(c.requestBytes(),byteArrayOf(1))
        check(c.assess(sig,a){}==A.Decision.RECOVERY_REVIEW_CONFIRMED);rejectAdmin{c.assess(sig,a){}}
        check(keys.creates==0 && root.listFiles()!!.isEmpty())
    }
    test("recovery rejects matching local approval and invalid actor, ticket, scope, nonce"){root,keys->
        val a=K.forTest(root,keys);a.initializePlan(scope,p){};val bytes=file(root).readBytes();val c=recovery()
        rejectAdmin{c.assess(signed(c.requestBytes(),byteArrayOf(1)),a){}}
        rejectAdmin{A.recoveryChallenge(publicKey,scope,p,UUID(2,3),ticket,reason){}}
        rejectAdmin{A.recoveryChallenge(publicKey,scope,p,actor,UUID(0,0),reason){}}
        rejectAdmin{A.recoveryChallenge(publicKey,scope,p,actor,ticket,ByteArray(31)){}}
        rejectAdmin{A.recoveryChallenge(publicKey,scope.copy(organization=UUID(9,9)),p,actor,ticket,reason){}}
        val d=recovery();rejectAdmin{d.assess(signed(c.requestBytes(),byteArrayOf(1)),a){}}
        check(bytes.contentEquals(file(root).readBytes()) && keys.creates==1)
    }
    test("recovery cancellation at every checkpoint including local inspection"){root,keys->
        val a=K.forTest(root,keys);var count=0;val c=recovery();c.assess(signed(c.requestBytes(),byteArrayOf(1)),a){count++}
        for(stop in 1..count){val d=recovery();var i=0;rejectAdmin{d.assess(signed(d.requestBytes(),byteArrayOf(1)),a){if(++i==stop)error("cancel")}}}
        check(keys.creates==0)
    }
    val supId=UUID(13,14);val adminId=UUID(15,16)
    val multi=S.Snapshot(source.tables+("users" to (source.tables.getValue("users")+listOf(
        row("users","id" to "sup","username" to "Supervisor","full_name" to "مشرف","role" to "supervisor","linked_employee_id" to "0007","is_active" to 1L,"is_protected_root" to 0L),
        row("users","id" to "admin","username" to "Admin","full_name" to "مدير","role" to "admin","linked_employee_id" to null,"is_active" to 0L,"is_protected_root" to 0L)))))
    val multiBindings=bindings+listOf(F.AccountBinding("sup",supId,"supervisor",true,"0007",listOf("0007")),F.AccountBinding("admin",adminId,"admin",false,null,null))
    fun multiPlan(s:S.Snapshot=multi)=C.reviewPlan(G.approve(scope,s){},s,sid,multiBindings,emptyMap(),emptySet(),LocalDate.parse("2026-11-30")){}
    val mp=multiPlan();val emp=mp.source.review.identity.resolve(M.Kind.EMPLOYEE,"0007")
    val observed=listOf(A.AuthObservation(scope.organization,actor,"example@bingattban.com","super_admin",true,null,emptyList(),true,false),
        A.AuthObservation(scope.organization,supId,"supervisor@bingattban.com","supervisor",true,emp,listOf(emp),true,false),
        A.AuthObservation(scope.organization,adminId,"admin@bingattban.com","admin",false,null,emptyList(),true,false))
    fun auth()=A.authChallenge(publicKey,scope,mp){}
    fun authSign(c:A.AuthChallenge,rows:List<A.AuthObservation>)=signed(c.requestBytes(),A.inventoryDigest(rows){})
    test("signed exact Auth inventory is order independent and one-use"){_,_->
        val c=auth();val sig=authSign(c,observed);check(c.assess(observed.reversed(),sig){}==A.Decision.AUTH_INVENTORY_MATCHED);rejectAdmin{c.assess(observed,sig){}}
    }
    test("correctly signed mismatches in roles, scope, identity, membership and flags rejected"){_,_->
        val sup=observed[1];val variants=listOf(sup.copy(role="admin"),sup.copy(employeeScope=emptyList()),sup.copy(linkedEmployee=null),sup.copy(authId=UUID(99,99)),sup.copy(email="other@bingattban.com"),sup.copy(organization=UUID(99,98)),sup.copy(active=false),sup.copy(enrollmentVerified=false),sup.copy(anonymous=true))
        for(changed in variants){val rows=listOf(observed[0],changed,observed[2]);val c=auth();rejectAdmin{c.assess(rows,authSign(c,rows)){}}}
        val rows=observed.dropLast(1)+observed.last().copy(active=true);val c=auth();rejectAdmin{c.assess(rows,authSign(c,rows)){}}
    }
    test("missing, extra, duplicate membership and scope rejected"){_,_->
        for(rows in listOf(observed.dropLast(1),observed+observed[2].copy(authId=UUID(99,99),email="extra@bingattban.com"))){val c=auth();rejectAdmin{c.assess(rows,authSign(c,rows)){}}}
        for(rows in listOf(observed+observed[0],observed+observed[0].copy(authId=UUID(99,99)),listOf(observed[0],observed[1].copy(employeeScope=listOf(emp,emp)),observed[2]))){rejectAdmin{A.inventoryDigest(rows){}};val c=auth();rejectAdmin{c.assess(rows,ByteArray(384)){}}}
    }
    test("Auth signature binds nonce and cannot be substituted by recovery proof"){_,_->
        val c=auth();val d=auth();val sig=authSign(c,observed);rejectAdmin{d.assess(observed,sig){}};rejectAdmin{d.assess(observed,authSign(d,observed)){}}
        val r=recovery();rejectAdmin{c.assess(observed,signed(r.requestBytes(),byteArrayOf(1))){}}
    }
    test("Auth rejects unsupported and duplicate usernames"){_,_->
        fun modified(name:String)=S.Snapshot(multi.tables+("users" to multi.tables.getValue("users").map{if(it.fields["id"]=="sup") S.Row(it.fields+("username" to name)) else it}))
        for(name in listOf("bad@user","EXAMPLE")){val candidate=multiPlan(modified(name));rejectAdmin{A.authChallenge(publicKey,scope,candidate){}}}
    }
    test("Auth cancellation at every checkpoint and redacted diagnostics"){_,_->
        val c=auth();var count=0;c.assess(observed,authSign(c,observed)){count++}
        for(stop in 1..count){val d=auth();var i=0;rejectAdmin{d.assess(observed,authSign(d,observed)){if(++i==stop)error("cancel")}};rejectAdmin{d.assess(observed,authSign(d,observed)){}}}
        check("example@" !in observed.toString() && "Example" !in mp.accounts.toString())
    }
    test("current trust rejects previously signed state and recovery after revocation"){root,keys->
        val pin=java.security.MessageDigest.getInstance("SHA-256").digest(publicKey.encoded)
        var active=true
        val trust=com.altamam.app.data.local.MigrationReferenceTrust(pin){s,f->s==scope && f.contentEquals(pin) && active}
        val a=K.forTest(root,keys)
        val c=R.challenge(publicKey,scope,p,trust){}; val sig=sign(c,R.State.RESERVED)
        val r=A.recoveryChallenge(publicKey,scope,p,actor,ticket,reason,trust){}; val rs=signed(r.requestBytes(),byteArrayOf(1))
        active=false
        rejectReference{c.assess(R.State.RESERVED,sig,a){}}
        rejectAdmin{r.assess(rs,a){}}
        active=true
        rejectReference{c.assess(R.State.RESERVED,sig,a){}}
        rejectAdmin{r.assess(rs,a){}}
        check(keys.creates==0)
    }
    test("current trust checks key pin, scope, outage and final Auth decision"){_,_->
        val pin=java.security.MessageDigest.getInstance("SHA-256").digest(publicKey.encoded)
        val wrong=com.altamam.app.data.local.MigrationReferenceTrust(ByteArray(32)){_,_->true}
        rejectAdmin{A.authChallenge(publicKey,scope,mp,wrong){}}
        var checks=0
        val trust=com.altamam.app.data.local.MigrationReferenceTrust(pin){s,f->
            check(s==scope && f.contentEquals(pin)); ++checks<3
        }
        val c=A.authChallenge(publicKey,scope,mp,trust){}
        rejectAdmin{c.assess(observed,authSign(c,observed)){}}
        check(checks==3)
        val unavailable=com.altamam.app.data.local.MigrationReferenceTrust(pin){_,_->error("offline")}
        rejectAdmin{A.authChallenge(publicKey,scope,mp,unavailable){}}
        val good=com.altamam.app.data.local.MigrationReferenceTrust(pin){_,_->true}
        val d=A.authChallenge(publicKey,scope,mp,good){}
        check(d.assess(observed,authSign(d,observed)){}==A.Decision.AUTH_INVENTORY_MATCHED)
    }
    println("$n migration approval key store groups passed")
}
