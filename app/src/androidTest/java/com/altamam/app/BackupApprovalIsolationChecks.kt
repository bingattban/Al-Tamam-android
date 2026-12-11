package com.altamam.app

import android.content.Context
import com.altamam.app.data.local.MigrationApprovalKeyStore as Approval
import com.altamam.app.security.AttendanceSyncPreflight as P
import com.altamam.app.security.AttendanceSyncQueue as Q
import com.altamam.app.security.SyncQueueKeyStore as K
import com.altamam.app.security.SecurityUtils
import java.io.File
import java.security.KeyStore
import java.time.LocalDate
import java.util.UUID

/** Exercise the actual repository backup/restore callbacks on the isolated
 * acceptance APK. Device-bound evidence must remain separate from portable data.
 */
internal object BackupApprovalIsolationChecks {
    fun run(context: Context, passphrase: String,
            create: () -> ByteArray, verify: (ByteArray) -> Unit,
            restore: (ByteArray) -> Unit) {
        check(context.packageName == "com.altamam.app.acceptance")
        val root = context.noBackupFilesDir.canonicalFile
        val slot = File(root, Approval.DIRECTORY)
        val approvalFile = File(slot, "migration-approval.v1")
        val folder = File(root,"attendance_baselines")
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        check(!java.nio.file.Files.exists(slot.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS))
        check(!keys.containsAlias(Approval.ALIAS))
        val org = UUID.randomUUID()
        val accounts = listOf(Q.AccountScope(org,UUID.randomUUID()),Q.AccountScope(org,UUID.randomUUID()))
        val identities = accounts.map { K.accountIdentity(it) }
        val aliases = identities.map { "altamam_attendance_baseline_v1_$it" }
        val files = identities.map { File(folder,"$it.baseline") }
        val suffixes = listOf(".baseline",".baseline.lock",".provision.lock")
        check(aliases.none { keys.containsAlias(it) })
        check(identities.none { id -> suffixes.any { File(folder,id+it).exists() } })
        val key = P.Key(org,UUID.randomUUID(),LocalDate.of(2026,12,10))
        val status = UUID.randomUUID()
        val content = P.statusDigest(status)
        val exact = P.Remote(P.Observation(key,content),"3")
        val factory = K(context)
        try {
            MigrationApprovalKeyChecks.run(context,"prepare")
            for(account in accounts) factory.openBaseline(account,true).use {
                check(it.persist(exact){true})
            }
            val approvalBytes = approvalFile.readBytes()
            val baselineBytes = files.map { it.readBytes() }
            val backup = create()
            try {
                verify(backup)
                // The portable payload cannot carry our unrelated synthetic
                // cloud identities or their device-bound storage identifiers.
                val plaintext = SecurityUtils.decryptBackup(backup,passphrase)
                for(marker in listOf(org.toString(),key.employeeId.toString(),status.toString(),
                    Approval.DIRECTORY,Approval.ALIAS,"attendance_baselines") + identities + aliases) {
                    check(!plaintext.contains(marker))
                }
                check(approvalFile.readBytes().contentEquals(approvalBytes))
                check(files.indices.all { files[it].readBytes().contentEquals(baselineBytes[it]) })
                // Simulate loss of only the second disposable account key.
                keys.deleteEntry(aliases[1])
                check(!keys.containsAlias(aliases[1]))
                restore(backup)
                check(approvalFile.readBytes().contentEquals(approvalBytes))
                check(files.indices.all { files[it].readBytes().contentEquals(baselineBytes[it]) })
                check(keys.getKey(Approval.ALIAS,null)?.let { it.algorithm=="AES" && it.encoded==null }==true)
                K(context).openBaseline(accounts[0],false).use {
                    check(it.read(key)?.revision=="3" && it.read(key)?.observation?.content==content)
                }
                check(!keys.containsAlias(aliases[1]))
                check(runCatching { K(context).openBaseline(accounts[1],false).close() }.isFailure)
                check(runCatching { K(context).openBaseline(accounts[1],true).close() }.isFailure)
                check(files[1].readBytes().contentEquals(baselineBytes[1]))
                MigrationApprovalKeyChecks.run(context,"verify")
            } finally { backup.fill(0) }
        } finally {
            if(keys.containsAlias(Approval.ALIAS)) keys.deleteEntry(Approval.ALIAS)
            check(!slot.exists() || slot.deleteRecursively())
            aliases.forEach { if(keys.containsAlias(it)) keys.deleteEntry(it) }
            identities.forEach { id -> suffixes.forEach { suffix ->
                val file = File(folder,id+suffix)
                check(!file.exists() || file.delete())
            } }
        }
    }
}
