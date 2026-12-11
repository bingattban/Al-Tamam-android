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

private class AttestedReceiptKeys : K.KeyBackend {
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
    val sid=id(4);val status=id(5)
    val yes=P.Evidence.CONFIRMED
    val digest=P.statusDigest(status).digest
    val operation=P.operationId(key,"0",digest)
    val ctx=P.WriteContext(key,operation,day,yes,yes,yes,yes,yes,account.actorId)
    val read=Q.ReadContext(key,operation,account.actorId,yes,yes)
    val deployment="a".repeat(64)
    val pair=java.security.KeyPairGenerator.getInstance("RSA").apply{initialize(3072)}.generateKeyPair()
    val der=pair.public.encoded
    val pin=MessageDigest.getInstance("SHA-256").digest(der)
    val approval=W.ReceiptApproval(deployment,der,pin)
    val wrongDeployment=W.ReceiptApproval("b".repeat(64),der,pin)
    check(runCatching{W.ReceiptApproval(deployment,der,ByteArray(32))}.isFailure)
    check(runCatching{W.ReceiptApproval("bad",der,pin)}.isFailure)
    fun sign(body:ByteArray):ByteArray=java.security.Signature.getInstance("SHA256withRSA").run {
        initSign(pair.private)
        update(("altamam-receipt-attestation-v1\n"+deployment+"\n").toByteArray(Charsets.US_ASCII))
        update(body)
        sign()
    }
    fun body(a:W.ReceiptAttempt)=
        (W.receiptRequest(a).toString(Charsets.US_ASCII).dropLast(1)+
            ",\"result\":\"committed\",\"revision\":\"1\"}").toByteArray(Charsets.US_ASCII)
    val root=Files.createTempDirectory("receipt-attestation-").toFile()
    try {
        M.forTest(root,AttestedReceiptKeys()).use { m ->
            val s=m.open(account,sid,yes,true,true,0)
            check(s.reserveOrdinaryReview(key,0,status,ctx,day))
            val entry=s.recoveryRequests().single().entryId
            fun begin()=checkNotNull(s.beginReceiptLookup(key,entry,read))
            val first=begin();val bytes=body(first);val proof=sign(bytes)
            check(W.verifyReceiptAttestation(first,null,bytes,proof)==null)
            check(W.verifyReceiptAttestation(first,wrongDeployment,bytes,proof)==null)
            check(W.verifyReceiptAttestation(first,approval,bytes,proof.copyOf().apply{this[0]=(this[0].toInt() xor 1).toByte()})==null)
            check(W.verifyReceiptAttestation(first,approval,bytes,proof.copyOf(383))==null)
            check(W.verifyReceiptAttestation(first,approval,bytes+byteArrayOf(32),proof)==null)
            for(change in listOf<(String)->String>(
                {it.replace("\"revision\":\"1\"","\"revision\":\"2\"")},
                {it.replace("\"committed\"","\"missing\"")},
                {it.replace(account.actorId.toString(),id(99).toString())},
                {it.dropLast(1)+",\"result\":\"committed\"}"}
            )){
                val bad=change(bytes.toString(Charsets.US_ASCII)).toByteArray(Charsets.US_ASCII)
                check(W.verifyReceiptAttestation(first,approval,bad,sign(bad))==null)
            }
            val next=begin()
            check(W.verifyReceiptAttestation(next,approval,bytes,proof)==null)
            val stale=checkNotNull(W.verifyReceiptAttestation(first,approval,bytes,proof))
            check(!s.reconcileReceiptReply(first,read,stale,200,"application/json",bytes))
            check(s.snapshot(key)?.state==Q.State.REVIEW)
            val exact=body(next)
            val channel=checkNotNull(W.verifyReceiptAttestation(next,approval,exact,sign(exact)))
            check(s.reconcileReceiptReply(next,read,channel,200,"application/json",exact))
            check(!s.reconcileReceiptReply(next,read,channel,200,"application/json",exact))
            check(s.recoveryRequests().single().action==Q.RecoveryAction.VERIFY_BASELINE)
            val reopened=m.open(account,id(8),yes,false,false,0)
            check(reopened.snapshot(key)?.state==Q.State.ACKNOWLEDGED)
        }
    } finally {root.deleteRecursively()}
    println("PASS signed receipt proof, independent key and deployment pin, stale attempt rejection and durable acknowledgement")
}
