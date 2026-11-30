import com.altamam.app.data.local.MigrationFieldProjection as F
import com.altamam.app.data.local.MigrationIntegratedReview as G
import com.altamam.app.data.local.MigrationIdentityMap as M
import com.altamam.app.data.local.MigrationSourceSnapshot as S
import java.util.UUID
import com.altamam.app.data.local.MigrationAcceptanceReview as Q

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
    val approved=G.approve(scope,source){}
    fun preview(s:S.Snapshot=source,id:UUID=sid)=F.sourceEvidencePreview(approved,s,id){}
    fun replace(t:String,rows:List<S.Row>)=S.Snapshot(source.tables+(t to rows))
    fun change(t:String,k:String,v:Any?,index:Int=0)=replace(t,source.tables.getValue(t).mapIndexed{i,r->if(i==index) S.Row(r.fields+(k to v)) else r})
    fun reject(b:()->Unit){val e=runCatching(b).exceptionOrNull();check(e is F.Rejected)}
    fun rejectNew(s:S.Snapshot)=reject{F.sourceEvidencePreview(G.approve(scope,s){},s,sid){}}
    var n=0;fun test(name:String,b:()->Unit){b();n++;println("PASS: $name")}
    test("all unresolved fields have evidence and live gate remains closed") {
        check(F.unresolvedWithoutEvidence().isEmpty());check(F.coverage().sumOf{it.unresolvedFields.size}==50)
        val p=preview();check(p.projectedCount==7 && p.tables.size==5 && !p.readyForWrite)
        for((t,d) in mapOf("shifts" to "shifts","statuses" to "statuses","employees" to "employees","users" to "users","system_meta" to "meta")) {
            val out=p.tables.getValue("at_imported_source_$d")
            check(out.size==source.tables.getValue(t).size)
            for((a,b) in source.tables.getValue(t).zip(out)) {
                check(b.fields["organization_id"]==scope.organization.toString() && b.fields["source_snapshot_id"]==sid.toString())
                for((k,v) in a.fields) check(b.fields.getValue(if(k=="id") "source_id" else k)==v)
            }
        }
        check(!p.toString().contains("local-user"))
    }
    test("reject wrong storage types, flags, invalid metadata and references") {
        for((t,k,v) in listOf(Triple("shifts","is_default_unassigned",2L),Triple("statuses","sort_order","-5"),Triple("employees","version",0L),Triple("users","linked_employee_id","missing"),Triple("users","is_protected_root",2L),Triple("users","username","bad\u0000name"),Triple("system_meta","meta_key","secret_token"))) rejectNew(change(t,k,v))
        rejectNew(change("system_meta","meta_value","02",2));rejectNew(replace("system_meta",source.tables.getValue("system_meta").let{it+it.first()}))
    }
    test("reject changed commitment or zero snapshot ID") {reject{preview(change("users","full_name","changed"))};reject{preview(id=UUID(0,0))}}
    test("empty source preserves all five target inventories") {
        val s=S.Snapshot(columns.keys.associateWith{emptyList()});val p=F.sourceEvidencePreview(G.approve(scope,s){},s,sid){};check(p.tables.size==5 && p.projectedCount==0 && !p.readyForWrite)
    }
    test("cancellation at every checkpoint") {var count=0;F.sourceEvidencePreview(approved,source,sid){count++};for(stop in 1..count){var i=0;reject{F.sourceEvidencePreview(approved,source,sid){if(++i==stop)error("private")}}};println("Cancellation checkpoints: $count")}
    test("complete 29-table offline review rejects incomplete bindings and reports only counts") {
        val b=listOf(F.AccountBinding("local-user",UUID(7,8),"super_admin",true,null,null))
        val counts=F.reviewAllProjections(approved,source,sid,b,emptyMap()){}
        val combined=com.altamam.app.data.local.MigrationCalendarPreview.reviewAllWithCalendar(approved,source,sid,b,emptyMap(),emptySet(),java.time.LocalDate.parse("2026-11-30")){}
        check(combined.size==30 && combined.getValue("at_months")==35 && combined.filterKeys{it!="at_months"}==counts)
        check(counts.size==29 && counts.getValue("at_imported_source_meta")==3 && counts.getValue("at_imported_audit_deletions")==1)
        check(counts.getValue("at_memberships")==1 && counts.getValue("at_imported_source_employees")==1 && counts.getValue("at_attendance")==0)
        reject{F.reviewAllProjections(approved,source,sid,emptyList(),emptyMap()){}}
        reject{F.reviewAllProjections(approved,change("users","full_name","changed"),sid,b,emptyMap()){}}
        reject{F.reviewAllProjections(approved,source,UUID(0,0),b,emptyMap()){}}
        var checks=0;F.reviewAllProjections(approved,source,sid,b,emptyMap()){checks++}
        for(stop in listOf(1,checks/2,checks)){var i=0;reject{F.reviewAllProjections(approved,source,sid,b,emptyMap()){if(++i==stop)error("cancel")}}}
    }
    test("explicit historical retention prevents replay and preserves undated notes and receipts") {
        val b=listOf(F.AccountBinding("local-user",UUID(7,8),"super_admin",true,null,null))
        fun note(id:String, date:String?, stopped:Long, rowid:Long)=row("reminder_notes",
            "id" to id,"title" to "عنوان","message" to "نص","author" to "قديم","created_at" to "2024-01-01 03:00:00",
            "reminder_date" to date,"reminder_time" to "00:00","repeat_count" to 1L,"interval_minutes" to 5L,
            "stopped" to stopped,"deleted" to 0L,"legacy_single" to 1L,"source_rowid" to rowid)
        val notes=listOf(note("legacy",null,1L,1L),note("active","2024-01-02",0L,2L),note("stopped","2024-01-02",1L,3L))
        val receipt=row("reminder_deliveries","note_id" to "active","user_id" to "deleted-account","shown_count" to 1L,"next_at" to 0L)
        val s=S.Snapshot(source.tables+mapOf("reminder_notes" to notes,"reminder_deliveries" to listOf(receipt)))
        val a=G.approve(scope,s){}; val archive=setOf("legacy","active"); val authors=mapOf("stopped" to "local-user")
        fun review(ids:Set<String> = archive, m:Map<String,String> = authors)=F.reviewAllProjections(a,s,sid,b,m,ids){}
        val counts=review();check(counts.size==29 && counts.getValue("at_reminder_notes")==1 && counts.getValue("at_imported_reminder_notes")==3 && counts.getValue("at_imported_reminder_deliveries")==1)
        check(F.accountGrantPreview(a,s,b,authors,archive){}.tables.getValue("at_reminder_notes").single().fields["stopped"]==true)
        reject{review(setOf("legacy"),authors+("active" to "local-user"))}
        reject{review(setOf("active"),authors+("legacy" to "local-user"))}
        reject{review(archive+"missing")};reject{review(m=authors+("active" to "local-user"))};reject{review(m=emptyMap())}
        check(review(archive+"stopped",emptyMap()).getValue("at_reminder_notes")==0)
        val bad=S.Snapshot(s.tables+("reminder_deliveries" to listOf(S.Row(receipt.fields+("shown_count" to 2L)))))
        reject{F.reviewAllProjections(G.approve(scope,bad){},bad,sid,b,authors,archive){}}
        val mutableArchive=archive.toMutableSet();val mutableAuthors=authors.toMutableMap()
        check(F.reviewAllProjections(a,s,sid,b,mutableAuthors,mutableArchive){mutableArchive.clear();mutableAuthors.clear()}==counts)
    }
    test("central review decisions bind to same source and write-once plan") {
        val C = com.altamam.app.data.local.MigrationCalendarPreview
        val day = java.time.LocalDate.parse("2026-11-30")
        val bindings = listOf(F.AccountBinding("local-user",UUID(7,8),"super_admin",true,null,null))
        fun note(id:String, stopped:Long, rowid:Long)=row("reminder_notes", "id" to id,"title" to "عنوان","message" to "نص",
            "author" to "قديم","created_at" to "2024-01-01 03:00:00","reminder_date" to "2024-01-02",
            "reminder_time" to "00:00","repeat_count" to 1L,"interval_minutes" to 5L,"stopped" to stopped,
            "deleted" to 0L,"legacy_single" to 1L,"source_rowid" to rowid)
        val receipt=row("reminder_deliveries","note_id" to "active","user_id" to "deleted-account","shown_count" to 1L,"next_at" to 0L)
        val extraStatuses=listOf("leave","permission","pending_confirm").map { code ->
            S.Row(source.tables.getValue("statuses").single().fields+mapOf("id" to code,"code_key" to code,"name" to code,"symbol" to code))
        }
        val s=S.Snapshot(source.tables+mapOf("statuses" to (source.tables.getValue("statuses")+extraStatuses),"reminder_notes" to listOf(note("active",0L,1L),note("stopped",1L,2L)),"reminder_deliveries" to listOf(receipt)))
        val a=G.approve(scope,s){}
        val archive=setOf("active"); val authors=mapOf("stopped" to "local-user")
        fun inspect(ids:Set<String> = archive)=Q.inspect(a,s,sid,ids){}
        val report=inspect()
        check(report.items.size==3 && !report.readyForWrite && report.conflictCount==0)
        check(report.gaps.getValue(com.altamam.app.data.local.MigrationOperationalParity.Gap.REMINDER_READ_TIMESTAMP)==1)
        check(report.items.map{it.action}.toSet()==setOf(Q.Action.REVIEW_HISTORY_ONLY,Q.Action.KEEP_STOPPED,Q.Action.PRESERVE_DELIVERY))
        check(!report.toString().contains("active") && report.items.none{it.toString().contains("deleted-account")})
        val decisions=report.items.map{Q.Decision(it.key,it.action,"a".repeat(64))}
        fun bind(ds:List<Q.Decision> = decisions, snap:S.Snapshot=s, checkpoint:()->Unit={})=report.bind(snap,bindings,authors,day,ds,checkpoint)
        fun denied(block:()->Unit){check(runCatching(block).exceptionOrNull() is Q.Rejected)}
        denied{inspect(emptySet())}; denied{inspect(archive+"missing")}
        denied{bind(decisions.dropLast(1))}; denied{bind(decisions.dropLast(1)+decisions.first())}
        denied{bind(decisions.dropLast(1)+decisions.last().copy(key=decisions.last().key.copy(first="unknown")))}
        denied{bind(decisions.dropLast(1)+decisions.last().copy(action=Q.Action.HOLD_CONFLICT))}
        for (bad in listOf("", "0".repeat(64), "A".repeat(64), "abc")) denied{bind(decisions.dropLast(1)+decisions.last().copy(reasonDigest=bad))}
        denied{bind(snap=S.Snapshot(s.tables+("reminder_deliveries" to emptyList())))}
        denied{bind(checkpoint={error("private")})}
        val docs = report.items.mapIndexed { i, item -> Q.Document(item.key, "Reviewed document $i".toByteArray()) }
        fun digest(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        val verifiedDecisions = decisions.zip(docs).map { (d, doc) -> d.copy(reasonDigest=digest(doc.bytes)) }
        fun documented(ds: List<Q.Decision> = verifiedDecisions, files: List<Q.Document> = docs, checkpoint: () -> Unit = {}) =
            report.bindDocuments(s,bindings,authors,day,ds,files,checkpoint)
        test("document verification rejects incomplete substituted oversized and cancelled input") {
            denied { documented(files=docs.dropLast(1)) }
            denied { documented(files=docs.dropLast(1)+docs.first()) }
            denied { documented(files=docs.dropLast(1)+Q.Document(docs.last().key, byteArrayOf(1))) }
            denied { documented(files=docs.dropLast(1)+Q.Document(docs.last().key, ByteArray(65537))) }
            denied { documented(files=docs.dropLast(1)+Q.Document(docs.last().key, ByteArray(0))) }
            denied { documented(ds=decisions) }
            denied { documented(checkpoint={error("cancel")}) }
            val mutable=docs.map{Q.Document(it.key,it.bytes.copyOf())}.toMutableList()
            val stable=documented(files=mutable,checkpoint={mutable.forEach{it.bytes.fill(0)};mutable.clear()})
            val storeType=com.altamam.app.data.local.MigrationApprovalStore.Companion
            check(storeType.planCommitment(stable.plan){}.contentEquals(storeType.planCommitment(documented(files=docs.reversed()).plan){}))
            check(!storeType.planCommitment(stable.plan){}.contentEquals(storeType.planCommitment(bind(verifiedDecisions)){}))
        }
        test("signed decision review binds root reference key and exact documented plan") {
            val A=com.altamam.app.data.local.MigrationAdministrativeReview
            val pairs=java.security.KeyPairGenerator.getInstance("RSA").apply{initialize(3072)}
            val issuer=pairs.generateKeyPair(); val other=pairs.generateKeyPair()
            val pub=issuer.public as java.security.interfaces.RSAPublicKey
            val otherPub=other.public as java.security.interfaces.RSAPublicKey
            val actor=UUID(7,8); val documentPlan=documented()
            fun challenge()=A.decisionChallenge(pub,scope,documentPlan,actor){}
            fun sign(request:ByteArray, signer:java.security.KeyPair=issuer)=java.security.Signature.getInstance("SHA256withRSA").run{
                initSign(signer.private);update(request);update(byteArrayOf(1));sign()
            }
            fun bad(block:()->Unit){check(runCatching(block).exceptionOrNull() is com.altamam.app.data.local.MigrationAdministrativeReview.Rejected)}
            bad{A.decisionChallenge(pub,scope,documentPlan,UUID(9,9)) {}}
            bad{A.decisionChallenge(pub,scope.copy(organization=UUID(9,9)),documentPlan,actor) {}}
            val c=challenge();val sig=sign(c.requestBytes());val approvedPlan=c.assess(sig){}
            val pin=java.security.MessageDigest.getInstance("SHA-256").digest(pub.encoded)
            fun rebuild(key:java.security.interfaces.RSAPublicKey=pub, fingerprint:ByteArray=pin,
                files:List<Q.Document> = docs, ds:List<Q.Decision> = verifiedDecisions,
                snapshot:S.Snapshot=s, date:java.time.LocalDate=day, checkpoint:()->Unit={}) =
                A.rebuildDecisionCommitment(key,fingerprint,scope,snapshot,sid,bindings,authors,archive,date,ds,files,actor,checkpoint)
            val expected=com.altamam.app.data.local.MigrationApprovalStore.planCommitment(approvedPlan){}
            check(rebuild().contentEquals(expected))
            check(rebuild(files=docs.reversed(),ds=verifiedDecisions.reversed()).contentEquals(expected))
            check(!rebuild(date=day.plusDays(1)).contentEquals(expected))
            bad{rebuild(key=otherPub)}; bad{rebuild(fingerprint=ByteArray(32))}
            bad{rebuild(files=docs.dropLast(1))}; bad{rebuild(ds=decisions)}
            bad{rebuild(checkpoint={error("cancel")})}
            bad{rebuild(snapshot=S.Snapshot(s.tables+("reminder_deliveries" to emptyList())))}
            bad{c.assess(sig){}};bad{challenge().assess(sig){}}
            val invalid=challenge();bad{invalid.assess(sign(invalid.requestBytes(),other)){}};bad{invalid.assess(sign(invalid.requestBytes())){}}
            val cancelled=challenge();bad{cancelled.assess(sign(cancelled.requestBytes())){error("cancel")}}
            val repeated=challenge();val next=repeated.assess(sign(repeated.requestBytes())){}
            val trustPin=java.security.MessageDigest.getInstance("SHA-256").digest(pub.encoded)
            var trusted=true
            val guard=com.altamam.app.data.local.MigrationReferenceTrust(trustPin){s,f->s==scope && f.contentEquals(trustPin) && trusted}
            val guarded=A.decisionChallenge(pub,scope,documentPlan,actor,guard){}
            val guardedSig=sign(guarded.requestBytes());trusted=false
            bad{guarded.assess(guardedSig){}};trusted=true;bad{guarded.assess(guardedSig){}}
            val substituted=A.decisionChallenge(otherPub,scope,documentPlan,actor){}
            val wrongKey=substituted.assess(sign(substituted.requestBytes(),other)){}
            val dir=java.nio.file.Files.createTempDirectory("decision-proof-").toFile().canonicalFile
            try {
                val store=com.altamam.app.data.local.MigrationApprovalStore(dir,javax.crypto.KeyGenerator.getInstance("AES").apply{init(256)}.generateKey())
                store.initializePlan(approvedPlan){};store.requireApprovedPlan(next){}
                check(runCatching{store.requireApprovedPlan(wrongKey){}}.isFailure)
                check(runCatching{store.requireApprovedPlan(documentPlan.plan){}}.isFailure)
            } finally {dir.deleteRecursively()}
        }
        val plan=bind(); val plain=C.reviewPlan(a,s,sid,bindings,authors,archive,day){}
        val key=javax.crypto.KeyGenerator.getInstance("AES").apply{init(256)}.generateKey()
        val dir=java.nio.file.Files.createTempDirectory("review-plan-").toFile().canonicalFile
        try {
            val store=com.altamam.app.data.local.MigrationApprovalStore(dir,key)
            store.initializePlan(plan){};store.requireApprovedPlan(bind(decisions.reversed())){}
            val mutable=decisions.toMutableList();store.requireApprovedPlan(bind(mutable,checkpoint={mutable.clear()})){}
            check(runCatching{store.requireApprovedPlan(plain){}}.isFailure)
            check(runCatching{store.requireApprovedPlan(bind(decisions.dropLast(1)+decisions.last().copy(reasonDigest="b".repeat(64)))){}}.isFailure)
            check(runCatching{store.initializePlan(plain){}}.isFailure)
        } finally {dir.deleteRecursively()}
    }
    test("durable plan binds snapshot, Auth mapping, calendar day and explicit note choices") {
        val C = com.altamam.app.data.local.MigrationCalendarPreview
        val b = F.AccountBinding("local-user", UUID(7,8), "super_admin", true, null, null)
        val note = row("reminder_notes", "id" to "n", "title" to "عنوان", "message" to "نص",
            "author" to "قديم", "created_at" to "2024-01-01 03:00:00", "reminder_date" to "2024-01-02",
            "reminder_time" to "00:00", "repeat_count" to 1L, "interval_minutes" to 5L,
            "stopped" to 1L, "deleted" to 0L, "legacy_single" to 1L, "source_rowid" to 1L)
        val s = S.Snapshot(source.tables + ("reminder_notes" to listOf(note)))
        val a = G.approve(scope,s){}
        val today = java.time.LocalDate.parse("2026-11-30")
        fun plan(id:UUID=sid, bindings:List<F.AccountBinding> = listOf(b), day:java.time.LocalDate=today,
                 authors:Map<String,String> = mapOf("n" to "local-user"), archive:Set<String> = emptySet(),
                 checkpoint:()->Unit = {}) = C.reviewPlan(a,s,id,bindings,authors,archive,day,checkpoint)
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val dir = java.nio.file.Files.createTempDirectory("plan-test-").toFile().canonicalFile
        val store = com.altamam.app.data.local.MigrationApprovalStore(dir,key)
        fun denied(action:()->Unit) { check(runCatching(action).exceptionOrNull() is com.altamam.app.data.local.MigrationApprovalStore.Rejected) }
        try {
            val approvedPlan=plan();store.initializePlan(approvedPlan){};store.requireApprovedPlan(plan()){}
            denied{store.requireApproved(a){}}
            denied{store.initialize(a){}};denied{store.initializePlan(plan()){}}
            denied{store.requireApprovedPlan(plan(id=UUID(9,10))) {}}
            denied{store.requireApprovedPlan(plan(bindings=listOf(b.copy(authId=UUID(10,11))))) {}}
            denied{store.requireApprovedPlan(plan(day=today.plusDays(1))) {}}
            denied{store.requireApprovedPlan(plan(authors=emptyMap(),archive=setOf("n"))) {}}
            val mutable=listOf(b).toMutableList();val authors=mutableMapOf("n" to "local-user")
            store.requireApprovedPlan(plan(bindings=mutable,authors=authors,checkpoint={mutable.clear();authors.clear()})){}
            check(!approvedPlan.toString().contains("local-user"))
            val file=dir.resolve("migration-approval.v1");check(file.length()==65L);check(file.delete())
            store.initialize(a){};denied{store.requireApprovedPlan(plan()){}};denied{store.initializePlan(plan()){}}
        } finally {dir.deleteRecursively()}
    }
    test("same-count scope and author substitutions reject; input order is immaterial") {
        val C=com.altamam.app.data.local.MigrationCalendarPreview
        val old=source.tables.getValue("employees").single()
        val other=S.Row(old.fields+mapOf("id" to "0008","employee_code" to "00008"))
        val member=S.Row(source.tables.getValue("employee_membership_periods").single().fields+("employee_id" to "0008"))
        val registry=S.Row(source.tables.getValue("employee_code_registry").single().fields+mapOf("employee_id" to "0008","employee_code" to "00008"))
        val supervisor=S.Row(source.tables.getValue("users").single().fields+mapOf("id" to "supervisor","username" to "Other","role" to "supervisor","linked_employee_id" to "0007","is_protected_root" to 0L))
        fun note(id:String, rowid:Long)=row("reminder_notes","id" to id,"title" to "عنوان","message" to "نص","author" to "قديم","created_at" to "2024-01-01 03:00:00","reminder_date" to "2024-01-02","reminder_time" to "00:00","repeat_count" to 1L,"interval_minutes" to 5L,"stopped" to 1L,"deleted" to 0L,"legacy_single" to 1L,"source_rowid" to rowid)
        val s=S.Snapshot(source.tables+mapOf("employees" to listOf(old,other),"employee_membership_periods" to source.tables.getValue("employee_membership_periods")+member,"employee_code_registry" to source.tables.getValue("employee_code_registry")+registry,"users" to source.tables.getValue("users")+supervisor,"reminder_notes" to listOf(note("n1",1),note("n2",2))))
        val a=G.approve(scope,s){}
        val root=F.AccountBinding("local-user",UUID(7,8),"super_admin",true,null,null)
        val sup=F.AccountBinding("supervisor",UUID(9,10),"supervisor",true,"0007",listOf("0007"))
        val authors=linkedMapOf("n1" to "local-user","n2" to "supervisor")
        val day=java.time.LocalDate.parse("2026-11-30")
        fun plan(b:List<F.AccountBinding>,m:Map<String,String> = authors)=C.reviewPlan(a,s,sid,b,m,emptySet(),day){}
        val dir=java.nio.file.Files.createTempDirectory("scope-plan-test-").toFile().canonicalFile
        val store=com.altamam.app.data.local.MigrationApprovalStore(dir,javax.crypto.KeyGenerator.getInstance("AES").apply{init(256)}.generateKey())
        try {
            store.initializePlan(plan(listOf(root,sup))){}
            store.requireApprovedPlan(plan(listOf(sup,root),linkedMapOf("n2" to "supervisor","n1" to "local-user"))){}
            for(p in listOf(plan(listOf(root,sup.copy(scope=listOf("0008")))),plan(listOf(root,sup),mapOf("n1" to "supervisor","n2" to "local-user")),plan(listOf(root.copy(scope=emptyList()),sup)))) {
                check(runCatching{store.requireApprovedPlan(p){}}.exceptionOrNull() is com.altamam.app.data.local.MigrationApprovalStore.Rejected)
            }
        }finally{dir.deleteRecursively()}
    }
    println("$n migration source evidence groups passed")
}
