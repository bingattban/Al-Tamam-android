package com.altamam.app

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.database.Cursor
import com.altamam.app.data.local.AlTamamDbHelper
import com.altamam.app.security.DatabaseKeyStore
import com.altamam.app.security.DatabaseMigrationJournal
import com.altamam.app.security.DatabaseLifecycleGate
import net.zetetic.database.sqlcipher.SQLiteDatabase
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID

/** Opt-in disposable fixture. Never opens or replaces the application database. */
class SqlcipherProbeInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result = Bundle()
        // Application initialization precedes onStart; use the isolated debug APK as well.
        if (targetContext.packageName != "com.altamam.app.acceptance") {
            result.putString("stream", "\nFAIL: isolated acceptance APK required.\n")
            finish(Activity.RESULT_CANCELED, result)
            return
        }
        try {
            probe()
            result.putString("stream", "\nPASS: SQLCipher V8 fixture export, schema/row parity, key reopen, wrong key, key loss, integrity, journal cutover.\n")
            finish(Activity.RESULT_OK, result)
        } catch (e: Throwable) {
            // Do not log SQL, file paths, keys or provider messages.
            result.putString("stream", "\nFAIL: SQLCipher probe (${e.javaClass.simpleName}).\n")
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun probe() {
        System.loadLibrary("sqlcipher")
        val ctx = targetContext
        val id = "probe_${UUID.randomUUID()}"
        val name = "$id.db"
        val source = ctx.getDatabasePath(name)
        val dest = File(ctx.noBackupFilesDir, "$id.cipher")
        val keyDir = File(ctx.noBackupFilesDir, "database_keys")
        val store = DatabaseKeyStore(ctx, id)
        val migration = DatabaseMigrationJournal(source, dest)
        val keyAlias = "altamam_db_wrap_v1_$id"
        val gate = DatabaseLifecycleGate()
        var key: ByteArray? = null
        try {
            gate.withDatabase {
                AlTamamDbHelper(ctx, name).use { helper ->
                    val db = helper.writableDatabase
                    db.execSQL("INSERT INTO system_meta VALUES('cipher_probe_marker','DEMO-اختبار')")
                    check(db.version == AlTamamDbHelper.DB_VERSION)
                    val note = "reminder_note_${UUID.randomUUID()}"
                    db.execSQL("INSERT INTO reminder_notes VALUES(?,?,?,?,?,?,?,?,?,?,?,?)", arrayOf<Any?>(
                        note, "تذكير تجريبي", "محتوى تجريبي", "probe", "2026-01-01T09:00:00", null,
                        "09:00", 3, 15, 0, 0, 0))
                    db.execSQL("INSERT INTO reminder_deliveries VALUES(?,?,?,?)", arrayOf<Any>(note, "probe-user-1", 1, 1000L))
                    db.execSQL("INSERT INTO reminder_deliveries VALUES(?,?,?,?)", arrayOf<Any>(note, "probe-user-2", 2, 2000L))
                    db.execSQL("CREATE TABLE probe_types(id INTEGER PRIMARY KEY AUTOINCREMENT, nullable TEXT, numeric_value REAL, binary_value BLOB)")
                    db.execSQL("INSERT INTO probe_types(nullable,numeric_value,binary_value) VALUES(NULL, 1.25, X'00FF')")
                    db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { check(it.moveToFirst() && it.getInt(0) == 0) }
                }
            }
            gate.withMigration {
                check(source.isFile && !dest.exists())
                val sourceBefore = digestFile(source)
                migration.begin()
                check(migration.stage() == DatabaseMigrationJournal.Stage.PREPARING)
                check(runCatching { migration.selectActive { error("Unexpected selection") } }.isFailure)
                val dataKey = store.createForNewDatabase(dest)
                key = dataKey
                val expected = SQLiteDatabase.openDatabase(dest.absolutePath, dataKey, null,
                    SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY, null).use { db ->
                    db.rawQuery("PRAGMA cipher_version", null).use { check(it.moveToFirst() && !it.getString(0).isNullOrBlank()) }
                    // Main is already encrypted; attach plaintext fixture without exposing the encryption key in SQL.
                    db.execSQL("ATTACH DATABASE ? AS original KEY ''", arrayOf<Any>(source.absolutePath))
                    db.rawQuery("PRAGMA original.integrity_check", null).use { check(it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext()) }
                    db.rawQuery("PRAGMA original.foreign_key_check", null).use { check(!it.moveToFirst()) }
                    db.rawQuery("PRAGMA original.user_version", null).use { check(it.moveToFirst() && it.getInt(0) == AlTamamDbHelper.DB_VERSION) }
                    val expected = snapshot(db, "original")
                    db.rawQuery("SELECT sqlcipher_export('main','original')", null).use { check(it.moveToFirst()) }
                    db.execSQL("PRAGMA main.user_version = ${AlTamamDbHelper.DB_VERSION}")
                    check(snapshot(db, "main") == expected)
                    db.execSQL("DETACH DATABASE original")
                    expected
                }
                check(digestFile(source).contentEquals(sourceBefore))
                check(dest.inputStream().use { input -> ByteArray(16).also { java.io.DataInputStream(input).readFully(it) } }
                    .toString(Charsets.US_ASCII) != "SQLite format 3\u0000")
                fun validateEncrypted(file: File) {
                    val loaded = store.loadExisting()
                    try {
                        check(loaded.contentEquals(dataKey))
                        SQLiteDatabase.openDatabase(file.absolutePath, loaded, null, SQLiteDatabase.OPEN_READONLY, null).use { db ->
                            db.rawQuery("PRAGMA user_version", null).use { check(it.moveToFirst() && it.getInt(0) == AlTamamDbHelper.DB_VERSION) }
                            db.rawQuery("PRAGMA integrity_check", null).use { check(it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext()) }
                            db.rawQuery("PRAGMA cipher_integrity_check", null).use { check(!it.moveToFirst()) }
                            db.rawQuery("PRAGMA foreign_key_check", null).use { check(!it.moveToFirst()) }
                            check(snapshot(db, "main") == expected)
                        }
                    } finally { loaded.fill(0) }
                }
                validateEncrypted(dest)
                val wrong = dataKey.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
                // Wrong-key tests operate on a disposable copy, not even the verified destination.
                val wrongFile = File(ctx.noBackupFilesDir, "$id.wrong")
                dest.copyTo(wrongFile)
                try {
                    check(runCatching {
                        SQLiteDatabase.openDatabase(wrongFile.absolutePath, wrong, null, SQLiteDatabase.OPEN_READONLY, null).use { db ->
                            db.rawQuery("SELECT COUNT(*) FROM sqlite_master", null).use { check(it.moveToFirst()) }
                        }
                    }.isFailure)
                } finally { wrong.fill(0); SQLiteDatabase.deleteDatabase(wrongFile) }
                val plainFile = File(ctx.noBackupFilesDir, "$id.plain-test")
                dest.copyTo(plainFile)
                try {
                    check(runCatching {
                        android.database.sqlite.SQLiteDatabase.openDatabase(plainFile.absolutePath, null,
                            android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
                            db.rawQuery("SELECT COUNT(*) FROM sqlite_master", null).use { check(it.moveToFirst()) }
                        }
                    }.isFailure)
                } finally { android.database.sqlite.SQLiteDatabase.deleteDatabase(plainFile) }
                // Use a new journal object for each step to model reopening after process interruption.
                val resumed = DatabaseMigrationJournal(source, dest)
                resumed.markVerified { _, encrypted -> validateEncrypted(encrypted) }
                check(resumed.stage() == DatabaseMigrationJournal.Stage.VERIFIED)
                check(runCatching { resumed.selectActive(::validateEncrypted) }.isFailure)
                val cutover = DatabaseMigrationJournal(source, dest)
                cutover.activate { _, encrypted -> validateEncrypted(encrypted) }
                check(DatabaseMigrationJournal(source, dest).selectActive(::validateEncrypted) == dest.canonicalFile)
                check(digestFile(source).contentEquals(sourceBefore))
                KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(keyAlias) }
                check(runCatching { store.loadExisting() }.isFailure)
                check(runCatching { cutover.selectActive(::validateEncrypted) }.isFailure)
                check(cutover.stage() == DatabaseMigrationJournal.Stage.ACTIVE)
                check(runCatching { store.createForNewDatabase(dest) }.isFailure)
                // Simulate loss of BOTH destination and journal; source-side intent blocks restart.
                SQLiteDatabase.deleteDatabase(dest)
                check(File(dest.path + ".migration").delete())
                check(runCatching { DatabaseMigrationJournal(source, dest).begin() }.isFailure)
                check(digestFile(source).contentEquals(sourceBefore))
            }
        } finally {
            key?.fill(0)
            ctx.deleteDatabase(name)
            SQLiteDatabase.deleteDatabase(dest)
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(keyAlias) }
            File(keyDir, "$id.enc").delete()
            File(keyDir, "$id.lock").delete()
            File(dest.path + ".migration").delete()
            File(dest.path + ".migration.lock").delete()
            File(source.path + ".cutover").delete()
        }
    }

    private fun digestFile(file: File): ByteArray = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        while (true) { val n = input.read(buffer); if (n == -1) break; digest.update(buffer, 0, n) }
        digest.digest()
    }

    /** Compare all user schema objects and logical rows, preserving SQLite storage types and NULLs. */
    private fun snapshot(db: SQLiteDatabase, schema: String): Map<String, List<String>> {
        require(schema == "main" || schema == "original")
        val result = linkedMapOf<String, List<String>>()
        val tables = mutableListOf<String>()
        db.rawQuery("SELECT type,name,tbl_name,sql FROM $schema.sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type,name", null).use { c ->
            val objects = mutableListOf<String>()
            while (c.moveToNext()) {
                objects += rowDigest(c)
                if (c.getString(0) == "table") tables += c.getString(1)
            }
            result["schema"] = objects
        }
        db.rawQuery("SELECT COUNT(*) FROM $schema.sqlite_master WHERE name='sqlite_sequence'", null).use { c ->
            if (c.moveToFirst() && c.getInt(0) != 0) tables += "sqlite_sequence"
        }
        for (table in tables) {
            val quoted = "\"" + table.replace("\"", "\"\"") + "\""
            db.rawQuery("SELECT * FROM $schema.$quoted", null).use { c ->
                val rows = mutableListOf<String>()
                while (c.moveToNext()) rows += rowDigest(c)
                result["table:$table"] = rows.sorted()
            }
        }
        return result
    }

    private fun rowDigest(c: Cursor): String {
        val md = MessageDigest.getInstance("SHA-256")
        fun feed(bytes: ByteArray) {
            md.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array()); md.update(bytes)
        }
        for (i in 0 until c.columnCount) {
            val type = c.getType(i)
            md.update(type.toByte())
            when (type) {
                Cursor.FIELD_TYPE_NULL -> Unit
                Cursor.FIELD_TYPE_INTEGER -> feed(java.nio.ByteBuffer.allocate(8).putLong(c.getLong(i)).array())
                Cursor.FIELD_TYPE_FLOAT -> feed(java.nio.ByteBuffer.allocate(8).putDouble(c.getDouble(i)).array())
                Cursor.FIELD_TYPE_STRING -> feed(c.getString(i).toByteArray(Charsets.UTF_8))
                Cursor.FIELD_TYPE_BLOB -> feed(c.getBlob(i))
                else -> error("Unknown SQLite storage type")
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
