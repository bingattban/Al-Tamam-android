package com.altamam.app.data.local

import com.altamam.app.security.CloudMigrationPreflight
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID

/** Offline identity plan, version 1. A reviewed source lineage and destination organization
 * must be pinned outside this module before the first import and reused on every retry.
 * Neither a new snapshot ID nor a device ID is a substitute for that lineage.
 * UUIDs identify records; they are not credentials or proof of authorization.
 */
internal object MigrationIdentityMap {
    private const val MAX_KEYS = 250_000
    private const val MAX_ID_BYTES = 4096
    private val NIL = UUID(0, 0)
    private val DOMAIN = "AlTamam/migration-identity/v1\u0000".toByteArray(StandardCharsets.US_ASCII)

    enum class Kind(val table: String, val tag: Int) {
        SHIFT("shifts", 1), STATUS("statuses", 2), EMPLOYEE("employees", 3),
        GRANT("leave_permission_grants", 4), NOTE("reminder_notes", 5)
    }

    data class Scope(val organization: UUID, val sourceLineage: UUID) {
        override fun toString() = "MigrationScope(redacted)"
    }
    data class Key(val kind: Kind, val localId: String) {
        override fun toString() = "MigrationKey(${kind.name},redacted)"
    }
    class Rejected : IllegalStateException("Migration identity plan rejected")

    class Plan private constructor(val scope: Scope, entries: Map<Key, UUID>) {
        val entries: Map<Key, UUID> = Collections.unmodifiableMap(LinkedHashMap(entries))
        fun resolve(kind: Kind, localId: String): UUID = entries[Key(kind, localId)] ?: throw Rejected()
        fun preflightMappings(): List<CloudMigrationPreflight.Mapping> = entries.mapNotNull { (key, id) ->
            val entity = when (key.kind) {
                Kind.SHIFT -> CloudMigrationPreflight.Entity.SHIFT
                Kind.STATUS -> CloudMigrationPreflight.Entity.STATUS
                Kind.EMPLOYEE -> CloudMigrationPreflight.Entity.EMPLOYEE
                Kind.GRANT -> CloudMigrationPreflight.Entity.GRANT
                Kind.NOTE -> null
            }
            entity?.let { CloudMigrationPreflight.Mapping(it, key.localId, id) }
        }
        override fun toString() = "MigrationIdentityPlan(count=${entries.size})"

        companion object {
            internal fun build(scope: Scope, snapshot: MigrationSourceSnapshot.Snapshot, checkpoint: () -> Unit): Plan {
                try {
                    checkpoint()
                    check(scope.organization != NIL && scope.sourceLineage != NIL)
                    val entries = linkedMapOf<Key, UUID>()
                    val generated = hashSetOf<UUID>()
                    val digest = MessageDigest.getInstance("SHA-256")
                    for (kind in Kind.values()) {
                        checkpoint()
                        for (row in snapshot.tables.getValue(kind.table)) {
                            checkpoint()
                            check(entries.size < MAX_KEYS)
                            val local = row.fields["id"] as? String ?: error("Invalid ID")
                            check(local.isNotBlank() && local.length <= MAX_ID_BYTES && '\u0000' !in local)
                            // REPORT on malformed UTF-16: no silent replacement or normalization.
                            val encoded = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(local))
                            check(encoded.remaining() in 1..MAX_ID_BYTES)
                            val bytes = ByteArray(encoded.remaining()).also { encoded.get(it) }
                            val key = Key(kind, local)
                            check(key !in entries)
                            digest.update(DOMAIN)
                            digest.update(ByteBuffer.allocate(32).putLong(scope.organization.mostSignificantBits)
                                .putLong(scope.organization.leastSignificantBits).putLong(scope.sourceLineage.mostSignificantBits)
                                .putLong(scope.sourceLineage.leastSignificantBits).array())
                            digest.update(kind.tag.toByte())
                            digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
                            val hash = digest.digest(bytes)
                            // Custom UUIDv8 layout: first 128 SHA-256 bits, version and variant bits set.
                            hash[6] = ((hash[6].toInt() and 0x0f) or 0x80).toByte()
                            hash[8] = ((hash[8].toInt() and 0x3f) or 0x80).toByte()
                            val buffer = ByteBuffer.wrap(hash)
                            val id = UUID(buffer.long, buffer.long)
                            check(generated.add(id))
                            entries[key] = id
                        }
                    }
                    checkpoint()
                    return Plan(scope, entries)
                } catch (_: Exception) {
                    throw Rejected()
                }
            }
        }
    }

    fun build(scope: Scope, snapshot: MigrationSourceSnapshot.Snapshot, checkpoint: () -> Unit): Plan =
        Plan.build(scope, snapshot, checkpoint)

    /** A retry must use the reviewed identity inventory, not just a matching count.
     * This checks identity only, not snapshot contents, destination rows or authorization.
     */
    fun requireSameInventory(reviewed: Plan, retry: Plan) {
        if (reviewed.scope != retry.scope || reviewed.entries != retry.entries) throw Rejected()
    }
}
