package com.altamam.app

import android.content.Context
import android.os.Process
import com.altamam.app.security.SyncQueueKeyStore as K
import com.altamam.app.security.AttendanceSyncQueue as Q
import com.altamam.app.security.AttendanceSyncPreflight as P
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.time.LocalDate
import java.util.UUID

/** Separate instrumentation invocations on the disposable acceptance APK.
 * Not a production recovery or key deletion entry point. */
internal object RestartKeyChecks {
    fun run(context: Context, phase: String) {
        check(context.packageName == "com.altamam.app.acceptance")
        check(phase == "prepare" || phase == "verify")
        val root = context.noBackupFilesDir.canonicalFile
        val marker = File(root,"acceptance-restart-key-v1")
        val account = Q.AccountScope(UUID(7001,7002),UUID(7003,7004))
        val key = P.Key(account.organizationId,UUID(7005,7006),LocalDate.of(2026,12,10))
        val content = P.statusDigest(UUID(7007,7008))
        val observation = P.Observation(key,content)
        val remote = P.Remote(observation,"1")
        val identity = K.accountIdentity(account)
        val alias = "altamam_attendance_baseline_v1_$identity"
        val folder = File(root,"attendance_baselines")
        val record = File(folder,"$identity.baseline")
        val suffixes = listOf(".baseline",".baseline.lock",".provision.lock")
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val factory = K(context)
        if (phase == "prepare") {
            check(!marker.exists() && !keys.containsAlias(alias))
            check(suffixes.none { File(folder,identity+it).exists() })
            MigrationApprovalKeyChecks.run(context,"prepare")
            RestartAttendanceChecks.run(context, "prepare")
            factory.openBaseline(account,true).use {
                check(it.persist(remote){true})
                check(it.read(key)?.revision=="1")
            }
            check(marker.createNewFile())
            FileOutputStream(marker).use {
                it.write(Process.myPid().toString().toByteArray(Charsets.US_ASCII))
                it.fd.sync()
            }
        } else {
            check(marker.isFile && marker.length() in 1L..12L)
            val previous = checkNotNull(marker.readText(Charsets.US_ASCII).toIntOrNull())
            check(previous > 0 && previous != Process.myPid())
            check(keys.getKey(alias,null)?.let { it.algorithm=="AES" && it.encoded==null }==true)
            factory.openBaseline(account,false).use {
                val saved=checkNotNull(it.read(key))
                check(saved.revision=="1" && saved.observation.content==content)
            }
            RestartAttendanceChecks.run(context, "verify")
            MigrationApprovalKeyChecks.run(context,"verify")
            // Remove only synthetic test state created by the prepare invocation.
            keys.deleteEntry(alias)
            check(!keys.containsAlias(alias))
            check(record.delete())
            suffixes.drop(1).forEach {
                val file=File(folder,identity+it)
                check(!file.exists() || file.delete())
            }
            check(marker.delete())
        }
    }
}
