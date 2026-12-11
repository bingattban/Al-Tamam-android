package com.altamam.app

import android.content.Context
import android.os.Process
import com.altamam.app.data.local.MigrationApprovalKeyStore as Approval
import com.altamam.app.data.local.MigrationIdentityMap as Identity
import com.altamam.app.security.AttendanceSyncPreflight as P
import com.altamam.app.security.AttendanceSyncQueue as Q
import com.altamam.app.security.SyncQueueKeyStore as K
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.time.LocalDate
import java.util.UUID

/** Two independent instrumentation processes, on a disposable acceptance APK only.
 * Test fixtures and keys must be absent before preparation. No real user data. */
internal object AndroidRestartChecks {
    fun run(context: Context, phase: String, runId: String) {
        check(context.packageName == "com.altamam.app.acceptance")
        check(phase == "prepare" || phase == "verify")
        val run = UUID.fromString(runId)
        check(run.toString() == runId && run != UUID(0,0))
        fun id(label: String) = UUID.nameUUIDFromBytes(("restart-v1:$runId:$label").toByteArray(Charsets.US_ASCII))
        val scope = Identity.Scope(id("org"),id("lineage"))
        val plan = MigrationApprovalKeyChecks.fixturePlan(scope,id("snapshot"))
        val account = Q.AccountScope(scope.organization,id("actor"))
        val key = P.Key(scope.organization,id("employee"),LocalDate.of(2026,12,10))
        val content = P.statusDigest(id("status"))
        val remote = P.Remote(P.Observation(key,content),"7")
        val base = context.noBackupFilesDir.canonicalFile
        val slot = File(base,Approval.DIRECTORY)
        val folder = File(base,"attendance_baselines")
        val identity = K.accountIdentity(account)
        val alias = "altamam_attendance_baseline_v1_$identity"
        val file = File(folder,"$identity.baseline")
        val marker = File(base,"acceptance-restart-$runId.txt")
        val suffixes = listOf(".baseline",".baseline.lock",".provision.lock")
        fun keys() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val factory = K(context)
        val approval = Approval(context)
        if (phase == "prepare") {
            check(!slot.exists() && !keys().containsAlias(Approval.ALIAS))
            check(!keys().containsAlias(alias) && !marker.exists())
            check(suffixes.none { File(folder,identity+it).exists() })
            check(approval.inspectPlan(scope,plan){} == Approval.LocalState.EMPTY)
            approval.initializePlan(scope,plan){}
            factory.openBaseline(account,true).use {
                check(it.persist(remote){true})
                check(it.read(key)?.revision == "7")
            }
            check(keys().getKey(Approval.ALIAS,null)?.encoded == null && keys().containsAlias(Approval.ALIAS))
            check(keys().getKey(alias,null)?.encoded == null && keys().containsAlias(alias))
            check(marker.createNewFile())
            FileOutputStream(marker).use { stream ->
                stream.write(Process.myPid().toString().toByteArray(Charsets.US_ASCII))
                stream.fd.sync()
            }
            // Leave only these disposable test fixtures for the second process.
            return
        }
        check(marker.isFile && marker.length() in 1L..12L)
        val priorPid = marker.readText(Charsets.US_ASCII).toInt()
        check(priorPid > 0 && priorPid != Process.myPid())
        check(slot.isDirectory && file.isFile && keys().containsAlias(Approval.ALIAS) && keys().containsAlias(alias))
        try {
            check(approval.inspectPlan(scope,plan){} == Approval.LocalState.MATCHING)
            approval.requireApprovedPlan(scope,plan){}
            check(runCatching { approval.initializePlan(scope,plan){} }.isFailure)
            factory.openBaseline(account,false).use {
                check(it.read(key)?.revision == "7")
                check(it.read(key)?.observation?.content == content)
                check(!it.persist(P.Remote(P.Observation(key,content),"6")){true})
            }
            check(runCatching { factory.openBaseline(account,true).close() }.isFailure)
            check(keys().getKey(Approval.ALIAS,null)?.encoded == null && keys().containsAlias(Approval.ALIAS))
            check(keys().getKey(alias,null)?.encoded == null && keys().containsAlias(alias))
        } finally {
            // Only after the matching run marker and independent process are verified.
            keys().deleteEntry(Approval.ALIAS)
            keys().deleteEntry(alias)
            check(slot.deleteRecursively())
            suffixes.forEach { suffix ->
                val artifact = File(folder,identity+suffix)
                check(!artifact.exists() || artifact.delete())
            }
            check(marker.delete())
        }
    }
}
