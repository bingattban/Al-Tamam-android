package com.altamam.app.data.local

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.time.LocalDate
import java.util.UUID

/** Host-only worker; never included in APK. Input is from the authority's trusted
 * repository, not from a client request. No network or destination writes. */
internal object MigrationReviewWorker {
    private const val MAX_INPUT = 96 * 1024 * 1024
    private class Reader(val input: DataInputStream) {
        fun count(max: Int = 250_000): Int = input.readInt().also { check(it in 0..max) }
        fun bytes(max: Int): ByteArray = ByteArray(count(max)).also { input.readFully(it) }
        fun text(): String = bytes(4 * 1024 * 1024).let { b ->
            b.toString(Charsets.UTF_8).also { check(it.toByteArray(Charsets.UTF_8).contentEquals(b) && '\u0000' !in it) }
        }
        fun bool(): Boolean = when(input.readUnsignedByte()) { 0 -> false; 1 -> true; else -> error("invalid flag") }
        fun nullable(): String? = if (bool()) text() else null
        fun uuid() = UUID(input.readLong(), input.readLong())
        fun key() = MigrationAcceptanceReview.Key(MigrationAcceptanceReview.Kind.valueOf(text()), text(), nullable())
        fun strings(): List<String> = List(count()) { text() }
    }
    fun rebuild(raw: ByteArray, rehearsal: Boolean = false): ByteArray {
        check(raw.size in 1..MAX_INPUT)
        val r = Reader(DataInputStream(ByteArrayInputStream(raw)))
        check(r.input.readInt() == 0x41545231) // ATR1
        val scope = MigrationIdentityMap.Scope(r.uuid(),r.uuid())
        val actor = r.uuid(); val snapshotId = r.uuid(); val day = LocalDate.parse(r.text())
        val key = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(r.bytes(4096))) as RSAPublicKey
        val pin = r.bytes(32); check(pin.size == 32)
        val columns = MigrationSourceSnapshot.projectionColumns()
        var rows = 0L
        val tables = columns.mapValues { (_, fields) ->
            val count = r.count(); rows += count; check(rows <= 250_000)
            List(count) { MigrationSourceSnapshot.Row(fields.associateWith {
                when(r.input.readUnsignedByte()) { 0 -> null; 1 -> r.input.readLong(); 2 -> r.text(); else -> error("invalid cell") }
            }) }
        }
        val bindings = List(r.count()) {
            MigrationFieldProjection.AccountBinding(r.text(),r.uuid(),r.text(),r.bool(),r.nullable(),if(r.bool()) r.strings() else null)
        }
        val authors = linkedMapOf<String,String>(); repeat(r.count()) { check(authors.put(r.text(),r.text()) == null) }
        val archive = r.strings().let { check(it.size == it.toSet().size); it.toSet() }
        val decisions = List(r.count()) { MigrationAcceptanceReview.Decision(r.key(),MigrationAcceptanceReview.Action.valueOf(r.text()),r.text()) }
        val documents = mutableListOf<MigrationAcceptanceReview.Document>()
        try {
            var total = 0L
            repeat(r.count()) {
                val k = r.key(); val bytes = r.bytes(65536); total += bytes.size
                if(total > 16L*1024*1024) { bytes.fill(0); error("document budget") }
                documents += MigrationAcceptanceReview.Document(k,bytes)
            }
            check(r.input.read() == -1)
            val snapshot = MigrationSourceSnapshot.Snapshot(tables)
            val commitment = MigrationAdministrativeReview.rebuildDecisionCommitment(key,pin,scope,
                snapshot,snapshotId,bindings,authors,archive,day,decisions,documents,actor){}
            if (!rehearsal) return commitment
            return MigrationRehearsalExport.export(scope, snapshot, snapshotId, bindings, authors, archive, day, commitment)
        } finally { documents.forEach { it.bytes.fill(0) } }
    }
    @JvmStatic fun main(args: Array<String>) {
        var raw: ByteArray? = null
        try {
            check(args.isEmpty() || args.contentEquals(arrayOf("--rehearsal-plan")))
            raw = System.`in`.readNBytes(MAX_INPUT+1)
            val result = rebuild(raw, args.isNotEmpty())
            DataOutputStream(System.out).apply { write(result); flush() }
        } catch (_: Exception) { System.err.println("Migration review rejected"); kotlin.system.exitProcess(2) }
        finally { raw?.fill(0) }
    }
}
