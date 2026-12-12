package com.altamam.app.util

import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/** Only the exact offline acceptance package can collect or export field diagnostics. */
internal object FieldDiagnostics {
    private const val PACKAGE = "com.altamam.app.acceptance"
    private val exporting = AtomicBoolean(false)
    @Volatile private var journal: FieldRuntimeJournal? = null

    fun enabled(context: Context): Boolean = context.packageName == PACKAGE &&
        context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    fun initialize(context: Context) {
        if (enabled(context)) journal = FieldRuntimeJournal(File(context.noBackupFilesDir, "field-diagnostics"))
    }

    fun record(failed: Boolean, message: String) {
        // Only called by the existing fixed-name AppDiagnostics sink.
        runCatching { journal?.append(failed, message) }
    }

    fun export(context: Context, uri: Uri) {
        val app = context.applicationContext
        if (!enabled(app) || uri.scheme != "content" || !exporting.compareAndSet(false, true)) return
        Thread {
            val ok = try {
                val log = checkNotNull(journal).snapshot()
                val sha = MessageDigest.getInstance("SHA-256")
                File(app.applicationInfo.sourceDir).inputStream().use { input ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        sha.update(buffer, 0, count)
                    }
                }
                val digest = sha.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
                val info = app.packageManager.getPackageInfo(app.packageName, 0)
                val report = "ALTAMAM_FIELD_RUNTIME_V1\npackage=$PACKAGE\nversion=${info.versionName}\n" +
                    "versionCode=${info.longVersionCode}\nandroidSdk=${Build.VERSION.SDK_INT}\n" +
                    "apkSha256=$digest\nexportedAt=${Instant.now()}\n" +
                    "coverage=observed diagnostic events only; not phase acceptance\n\n$log"
                checkNotNull(app.contentResolver.openOutputStream(uri, "wt")).use {
                    it.write(report.toByteArray(Charsets.UTF_8))
                }
                true
            } catch (_: Exception) { false }
            finally { exporting.set(false) }
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(app, if (ok) "تم تصدير سجل التشغيل" else "تعذر تصدير سجل التشغيل", Toast.LENGTH_LONG).show()
            }
        }.start()
    }
}
