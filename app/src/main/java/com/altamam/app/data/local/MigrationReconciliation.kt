package com.altamam.app.data.local

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Collections

/** Offline content binding and reconciliation of V8 logical projections, NOT a database writer.
 * Destination readback must be independently obtained inside the future import transaction,
 * reverse-map cloud IDs and restore the exact source projections and order. Never echo input.
 * A match does not establish Auth, RLS, database commit or snapshot completeness by itself.
 */
internal object MigrationReconciliation {
    private const val MAX_ROWS = 250_000
    private const val MAX_BUDGET = 64L * 1024 * 1024
    private const val VERSION = "AlTamam/migration-content/v1"
    class Rejected : IllegalStateException("Migration reconciliation rejected")
    data class TableSeal(val count: Int, val sha256: String) {
        override fun toString() = "TableSeal(count=$count,redacted)"
    }
    class Review private constructor(val identity: MigrationIdentityMap.Plan, seals: Map<String, TableSeal>) {
        val tables: Map<String, TableSeal> = Collections.unmodifiableMap(LinkedHashMap(seals))
        override fun toString() = "MigrationReview(counts=${tables.mapValues { it.value.count }})"
        companion object {
            internal fun create(scope: MigrationIdentityMap.Scope, snapshot: MigrationSourceSnapshot.Snapshot,
                                checkpoint: () -> Unit): Review = guarded {
                val contract = MigrationSourceSnapshot.projectionColumns()
                check(snapshot.tables.keys == contract.keys)
                var total = 0
                var budget = 0L
                val seals = linkedMapOf<String, TableSeal>()
                for ((table, columns) in contract) {
                    checkpoint()
                    val rows = snapshot.tables.getValue(table)
                    check(rows.size <= MAX_ROWS - total)
                    total += rows.size
                    val d = MessageDigest.getInstance("SHA-256")
                    fun number(value: Int) { d.update(ByteBuffer.allocate(4).putInt(value).array()) }
                    fun text(value: String) {
                        // Reject malformed UTF-16, preserve exact text and distinguish null/empty/integer.
                        val bytes = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(value))
                        number(bytes.remaining()); d.update(bytes)
                    }
                    text(VERSION); text(scope.organization.toString()); text(scope.sourceLineage.toString())
                    text(table); number(columns.size); columns.forEach { text(it) }; number(rows.size)
                    for (row in rows) {
                        checkpoint()
                        check(row.fields.keys == columns.toSet())
                        budget += 128L + columns.size * 96L
                        check(budget <= MAX_BUDGET)
                        for (column in columns) {
                            when (val value = row.fields.getValue(column)) {
                                null -> d.update(0.toByte())
                                is Long -> { d.update(1.toByte()); d.update(ByteBuffer.allocate(8).putLong(value).array()) }
                                is String -> {
                                    budget += 4L * value.length
                                    check(budget <= MAX_BUDGET)
                                    d.update(2.toByte()); text(value)
                                }
                                else -> error("Unsupported value")
                            }
                        }
                    }
                    seals[table] = TableSeal(rows.size, d.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) })
                }
                val identity = MigrationIdentityMap.build(scope, snapshot, checkpoint)
                checkpoint()
                Review(identity, seals)
            }
        }
    }
    private inline fun <T> guarded(block: () -> T): T = try { block() } catch (_: Exception) { throw Rejected() }
    fun review(scope: MigrationIdentityMap.Scope, snapshot: MigrationSourceSnapshot.Snapshot,
               checkpoint: () -> Unit): Review = Review.create(scope, snapshot, checkpoint)

    /** Reject changed source contents even when the same IDs remain. The approved review
     * must come from a trusted, separately pinned source; do not replace it on retries. */
    fun requireSameSource(approved: Review, retry: Review) = guarded {
        MigrationIdentityMap.requireSameInventory(approved.identity, retry.identity)
        check(approved.tables == retry.tables)
    }

    /** Match all tables, counts, typed values and historical ordering. Readback is in the
     * V8 logical format, not raw PostgreSQL rows; adapters must not discard extra rows. */
    fun requireMatchingReadback(approved: Review, scope: MigrationIdentityMap.Scope,
                               readback: MigrationSourceSnapshot.Snapshot, checkpoint: () -> Unit) = guarded {
        requireSameSource(approved, review(scope, readback, checkpoint))
        checkpoint()
    }
}
