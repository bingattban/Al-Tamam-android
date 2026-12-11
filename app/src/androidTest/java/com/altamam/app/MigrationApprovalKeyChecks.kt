package com.altamam.app

import android.content.Context
import com.altamam.app.data.local.MigrationFieldProjection as F
import com.altamam.app.data.local.MigrationIntegratedReview as G
import com.altamam.app.data.local.MigrationIdentityMap as M
import com.altamam.app.data.local.MigrationSourceSnapshot as S
import com.altamam.app.data.local.MigrationApprovalKeyStore as K
import com.altamam.app.data.local.MigrationApprovalStore as Store
import com.altamam.app.data.local.MigrationCalendarPreview as C
import java.time.LocalDate
import java.util.UUID
import java.security.KeyStore

/** Called only by FoundationInstrumentation after its isolated APK identity check. */
internal object MigrationApprovalKeyChecks {
    private val defaultScope=M.Scope(UUID(1,2),UUID(3,4))
    private fun plan(scope: M.Scope = defaultScope, id: UUID = UUID(5,6)): C.Plan {
        val columns=S.projectionColumns()
        fun row(t:String,vararg f:Pair<String,Any?>)=S.Row(columns.getValue(t).associateWith{"original"}+f)
        val source=S.Snapshot(columns.keys.associateWith{t->when(t){
            "shifts"->listOf(row(t,"id" to "sh","is_default_unassigned" to 1L))
            "statuses"->listOf(row(t,"id" to "st","is_system" to 1L,"is_smart_pending" to 0L,"is_archived" to 0L,"sort_order" to -5L,"color_hex" to "#123456","text_color_hex" to "#123456"))
            "employees"->listOf(row(t,"id" to "0007","shift_id" to "sh","employee_code" to "00007","joined_date" to "2024-01-01","is_active" to 1L,"removed_date" to null,"imported_unknown_shift_name" to "قديم","version" to 9L))
            "employee_code_registry"->listOf(row(t,"employee_code" to "00007","employee_id" to "0007","registered_at" to "2024-01-01 03:00:00+03:00"))
            "employee_membership_periods"->listOf(row(t,"employee_id" to "0007","start_date" to "2024-01-01","end_date" to null))
            "users"->listOf(row(t,"id" to "local-user","username" to "Example","full_name" to "اسم رباعي","role" to "super_admin","linked_employee_id" to null,"is_active" to 1L,"is_protected_root" to 1L))
            "system_meta"->listOf(row(t,"meta_key" to "dataset_kind","meta_value" to "DEMO_LOCAL_ONLY"),row(t,"meta_key" to "last_rollover_date","meta_value" to "2026-11-29"),row(t,"meta_key" to "audit_deleted_sha256:"+"a".repeat(64),"meta_value" to "2"))
            else->emptyList()
        }})
        val bindings = listOf(F.AccountBinding("local-user", UUID(7,8), "super_admin", true, null, null))
        return C.reviewPlan(G.approve(scope,source){},source,id,bindings,
            emptyMap(),emptySet(),LocalDate.parse("2026-11-30")){}

    }

    /** Separate instrumentation invocations use exactly the same synthetic
     * plan and a fresh installation slot. No production approval is touched.
     */
    fun restartProbe(context: Context, nonce: UUID, prepare: Boolean) {
        check(context.packageName=="com.altamam.app.acceptance")
        val scope=M.Scope(nonce,UUID(3,4))
        val p=plan(scope,nonce)
        val folder=context.noBackupFilesDir.resolve(K.DIRECTORY)
        val keys=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val factory=K(context)
        if (prepare) {
            check(!java.nio.file.Files.exists(folder.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS))
            check(!keys.containsAlias(K.ALIAS))
            factory.initializePlan(scope,p){}
            factory.requireApprovedPlan(scope,p){}
        } else {
            factory.requireApprovedPlan(scope,p){}
            check(factory.inspectPlan(scope,p){}==K.LocalState.MATCHING)
            check(keys.getKey(K.ALIAS,null)?.let{it.algorithm=="AES" && it.encoded==null}==true)
            check(runCatching{factory.requireApprovedPlan(scope,plan(scope,UUID(9,10))) {}}.exceptionOrNull() is Store.Rejected)
            // Cleanup only after the exact synthetic plan has been verified.
            keys.deleteEntry(K.ALIAS)
            check(folder.deleteRecursively())
        }
    }

    fun run(context: Context) {
        val scope=defaultScope
        val p = plan()
        val folder = context.noBackupFilesDir.resolve(K.DIRECTORY)
        fun keys() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        // Never touch a pre-existing slot or key, even in the acceptance APK.
        check(!java.nio.file.Files.exists(folder.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        check(!keys().containsAlias(K.ALIAS))
        fun reject(action: () -> Unit) { check(runCatching(action).exceptionOrNull() is Store.Rejected) }
        val factory = K(context)
        try {
            reject { factory.requireApprovedPlan(scope,p){} }
            check(!folder.exists() && !keys().containsAlias(K.ALIAS))
            factory.initializePlan(scope,p){}
            check(keys().getKey(K.ALIAS,null)?.let { it.algorithm == "AES" && it.encoded == null } == true)
            K(context).requireApprovedPlan(scope,plan()){}
            reject { factory.initializePlan(scope,p){} }
            reject { factory.requireApprovedPlan(scope,plan(id=UUID(9,10))){} }
            // Real Android filesystem: incomplete encrypted publication cannot be
            // accepted or replaced. Restore the synthetic bytes only for the next probe.
            val record = folder.resolve("migration-approval.v1")
            val original = record.readBytes()
            check(original.size == 65)
            val incomplete = original.copyOf(64)
            record.writeBytes(incomplete)
            reject { K(context).requireApprovedPlan(scope,p){} }
            reject { K(context).initializePlan(scope,p){} }
            check(record.readBytes().contentEquals(incomplete))
            record.writeBytes(original)
            K(context).requireApprovedPlan(scope,p){}

            // Missing file with a surviving key must never be treated as fresh.
            check(record.delete())
            check(K(context).inspectPlan(scope,p){} == K.LocalState.INVALID_OR_INCOMPLETE)
            reject { K(context).requireApprovedPlan(scope,p){} }
            reject { K(context).initializePlan(scope,p){} }
            check(!record.exists() && keys().containsAlias(K.ALIAS))
            record.writeBytes(original)
            // A separately pinned but different source cannot approve this record.
            reject { K(context).requireApprovedPlan(scope.copy(sourceLineage=UUID(91,92)),p){} }
            val altered = original.copyOf()
            altered[altered.lastIndex]=(altered.last().toInt() xor 1).toByte()
            record.writeBytes(altered)
            reject { K(context).requireApprovedPlan(scope,p){} }
            check(record.readBytes().contentEquals(altered))
            record.writeBytes(original)
            check(K(context).inspectPlan(scope,p){} == K.LocalState.MATCHING)
            keys().deleteEntry(K.ALIAS) // simulate loss in isolated test only
            reject { K(context).requireApprovedPlan(scope,p){} }
            reject { K(context).initializePlan(scope,p){} }
            check(!keys().containsAlias(K.ALIAS))
        } finally {
            // Both were absent before the disposable test; production has no delete path.
            if (keys().containsAlias(K.ALIAS)) keys().deleteEntry(K.ALIAS)
            check(!folder.exists() || folder.deleteRecursively())
        }
    }
}
