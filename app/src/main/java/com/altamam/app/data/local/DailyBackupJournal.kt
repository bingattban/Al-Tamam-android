package com.altamam.app.data.local

import android.database.sqlite.SQLiteDatabase
import com.altamam.app.security.BackupByteLimits
import com.altamam.app.security.SecurityUtils
import com.altamam.app.security.syncBackupDirectory
import java.io.File
import java.time.LocalDate

/** Local publication journal, never transferred in portable backups. */
internal const val DAILY_PENDING_PREFIX = "daily_backup_pending:"
internal fun dailyPendingPublications(db: SQLiteDatabase): Map<LocalDate, String> =
    db.rawQuery("SELECT meta_key,meta_value FROM system_meta WHERE substr(meta_key,1,?)=?",
        arrayOf(DAILY_PENDING_PREFIX.length.toString(), DAILY_PENDING_PREFIX)).use { c ->
        buildMap {
            while (c.moveToNext()) {
                val day = LocalDate.parse(c.getString(0).removePrefix(DAILY_PENDING_PREFIX))
                val digest = c.getString(1)
                check(digest.matches(Regex("[0-9a-f]{64}")))
                put(day, digest)
            }
        }
    }
internal fun markDailyPublication(db: SQLiteDatabase, day: LocalDate, digest: String) {
    check(digest.matches(Regex("[0-9a-f]{64}")))
    db.execSQL("INSERT OR REPLACE INTO system_meta(meta_key,meta_value) VALUES (?,?)", arrayOf(DAILY_PENDING_PREFIX + day, digest))
}
internal fun checkDailyPublication(file: File, digest: String, syncDirectory: (File) -> Unit = ::syncBackupDirectory): Boolean {
    if (!file.exists()) return false
    check(file.isFile) { "ملف النسخة اليومية غير صالح" }
    check(SecurityUtils.constantTimeHexEquals(BackupByteLimits.sha256File(file), digest)) { "بصمة النسخة اليومية لا تطابق سجل النشر" }
    // A rename may have succeeded while its directory sync failed. Retry before closing the journal.
    val parent = requireNotNull(file.parentFile)
    syncDirectory(parent)
    syncDirectory(requireNotNull(parent.parentFile))
    return true
}
internal fun clearDailyPublication(db: SQLiteDatabase, day: LocalDate) {
    check(db.delete("system_meta", "meta_key=?", arrayOf(DAILY_PENDING_PREFIX + day)) == 1) { "تعذر إغلاق سجل نشر النسخة اليومية" }
}
