package com.altamam.app.data.local

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** One offline approval slot per installation, outside app backup. The scope must be
 * independently supplied by the future administrative entry point, never inferred
 * from the candidate. No session authorization, key deletion, recovery or network I/O.
 * A failed provisioning attempt consumes the slot once its directory is created.
 * Neither directory loss nor alias loss alone permits replacement. Simultaneous loss
 * of all local anchors (e.g. app data/keystore reset) cannot be detected locally. */
internal class MigrationApprovalKeyStore private constructor(
    private val root: File, private val keys: KeyBackend, private val trustedContextPath: Boolean = false
) {
    constructor(context: Context) : this(context.noBackupFilesDir, AndroidKeys, true)

    internal interface KeyBackend {
        fun exists(alias: String): Boolean
        fun create(alias: String): SecretKey
        fun load(alias: String): SecretKey?
    }

    private fun rootPath() = resolveRoot(root, trustedContextPath)

    private fun checkScope(expected: MigrationIdentityMap.Scope, plan: MigrationCalendarPreview.Plan) {
        check(expected == plan.source.review.identity.scope)
    }

    /** Explicit initial approval only. Atomic directory creation elects a single
     * provisioner across processes. Never remove the directory or alias on failure. */
    fun initializePlan(expected: MigrationIdentityMap.Scope, plan: MigrationCalendarPreview.Plan,
                       checkpoint: () -> Unit) = guarded {
        at(MigrationApprovalStore.Failure.SCOPE) { checkScope(expected, plan); checkpoint() }
        val base = at(MigrationApprovalStore.Failure.ROOT) { rootPath() }
        val folder = base.resolve(DIRECTORY)
        at(MigrationApprovalStore.Failure.ALIAS) { check(!keys.exists(ALIAS)) }
        at(MigrationApprovalStore.Failure.SLOT) { Files.createDirectory(folder) }
        at(MigrationApprovalStore.Failure.DIRECTORY_SYNC) {
            FileChannel.open(base, StandardOpenOption.READ).use { it.force(true) }
        }
        checkpoint()
        val key = at(MigrationApprovalStore.Failure.KEY_PROVIDER) {
            check(!keys.exists(ALIAS))
            keys.create(ALIAS).also { check(keys.exists(ALIAS) && it.algorithm == "AES") }
        }
        MigrationApprovalStore(folder.toFile(), key).initializePlan(plan, checkpoint)
    }

    /** Verification is never a provisioning operation. No creation on missing state. */
    fun requireApprovedPlan(expected: MigrationIdentityMap.Scope, plan: MigrationCalendarPreview.Plan,
                            checkpoint: () -> Unit) = guarded {
        checkScope(expected, plan)
        checkpoint()
        val folder = rootPath().resolve(DIRECTORY)
        check(Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS))
        check(keys.exists(ALIAS))
        val key = checkNotNull(keys.load(ALIAS))
        check(key.algorithm == "AES")
        MigrationApprovalStore(folder.toFile(), key).requireApprovedPlan(plan, checkpoint)
    }

    enum class LocalState { EMPTY, MATCHING, INVALID_OR_INCOMPLETE }

    /** Read-only classification. EMPTY is not proof of a new installation. No key or
     * file is generated; permission/provider errors are conservatively classified invalid.
     * A concurrent change may invalidate this observation: never use it as a write permit. */
    fun inspectPlan(expected: MigrationIdentityMap.Scope, plan: MigrationCalendarPreview.Plan,
                    checkpoint: () -> Unit): LocalState = try {
        checkScope(expected, plan); checkpoint()
        val folder = rootPath().resolve(DIRECTORY)
        val alias = keys.exists(ALIAS)
        val result = if (Files.notExists(folder, LinkOption.NOFOLLOW_LINKS) && !alias) LocalState.EMPTY
            else if (Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS) && alias) {
                requireApprovedPlan(expected, plan, checkpoint); LocalState.MATCHING
            } else LocalState.INVALID_OR_INCOMPLETE
        checkpoint(); result
    } catch (_: Exception) { LocalState.INVALID_OR_INCOMPLETE }

    private object AndroidKeys : KeyBackend {
        private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        override fun exists(alias: String) = store().containsAlias(alias)
        override fun load(alias: String) = store().getKey(alias, null) as? SecretKey
        override fun create(alias: String): SecretKey {
            check(!exists(alias))
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true).build())
            }.generateKey()
        }
    }

    companion object {
        internal const val DIRECTORY = "migration_approval_slot_v1"
        internal const val ALIAS = "altamam_migration_approval_slot_v1"
        internal fun forTest(root: File, keys: KeyBackend) = MigrationApprovalKeyStore(root, keys)
        // Context is the sole source of a trusted Android parent alias (e.g. /data/user/0).
        // Never accept a symbolic link at the slot root itself or relax caller-supplied paths.
        internal fun resolveRoot(root: File, trustedContextPath: Boolean): java.nio.file.Path {
            val absolute = root.absoluteFile
            check(Files.isDirectory(absolute.toPath(), LinkOption.NOFOLLOW_LINKS))
            val canonical = absolute.canonicalFile
            check(absolute == canonical || (trustedContextPath &&
                canonical == File(checkNotNull(absolute.parentFile).canonicalFile, absolute.name)))
            check(Files.isDirectory(canonical.toPath(), LinkOption.NOFOLLOW_LINKS))
            return canonical.toPath()
        }
        private inline fun <T> at(stage: MigrationApprovalStore.Failure, block: () -> T): T = try { block() }
            catch (e: MigrationApprovalStore.Rejected) { throw e }
            catch (_: Exception) { throw MigrationApprovalStore.Rejected(stage) }
        private inline fun <T> guarded(block: () -> T): T = at(MigrationApprovalStore.Failure.GENERAL, block)
    }
}
