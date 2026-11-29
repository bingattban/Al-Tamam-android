package com.altamam.app.data.local

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.altamam.app.model.*
import com.altamam.app.security.SecurityUtils
import org.json.JSONArray
import org.json.JSONObject

/** Audit operations inside repository-owned authorized transactions. */
internal const val AUDIT_DELETION_PREFIX = "audit_deleted_sha256:"
// BINARY TEXT key ordering: semicolon immediately follows colon. Include malformed
// keys in the prefix range so validation still rejects them instead of ignoring them.
private const val AUDIT_DELETION_END = "audit_deleted_sha256;"
internal val AUDIT_EVENT_COLUMNS = listOf("action_name", "actor_user_id", "actor_name", "target_display",
    "created_at", "before_details", "after_details", "transaction_id")

internal fun readAuditLogs(db: SQLiteDatabase, searchQuery: String, limit: Int): List<AuditLogEntry> {
    val q = searchQuery.trim()
    val list = mutableListOf<AuditLogEntry>()
    val cursor = if (q.isEmpty()) {
        db.rawQuery("SELECT * FROM audit_logs ORDER BY id DESC LIMIT ?", arrayOf(limit.toString()))
    } else {
        val like = "%$q%"
        db.rawQuery(
            """
            SELECT * FROM audit_logs
            WHERE action_name LIKE ? OR actor_name LIKE ? OR target_display LIKE ? OR after_details LIKE ? OR transaction_id LIKE ?
                OR before_details LIKE ? OR created_at LIKE ? OR CAST(id AS TEXT) = ?
            ORDER BY id DESC LIMIT ?
            """.trimIndent(),
            arrayOf(like, like, like, like, like, like, like, q, limit.toString())
        )
    }
    cursor.use { c ->
        while (c.moveToNext()) {
            list.add(
                AuditLogEntry(
                    id = c.getLong(c.getColumnIndexOrThrow("id")),
                    actionName = c.getString(c.getColumnIndexOrThrow("action_name")),
                    actorUserId = c.getString(c.getColumnIndexOrThrow("actor_user_id")),
                    actorName = c.getString(c.getColumnIndexOrThrow("actor_name")),
                    targetDisplay = c.getString(c.getColumnIndexOrThrow("target_display")),
                    createdAt = c.getString(c.getColumnIndexOrThrow("created_at")),
                    beforeDetails = c.getString(c.getColumnIndexOrThrow("before_details")),
                    afterDetails = c.getString(c.getColumnIndexOrThrow("after_details")),
                    transactionId = c.getString(c.getColumnIndexOrThrow("transaction_id"))
                )
            )
        }
    }
    return list
}

internal fun auditDeletionKey(event: List<String?>): String = AUDIT_DELETION_PREFIX +
    SecurityUtils.sha256Hex(buildString {
        for (value in event) {
            if (value == null) append("-1:") else append(value.length).append(':').append(value)
        }
    }.toByteArray(Charsets.UTF_8))

internal fun auditDeletionMarkers(db: SQLiteDatabase): Map<String, Int> =
    db.rawQuery("SELECT meta_key,meta_value FROM system_meta WHERE meta_key >= ? AND meta_key < ?",
        arrayOf(AUDIT_DELETION_PREFIX, AUDIT_DELETION_END)).use { c ->
        buildMap { while (c.moveToNext()) put(c.getString(0), parseAuditDeletionMarker(c.getString(0), c.getString(1))) }
    }

internal fun parseAuditDeletionMarker(key: String, value: String): Int {
    val count = value.toIntOrNull()
    if (!key.startsWith(AUDIT_DELETION_PREFIX) || !key.removePrefix(AUDIT_DELETION_PREFIX).matches(Regex("[0-9a-f]{64}")) || count == null || count <= 0)
        throw DomainException("علامة حذف سجل العمليات غير صالحة")
    return count
}

internal fun writeAuditDeletionMarker(db: SQLiteDatabase, key: String, count: Int) {
    db.execSQL("INSERT OR REPLACE INTO system_meta(meta_key,meta_value) VALUES (?,?)", arrayOf(key, count.toString()))
}

/** Preserve SQLite's original types. Do not accept JSON numbers coerced to actor IDs,
 * action names or timestamps. Older snapshots may omit defaulted detail fields and tx ID. */
private fun parseBackupAuditEvent(row: JSONObject): List<String?> {
    val fields = row.keys().asSequence().toSet()
    if (fields.any { it != "id" && it !in AUDIT_EVENT_COLUMNS })
        throw DomainException("حقل غير معروف في سجل العمليات المستعاد")
    return AUDIT_EVENT_COLUMNS.map { name ->
        when {
            name !in fields && (name == "before_details" || name == "after_details") -> ""
            row.isNull(name) && (name == "actor_user_id" || name == "transaction_id") -> null
            row.isNull(name) -> throw DomainException("حقل إلزامي مفقود في سجل العمليات المستعاد")
            else -> row.get(name) as? String
                ?: throw DomainException("نوع حقل غير صالح في سجل العمليات المستعاد")
        }
    }
}

/** Audit IDs belong to the source snapshot only; never use them as destination IDs. */
internal fun validateBackupAuditRows(incoming: JSONArray) {
    val ids = HashSet<Long>()
    for (i in 0 until incoming.length()) {
        val row = incoming.getJSONObject(i)
        if (row.isNull("id")) throw DomainException("معرف سجل العمليات المستعاد مفقود")
        val id = when (val value = row.get("id")) {
            is Int -> value.toLong()
            is Long -> value
            else -> throw DomainException("نوع معرف سجل العمليات المستعاد غير صالح")
        }
        if (id <= 0 || !ids.add(id)) throw DomainException("معرف سجل العمليات المستعاد مكرر أو غير صالح")
        parseBackupAuditEvent(row)
    }
}

internal data class AuditMergeSummary(val matched: Int, val suppressed: Int, val imported: Int)

/** Preserve every existing audit row and its ID. Import missing events as new local rows.
 *  A transaction may have several identical events: compare multiplicities, not only a set.
 *  Legacy backups may not contain transaction_id; treat missing and SQL NULL equally.
 */
internal fun mergeBackupAudit(db: SQLiteDatabase, incoming: JSONArray): AuditMergeSummary {
    validateBackupAuditRows(incoming)
    var matched = 0
    var suppressed = 0
    var imported = 0
    val columns = AUDIT_EVENT_COLUMNS
    // Accumulate multiplicities directly from the cursor; do not retain an additional
    // list of every audit row (including duplicates) during a potentially large restore.
    val counts = mutableMapOf<List<String?>, Int>()
    db.rawQuery("SELECT ${columns.joinToString(",")} FROM audit_logs", null).use { c ->
        while (c.moveToNext()) {
            val key = columns.indices.map { if (c.isNull(it)) null else c.getString(it) }
            counts[key] = (counts[key] ?: 0) + 1
        }
    }
    val deletedCounts = auditDeletionMarkers(db).toMutableMap()
    for (i in 0 until incoming.length()) {
        val row = incoming.getJSONObject(i)
        val key = parseBackupAuditEvent(row)
        val remaining = counts[key] ?: 0
        if (remaining > 0) {
            counts[key] = remaining - 1
            matched++
            continue
        }
        val marker = auditDeletionKey(key)
        val deleted = deletedCounts[marker] ?: 0
        if (deleted > 0) {
            deletedCounts[marker] = deleted - 1
            suppressed++
            continue
        }
        val values = ContentValues()
        columns.forEachIndexed { index, name ->
            val value = key[index]
            if (value == null) values.putNull(name) else values.put(name, value)
        }
        db.insertOrThrow("audit_logs", null, values)
        imported++
    }
    return AuditMergeSummary(matched, suppressed, imported)
}
