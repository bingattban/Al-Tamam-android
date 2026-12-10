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

private class ReceiptRecoveryKeys : K.KeyBackend {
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
    val day=LocalDate.parse("2026-12-10")
    fun id(n:Long)=UUID(0,n)
    val key=P.Key(id(1),id(2),day)
    val account=Q.AccountScope(key.organizationId,id(3))
    val sid=id(4)
    val status=id(5)
    val yes=P.Evidence.CONFIRMED
    val digest=P.statusDigest(status).digest
    val operation=P.operationId(key,"0",digest)
    val ctx=P.WriteContext(key,operation,day,yes,yes,yes,yes,yes,account.actorId)
    val read=Q.ReadContext(key,operation,account.actorId,yes,yes)
    fun body(a:W.ReceiptAttempt, suffix:String=",\"result\":\"committed\",\"revision\":\"1\""):ByteArray =
        (W.receiptRequest(a).toString(Charsets.US_ASCII).dropLast(1)+suffix+"}").toByteArray(Charsets.US_ASCII)
    fun channel(a:W.ReceiptAttempt, bytes:ByteArray, session:UUID=a.sessionId,
        scope:Q.AccountScope=account, evidence:P.Evidence=yes) =
        W.VerifiedChannel(session,scope,yes,evidence,a.lookup.nonce,MessageDigest.getInstance("SHA-256").digest(bytes))
    val root=Files.createTempDirectory("receipt-wire-").toFile()
    try {
        M.forTest(root,ReceiptRecoveryKeys()).use { m ->
            val s=m.open(account,sid,yes,true,true,0)
            check(s.reserveOrdinaryReview(key,0,status,ctx,day))
            val entry=s.recoveryRequests().single().entryId
            check(s.beginReceiptLookup(key,entry,Q.ReadContext(key,operation,id(9),yes,yes))==null)
            fun begin()=checkNotNull(s.beginReceiptLookup(key,entry,read))
            fun stillReview() {
                check(s.snapshot(key)?.state==Q.State.REVIEW)
                check(s.recoveryRequests().single().action==Q.RecoveryAction.LOOKUP_RECEIPT)
            }
            val alterations=listOf<(ByteArray)->ByteArray>(
                {it.toString(Charsets.US_ASCII).replace("attendance-receipt-v1","attendance-fence-v1").toByteArray()},
                {it.toString(Charsets.US_ASCII).replace("\"lookup\"","\"fence\"").toByteArray()},
                {it.toString(Charsets.US_ASCII).replace("\"revision\":\"1\"","\"revision\":\"2\"").toByteArray()},
                {it.toString(Charsets.US_ASCII).replace(digest,"f".repeat(64)).toByteArray()},
                {it.toString(Charsets.US_ASCII).replace(operation,"f".repeat(64)).toByteArray()},
                {it.toString(Charsets.US_ASCII).replace(account.actorId.toString(),id(99).toString()).toByteArray()},
                {it.toString(Charsets.US_ASCII).dropLast(1).plus(",\"result\":\"committed\"}").toByteArray()},
                {it.toString(Charsets.US_ASCII).replace("\"committed\"","\"missing\"").toByteArray()},
                {ByteArray(4097){65}}
            )
            for(change in alterations) {
                val a=begin(); val bytes=change(body(a))
                check(!s.reconcileReceiptReply(a,read,channel(a,bytes),200,"application/json",bytes))
                stillReview()
                val good=body(a)
                check(!s.reconcileReceiptReply(a,read,channel(a,good),200,"application/json",good))
            }
            for(mode in listOf("no-channel","wrong-session","wrong-account","unknown-commit","wrong-digest","http","mime")) {
                val a=begin(); val bytes=body(a)
                val ch=when(mode) {
                    "no-channel" -> null
                    "wrong-session" -> channel(a,bytes,id(99))
                    "wrong-account" -> channel(a,bytes,scope=Q.AccountScope(account.organizationId,id(99)))
                    "unknown-commit" -> channel(a,bytes,evidence=P.Evidence.UNKNOWN)
                    "wrong-digest" -> channel(a,body(a,",\"result\":\"missing\""))
                    else -> channel(a,bytes)
                }
                check(!s.reconcileReceiptReply(a,read,ch,if(mode=="http") 403 else 200,
                    if(mode=="mime") "text/html" else "application/json",bytes))
                stillReview()
            }
            val obsolete=begin(); val current=begin()
            val oldBytes=body(obsolete)
            check(!s.reconcileReceiptReply(obsolete,read,channel(obsolete,oldBytes),200,"application/json",oldBytes))
            val next=m.open(account,id(6),yes,false,false,0)
            val bytes=body(current)
            check(!next.reconcileReceiptReply(current,read,channel(current,bytes),200,"application/json",bytes))
            check(next.snapshot(key)?.state==Q.State.REVIEW)
            val fresh=checkNotNull(next.beginReceiptLookup(key,entry,read))
            val response=body(fresh); val verified=channel(fresh,response)
            check(next.reconcileReceiptReply(fresh,read,verified,200,"application/json",response))
            check(!next.reconcileReceiptReply(fresh,read,verified,200,"application/json",response))
            check(next.recoveryRequests().single().action==Q.RecoveryAction.VERIFY_BASELINE)
            check(next.beginReceiptLookup(key,entry,read)==null)
            val reopened=m.open(account,id(7),yes,false,false,0)
            check(reopened.snapshot(key)?.state==Q.State.ACKNOWLEDGED)
            check(reopened.recoveryRequests().single().acknowledgedRevision=="1")
        }
    } finally {root.deleteRecursively()}
    println("PASS read-only receipt recovery wire and durable acknowledgement")
}
