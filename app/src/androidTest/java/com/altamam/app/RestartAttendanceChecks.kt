package com.altamam.app

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.altamam.app.data.AlTamamRepository
import com.altamam.app.data.local.AlTamamDbHelper
import com.altamam.app.security.SessionManager
import com.altamam.app.util.DateUtils
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray

/** Synthetic attendance and historical identity rows must survive a separate process
 * and, in the field fixture, an actual in-place APK replacement. */
internal object RestartAttendanceChecks {
    private const val NAME = "DEMO-field-restart-attendance.db"
    private const val TAG = "DEMO-field-restart-attendance"
    private val tables = listOf(
        "shifts", "statuses", "employees", "employee_code_registry", "employee_history",
        "employee_membership_periods", "daily_attendance", "leave_permission_grants",
        "leave_permission_members", "audit_logs"
    )

    private fun snapshot(db: SQLiteDatabase): String {
        val hash = MessageDigest.getInstance("SHA-256")
        fun add(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            hash.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
            hash.update(0.toByte())
            hash.update(bytes)
        }
        for (table in tables) {
            add(table)
            db.rawQuery("SELECT * FROM $table", null).use { cursor ->
                add(JSONArray(cursor.columnNames.toList()).toString())
                val rows = mutableListOf<String>()
                while (cursor.moveToNext()) {
                    val row = JSONArray()
                    for (i in 0 until cursor.columnCount) {
                        val cell = JSONArray().put(cursor.getType(i))
                        when (cursor.getType(i)) {
                            Cursor.FIELD_TYPE_NULL -> cell.put(org.json.JSONObject.NULL)
                            Cursor.FIELD_TYPE_BLOB -> cell.put(android.util.Base64.encodeToString(cursor.getBlob(i), android.util.Base64.NO_WRAP))
                            else -> cell.put(cursor.getString(i))
                        }
                        row.put(cell)
                    }
                    rows.add(row.toString())
                }
                add(rows.size.toString())
                rows.sorted().forEach { add(it) }
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun integrity(db: SQLiteDatabase) {
        db.rawQuery("PRAGMA integrity_check", null).use {
            check(it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext())
        }
        db.rawQuery("PRAGMA foreign_key_check", null).use { check(!it.moveToFirst()) }
    }

    fun run(context: Context, phase: String) {
        check(context.packageName == "com.altamam.app.acceptance")
        check(phase == "prepare" || phase == "verify")
        val file = context.getDatabasePath(NAME)
        val marker = File(context.noBackupFilesDir, "acceptance-restart-attendance-v1")
        if (phase == "prepare") {
            check(!file.exists() && !marker.exists())
            for (suffix in listOf("-wal", "-shm", "-journal")) {
                check(!File(file.path + suffix).exists())
            }
            val password = "Demo-" + UUID.randomUUID()
            val today = DateUtils.today()
            fun day(ago: Long) = today.minusDays(ago).toString()
            val expected = AlTamamDbHelper(context, NAME).use { helper ->
                val repo = AlTamamRepository(context, helper, SessionManager(context, TAG))
                repo.completeLocalRootSetup(password, password)
                repo.login("superadmin", password)
                val shift = repo.addShift("DEMO field upgrade")
                val a = repo.addEmployee("DEMO-FIELD-A", "جندي", "تجريبي ترقية موظف ألف", shift.id, day(8), false)
                val b = repo.addEmployee("DEMO-FIELD-B", "جندي", "تجريبي ترقية موظف باء", shift.id, day(8), false)
                val ids = listOf(a.id, b.id)
                val leave = AlTamamDbHelper.STATUS_LEAVE_ID
                val preview = repo.previewDailyApproval(ids, leave, day(5), day(3), "DEMO field upgrade", shift.id)
                check(preview.conflicts.isEmpty())
                check(repo.approveDailyStatus(ids, leave, day(5), day(3), "DEMO field upgrade",
                    shift.id, ids, preview.signature) == 6)
                for (id in ids) {
                    val logs = repo.getEmployeeAttendanceInRange(id, day(5), day(3)).map { it.first }
                    check(logs.size == 3 && logs.all { it.statusId == leave && it.grantId != null })
                }
                val db = helper.writableDatabase
                integrity(db)
                for (table in listOf("employee_code_registry", "employee_history", "employee_membership_periods",
                    "leave_permission_grants", "leave_permission_members", "audit_logs")) {
                    db.rawQuery("SELECT COUNT(*) FROM $table", null).use {
                        check(it.moveToFirst() && it.getLong(0) > 0)
                    }
                }
                snapshot(db)
            }
            check(file.isFile && marker.createNewFile())
            FileOutputStream(marker).use {
                it.write(expected.toByteArray(Charsets.US_ASCII))
                it.fd.sync()
            }
        } else {
            check(file.isFile && marker.isFile && marker.length() == 64L)
            val expected = marker.readText(Charsets.US_ASCII)
            check(Regex("[0-9a-f]{64}").matches(expected))
            // Read existing storage before using SQLiteOpenHelper, which can create a DB.
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                integrity(db)
                check(snapshot(db) == expected)
            }
            AlTamamDbHelper(context, NAME).use { helper ->
                val db = helper.writableDatabase
                integrity(db)
                check(snapshot(db) == expected)
            }
            // Delete only the fixed, disposable fixture after both comparisons passed.
            check(context.deleteDatabase(NAME))
            check(marker.delete())
        }
    }
}
