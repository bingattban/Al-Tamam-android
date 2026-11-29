package com.altamam.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.altamam.app.R
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.altamam.app.ui.compose.*

import androidx.lifecycle.ViewModelProvider
import com.altamam.app.ui.state.*
import android.os.Bundle

/**
 * Audit log: read-only except explicit, reauthenticated root deletion.
 */
class AuditLogActivity : BaseAuthActivity() {

    private lateinit var model: AuditLogViewModel
    private fun ownerNow(): Pair<String, Long>? = if (verifySessionOrRedirect()) activeUser?.let { it.sessionOwnerId to it.authVersion } else null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        val user = activeUser ?: return
        model = ViewModelProvider(this)[AuditLogViewModel::class.java]
        model.openView(user)

        setContentView(ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { AlTamamTheme { AuditScreen(); DeleteDialog(); MessageDialogs() } }
        })
        model.search("", ownerNow())?.let(::loadTable)
    }

    @Composable
    private fun AuditScreen() {
        val state by model.state.collectAsState()
        val canDelete = state.canDelete
        val loading = state.loading
        val deleting = state.deleting
        val logs = state.logs
        val error = state.error
        TamamScreen("سجل العمليات", if (canDelete) "حذف السجل متاح للإدارة العامة فقط" else "سجل محفوظ للقراءة فقط") {
            TamamSectionHeader("البحث في العمليات", iconRes = R.drawable.ic_tamam_search)
            OutlinedTextField(state.searchQuery, { model.search(it, ownerNow())?.let(::loadTable) }, enabled = state.deletion == null && !deleting, label = { Text("بحث في سجل العمليات") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            if (state.searchQuery.isNotEmpty()) {
                TextButton(onClick = { model.search("", ownerNow())?.let(::loadTable) }, enabled = state.deletion == null && !deleting, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("مسح البحث") }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (!loading) TextButton(onClick = { model.search(state.searchQuery, ownerNow())?.let(::loadTable) }, enabled = state.deletion == null && !deleting, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight)) { Text(if (error != null) "إعادة المحاولة" else "تحديث السجل") }
            if (!loading && error == null) TamamSectionHeader("العمليات المعروضة: ${logs.size}", iconRes = R.drawable.ic_tamam_history)
            if (!loading && error == null && logs.size >= 300) Text("يعرض أحدث 300 نتيجة فقط؛ استخدم البحث لتضييق النتائج.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (!loading && error == null && logs.isEmpty()) Text("لا توجد عمليات مطابقة", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TamamRosterTable(if (loading) emptyList() else logs, listOf("الرقم" to 56, "اسم العملية" to 140, "منفذ العملية" to 128,
                "المنفذ عليه" to 160, "التاريخ والوقت" to 144, "التفاصيل قبل" to 180, "التفاصيل بعد" to 180,
                "عرض" to 76) + (if (canDelete) listOf("حذف" to 76) else emptyList()), Modifier.weight(1f), key = { it.id }) { _, entry ->
                TamamRosterCell(entry.id.toString(), 56)
                TamamRosterCell(entry.actionName, 140)
                TamamRosterCell(entry.actorName, 128)
                TamamRosterCell(entry.targetDisplay, 160)
                TamamRosterCell(entry.createdAt, 144)
                TamamRosterCell(entry.beforeDetails, 180, maxLines = 3)
                TamamRosterCell(entry.afterDetails, 180, maxLines = 3)
                Box(Modifier.width(76.dp)) {
                    TextButton(enabled = !loading && !deleting && state.deletion == null, onClick = {
                        showMessage("تفاصيل العملية ${entry.id}", "اسم العملية: ${entry.actionName}\nمنفذ العملية: ${entry.actorName}\nالمنفذ عليه: ${entry.targetDisplay}\nالتاريخ والوقت: ${entry.createdAt}\n\nالتفاصيل قبل:\n${entry.beforeDetails}\n\nالتفاصيل بعد:\n${entry.afterDetails}")
                    }) { Text("التفاصيل") }
                }
                if (canDelete) Box(Modifier.width(76.dp)) {
                    TextButton(enabled = !loading && !deleting, onClick = { model.requestDeletion(entry, ownerNow()) }) {
                        Text("حذف", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }

    @Composable
    private fun DeleteDialog() {
        val state by model.state.collectAsState()
        val request = state.deletion ?: return
        val entry = request.entry
        val deleting = state.deleting
        val failure = state.deletionError
        var password by remember(request) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { model.cancelDeletion(request) },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            shape = MaterialTheme.shapes.large,
            title = { Text("حذف سجل العملية ${entry.id}") },
            text = { Column(Modifier.heightIn(max = TamamDesignTokens.dialogTextMaxHeight).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                TamamBanner("حذف نهائي", "سيحذف السجل المحدد، ويسجل النظام عملية الحذف. لا يمكن التراجع عن الحذف من سجل العمليات.", tone = TamamBannerTone.DANGER)
                OutlinedTextField(password, { password = it }, label = { Text("كلمة مرور حسابك الحالي") },
                    singleLine = true, enabled = !deleting, visualTransformation = PasswordVisualTransformation())
                failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            } },
            confirmButton = { TextButton(enabled = password.isNotEmpty() && !deleting, onClick = {
                val token = model.beginDeletion(request, ownerNow(), password.isNotEmpty()) ?: return@TextButton
                val currentPassword = password
                password = ""
                runAuthorizedTask(task = { repo.deleteAuditLog(entry.id, currentPassword) }, onResult = { result ->
                    model.finishDeletion(token, result)?.let(::loadTable)
                })
            }) { Text("تأكيد الحذف", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(enabled = !deleting, onClick = { model.cancelDeletion(request) }) { Text("إلغاء") } }
        )
    }

    private fun loadTable(request: AuditLoad) {
        runAuthorizedTask(task = { repo.listAuditLogs(request.query) }, onResult = { result ->
            model.finishLoad(request, result)?.let(::loadTable)
        })
    }

    override fun onDestroy() {
        if (::model.isInitialized) model.clearView()
        super.onDestroy()
    }
}
