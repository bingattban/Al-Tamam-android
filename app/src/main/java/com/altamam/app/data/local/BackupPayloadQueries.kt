package com.altamam.app.data.local

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.altamam.app.model.*
import com.altamam.app.security.SecurityUtils
import com.altamam.app.security.BackupByteLimits
import com.altamam.app.util.DateUtils
import org.json.JSONArray
import org.json.JSONObject

/** Snapshot and envelope operations; no session, file persistence or transaction ownership. */
internal const val MAX_BACKUP_BYTES = BackupByteLimits.MAX_ARCHIVE_BYTES
internal val V5_BACKUP_TABLES = setOf("import_runs", "import_row_results")
internal val V7_BACKUP_TABLES = setOf("employee_membership_periods", "grant_member_periods", "excluded_attendance")
internal val V8_BACKUP_TABLES = setOf("reminder_notes", "reminder_deliveries")
internal val BACKUP_TABLES = listOf(
    "system_meta", "shifts", "statuses", "status_definition_history",
    "employees", "employee_membership_periods", "employee_code_registry", "employee_history",
    "users", "leave_permission_grants", "leave_permission_members", "grant_member_periods", "excluded_attendance",
    "daily_attendance", "audit_logs", "import_runs", "import_row_results", "reminder_notes", "reminder_deliveries"
)

/** Caller owns a consistent SQLite transaction. Never persist plaintext. */
internal fun captureBackupPayload(db: SQLiteDatabase): JSONObject = JSONObject().apply {
    for (table in BACKUP_TABLES) put(table, captureBackupTable(db, table))
}

internal fun captureBackupTable(db: SQLiteDatabase, table: String): JSONArray {
    check(table in BACKUP_TABLES)
    val arr = JSONArray()
    val sql = if (table == "system_meta") "SELECT * FROM system_meta WHERE substr(meta_key,1,?)<>?" else "SELECT * FROM $table"
    val args = if (table == "system_meta") arrayOf(DAILY_PENDING_PREFIX.length.toString(), DAILY_PENDING_PREFIX) else null
    db.rawQuery(sql, args).use { c ->
        val cols = c.columnNames
        while (c.moveToNext()) {
            if (arr.length() >= 250_000) throw DomainException("حجم جدول $table أكبر من الحد المسموح للنسخ")
            val obj = JSONObject()
            for (i in cols.indices) {
                when (c.getType(i)) {
                    Cursor.FIELD_TYPE_NULL -> obj.put(cols[i], JSONObject.NULL)
                    Cursor.FIELD_TYPE_INTEGER -> obj.put(cols[i], c.getLong(i))
                    Cursor.FIELD_TYPE_FLOAT -> obj.put(cols[i], c.getDouble(i))
                    Cursor.FIELD_TYPE_STRING -> obj.put(cols[i], c.getString(i))
                    else -> throw DomainException("نوع بيانات غير مدعوم في النسخ: $table")
                }
            }
            arr.put(obj)
        }
    }
    return arr
}

/** Admin restore replaces operational data only. Keep current credentials, roles, links,
 * and every security/initialization flag. Only the operational rollover cursor may change.
 * Reject rather than silently disable or reassign any current supervisor. */
internal fun preserveLiveAccountsForAdminRestore(db: SQLiteDatabase, payload: JSONObject) {
    val liveUsers = captureBackupTable(db, "users")
    val incomingEmployees = payload.getJSONArray("employees")
    val employeeStates = (0 until incomingEmployees.length()).associate { i ->
        val row = incomingEmployees.getJSONObject(i)
        row.getString("id") to row.optInt("is_active", 0)
    }
    for (i in 0 until liveUsers.length()) {
        val user = liveUsers.getJSONObject(i)
        if (!user.isNull("linked_employee_id")) {
            val linked = user.getString("linked_employee_id")
            if (linked !in employeeStates || (user.optString("role") == "supervisor" &&
                    user.optInt("is_active", 0) == 1 && employeeStates[linked] != 1)) {
                throw DomainException("النسخة تتعارض مع ارتباط حساب حالي بموظف؛ يلزم تدخل الإدارة العامة")
            }
        }
    }
    val incomingMeta = payload.getJSONArray("system_meta")
    val liveMeta = captureBackupTable(db, "system_meta")
    val safeMeta = JSONArray()
    for (i in 0 until liveMeta.length()) {
        val row = liveMeta.getJSONObject(i)
        if (row.getString("meta_key") != "last_rollover_date") safeMeta.put(row)
    }
    for (i in 0 until incomingMeta.length()) {
        val row = incomingMeta.getJSONObject(i)
        if (row.getString("meta_key") == "last_rollover_date") safeMeta.put(row)
    }
    payload.put("users", liveUsers)
    payload.put("system_meta", safeMeta)
    for (table in V8_BACKUP_TABLES) payload.put(table, captureBackupTable(db, table))
}

internal fun encodeBackup(payload: JSONObject, actor: UserAccount?, passphrase: String): ByteArray {
    val envelope = JSONObject().apply {
        put("app", "Al-Tamam")
        put("schema_version", AlTamamDbHelper.DB_VERSION)
        put("created_at", DateUtils.nowEventTimestamp())
        put("created_by", actor?.username ?: "system")
        put("sha256", SecurityUtils.sha256Hex(payload.toString().toByteArray(Charsets.UTF_8)))
        put("payload", payload)
    }
    return SecurityUtils.encryptBackup(envelope.toString(), passphrase)
}

/** Only genuinely absent legacy tables may be synthesized; present null or wrong types are corrupt. */
internal fun validateBackupTableShape(payload: JSONObject, schemaVersion: Int) {
    val keys = payload.keys().asSequence().toSet()
    for (key in keys) {
        if (key !in BACKUP_TABLES) throw DomainException("النسخة تتضمن جدولا غير معروف: $key")
    }
    // Validate the entire shape before adding compatibility defaults.
    val absent = mutableListOf<String>()
    for (table in BACKUP_TABLES) {
        if (table !in keys) {
            if ((schemaVersion < 5 && table in V5_BACKUP_TABLES) ||
                (schemaVersion < 7 && table in V7_BACKUP_TABLES) ||
                (schemaVersion < 8 && table in V8_BACKUP_TABLES)) {
                absent.add(table)
                continue
            }
            throw DomainException("النسخة غير مكتملة: الجدول $table غير موجود")
        }
        val rows = payload.optJSONArray(table)
            ?: throw DomainException("نوع جدول غير صالح في النسخة: $table")
        if (rows.length() > 250_000) throw DomainException("حجم جدول $table أكبر من الحد المسموح")
    }
    for (table in absent) payload.put(table, JSONArray())
}

/** Decrypt, authenticate, check schema and required tables before ANY write to SQLite. */
internal fun inspectEncryptedBackup(bytes: ByteArray, passphrase: String): Pair<JSONObject, JSONObject> {
    if (bytes.size > MAX_BACKUP_BYTES) throw DomainException("ملف النسخة الاحتياطية كبير جدا")
    val envelope = JSONObject(SecurityUtils.decryptBackup(bytes, passphrase))
    if (envelope.optString("app") != "Al-Tamam") throw DomainException("الملف لا يخص تطبيق التمام")
    val schemaVersion = when (val value = if (envelope.isNull("schema_version")) null else envelope.get("schema_version")) {
        is Int -> value
        is Long -> if (value in 3L..AlTamamDbHelper.DB_VERSION.toLong()) value.toInt() else -1
        else -> -1
    }
    if (schemaVersion !in 3..AlTamamDbHelper.DB_VERSION) {
        throw DomainException("إصدار قاعدة بيانات النسخة لا يطابق إصدار التطبيق. لا يمكن الاستعادة")
    }
    val payload = envelope.getJSONObject("payload")
    val hash = SecurityUtils.sha256Hex(payload.toString().toByteArray(Charsets.UTF_8))
    if (!SecurityUtils.constantTimeHexEquals(hash, envelope.getString("sha256"))) {
        throw DomainException("فشل فحص سلامة النسخة الاحتياطية")
    }
    validateBackupTableShape(payload, schemaVersion)
    if (schemaVersion < 8 && V8_BACKUP_TABLES.any { payload.getJSONArray(it).length() != 0 })
        throw DomainException("النسخة تجمع بين تخزين الملاحظات القديم والجديد")
    val meta = payload.getJSONArray("system_meta")
    for (i in 0 until meta.length()) {
        val metaRow = meta.getJSONObject(i)
        if (metaRow.optString("meta_key").startsWith("reminder_note_")) {
            if (schemaVersion >= 8) throw DomainException("النسخة تتضمن تخزين ملاحظات قديما غير متوافق")
            ReminderStorageV8.validateLegacy(metaRow.getString("meta_key"), JSONObject(metaRow.getString("meta_value")))
        }
        if (metaRow.optString("meta_key").startsWith(AUDIT_DELETION_PREFIX))
            parseAuditDeletionMarker(metaRow.getString("meta_key"), metaRow.getString("meta_value"))
        if (metaRow.optString("meta_key").startsWith(DAILY_PENDING_PREFIX) || metaRow.optString("meta_key") == "integrity_restore_mode") {
            throw DomainException("النسخة تتضمن إعدادات استعادة مؤقتة غير آمنة")
        }
    }
    validateBackupAuditRows(payload.getJSONArray("audit_logs"))
    // Validate fundamental keys and relationships before acquiring a write transaction.
    fun index(table: String, key: String): Set<String> {
        val arr = payload.getJSONArray(table)
        val ids = mutableSetOf<String>()
        for (i in 0 until arr.length()) {
            val id = arr.getJSONObject(i).getString(key)
            if (id.isBlank() || !ids.add(id)) throw DomainException("معرف مكرر أو فارغ في $table")
        }
        return ids
    }
    val shifts = index("shifts", "id")
    val statuses = index("statuses", "id")
    val employees = index("employees", "id")
    val users = index("users", "id")
    val grants = index("leave_permission_grants", "id")
    fun check(table: String, col: String, references: Set<String>) {
        val rows = payload.getJSONArray(table)
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            if (!row.isNull(col) && row.getString(col) !in references) {
                throw DomainException("مرجع $table.$col غير موجود في النسخة")
            }
        }
    }
    check("employees", "shift_id", shifts)
    check("employee_code_registry", "employee_id", employees)
    check("employee_history", "employee_id", employees)
    check("employee_history", "shift_id", shifts)
    check("status_definition_history", "status_id", statuses)
    check("users", "linked_employee_id", employees)
    check("leave_permission_grants", "source_shift_id", shifts)
    val importRuns = index("import_runs", "id")
    check("import_row_results", "run_id", importRuns)
    check("import_row_results", "employee_id", employees)
    check("leave_permission_members", "grant_id", grants)
    check("leave_permission_members", "employee_id", employees)
    check("daily_attendance", "employee_id", employees)
    check("daily_attendance", "status_id", statuses)
    check("daily_attendance", "grant_id", grants)
    check("employee_membership_periods", "employee_id", employees)
    check("grant_member_periods", "employee_id", employees)
    check("grant_member_periods", "grant_id", grants)
    index("excluded_attendance", "id")
    check("excluded_attendance", "employee_id", employees)
    check("excluded_attendance", "status_id", statuses)
    check("excluded_attendance", "grant_id", grants)
    if (payload.getJSONArray("users").let { arr ->
        (0 until arr.length()).count { i ->
            val row = arr.getJSONObject(i)
            row.optString("role") == "super_admin" && row.optInt("is_protected_root", 0) == 1 &&
                row.optInt("is_active", 0) == 1
        }
    } != 1) throw DomainException("لا يوجد حساب إدارة عامة أساسي واحد صالح في النسخة")

    return envelope to payload
}
