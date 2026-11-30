package com.altamam.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import com.altamam.app.ui.compose.*

import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.ViewModelProvider
import com.altamam.app.ui.state.ExcelImportViewModel
import com.altamam.app.ui.state.ImportConfirmation
import com.altamam.app.ui.state.ImportPhase
import com.altamam.app.model.DomainException
import com.altamam.app.util.ExcelHelper
import com.altamam.app.util.ExcelReadException
import com.altamam.app.util.AppDiagnostics
import com.altamam.app.util.AppDiagnostics.Operation
import com.altamam.app.util.GuardedFileTransfer

/**
 * Section 6.3: Two-Stage Excel (.xlsx) Import — Stage 1 Preview & Diagnostics -> Stage 2 Confirm.
 */
class ExcelImportActivity : BaseAuthActivity() {

    private lateinit var model: ExcelImportViewModel
    @Volatile private var importScreenClosed = false
    private fun currentOwner() = activeUser?.let { it.sessionOwnerId to it.authVersion }

    private val pickExcelLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (!::model.isInitialized) return@registerForActivityResult
        if (uri == null) { model.cancelPicker(); return@registerForActivityResult }
        if (!verifySessionOrRedirect()) return@registerForActivityResult
        val request = model.beginRead(currentOwner()) ?: return@registerForActivityResult
        val owner = request.owner
        runAuthorizedTask(task = {
            AppDiagnostics.track(Operation.IMPORT_PREVIEW) {
                val checkAccess: () -> Unit = {
                    if (importScreenClosed) throw DomainException("أغلقت شاشة الاستيراد")
                    val current = repo.requireActiveSession()
                    check(current.sessionOwnerId == owner.first && current.authVersion == owner.second) { "تغيرت الجلسة؛ أعد اختيار الملف" }
                }
                checkAccess()
                val rawRows = contentResolver.openInputStream(uri)?.use { input ->
                    ExcelHelper.readXlsxRows(GuardedFileTransfer.guardedInput(input, checkAccess).buffered(64 * 1024), checkAccess)
                } ?: throw DomainException("تعذر فتح الملف")
                checkAccess()
                repo.previewExcelImport(rawRows)
            }
        }, onResult = { result ->
            if (!model.finishRead(request, result)) return@runAuthorizedTask
            result.onSuccess {
                if (model.state.value.preview == null) showMessage("تغيرت الجلسة", "أعد اختيار الملف", positive = "حسناً")
            }.onFailure { e ->
                showMessage("خطأ في قراءة ملف Excel", if (e is ExcelReadException || e is DomainException) (e.message ?: "تعذر إتمام العملية") else "تعذر قراءة الملف؛ تأكد من صلاحية الوصول وصيغة .xlsx", positive = "حسناً")
            }
        })
    }

    private fun chooseFile() {
        if (!verifySessionOrRedirect() || !model.beginPicker(currentOwner())) return
        try {
            pickExcelLauncher.launch(arrayOf("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "application/octet-stream", "*/*"))
        } catch (e: Exception) {
            model.cancelPicker()
            showMessage("خطأ في اختيار الملف", "تعذر فتح منتقي الملفات", positive = "حسناً")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        val user = activeUser ?: return
        model = ViewModelProvider(this)[ExcelImportViewModel::class.java]
        model.openView(user)

        setContentView(ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { AlTamamTheme { ImportScreen(); MessageDialogs() } }
        })
    }

    @Composable
    private fun ImportScreen() {
        val state by model.state.collectAsState()
        val p = state.preview
        TamamScreen("استيراد كشف Excel", "معاينة قبل اعتماد الأسماء") {
            // Keep the file controls in the same scroll container as the preview.
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                item { TamamCard {
                    Text("الرقم | الرقم (ع) | الرتبة | الاسم | الشفت")
                    Text("صيغة .xlsx — قيمة الرقم التسلسلي اختيارية.", style = MaterialTheme.typography.bodySmall)
                    Button(onClick = { chooseFile() }, enabled = !state.busy, modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("١. اختيار ملف Excel") }
                    if (p != null && p.validNewRows.isNotEmpty()) Button(onClick = { confirmImport() }, enabled = !state.busy, modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("٢. تأكيد الاستيراد") }
                } }
                if (state.phase == ImportPhase.READING || state.phase == ImportPhase.COMMITTING) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                if (p != null) {
                    item { TamamCard {
                        Text("ملخص المعاينة", style = MaterialTheme.typography.titleMedium)
                        Text("إجمالي الصفوف: ${p.totalRows} | صالحة: ${p.validNewRows.size} | مرفوضة: ${p.rejectedRows.size}")
                        Text("رقم إداري محجوز: ${p.rejectedRows.count { it.rejectionReason?.contains("محجوز") == true }} | مكرر داخل الملف: ${p.rejectedRows.count { it.rejectionReason?.contains("مكرر داخل ملف") == true }}")
                        Text("شفتات غير معروفة: ${p.unknownShiftRows.size} | تحذيرات: ${p.warningRows.size}")
                    } }
                    item { Text("الصفوف الجديدة المقترحة", style = MaterialTheme.typography.titleMedium) }
                    items(p.validNewRows) { row -> TamamCard {
                        Text("صف ${row.excelRowNumber}: ${row.fullName}", style = MaterialTheme.typography.titleMedium)
                        Text("${row.employeeCode} | ${row.rank} | ${row.shiftName}")
                        if (row.isUnknownShift) Text("شفت غير معروف؛ سيُحفظ اسمه الأصلي ويُسند إلى غير محدد")
                        if (row.duplicateNameWarning) Text("تطابق اسم — يلزم التدقيق", color = MaterialTheme.colorScheme.error)
                    } }
                    if (p.rejectedRows.isNotEmpty()) item { Text("الصفوف المرفوضة", style = MaterialTheme.typography.titleMedium) }
                    items(p.rejectedRows) { row -> TamamCard {
                        Text("صف ${row.excelRowNumber}: ${row.employeeCode} — ${row.fullName}")
                        Text(row.rejectionReason.orEmpty(), color = MaterialTheme.colorScheme.error)
                    } }
                    if (p.unknownShiftRows.isNotEmpty()) item { Text("شفتات غير مسجلة — للمراجعة", style = MaterialTheme.typography.titleMedium) }
                    items(p.unknownShiftRows) { row -> Text("صف ${row.excelRowNumber}: ${row.fullName} — ${row.shiftName}") }
                    if (p.warningRows.isNotEmpty()) item { Text("تحذيرات للمراجعة", style = MaterialTheme.typography.titleMedium) }
                    items(p.warningRows) { row -> TamamCard {
                        Text("صف ${row.excelRowNumber}: ${row.fullName}")
                        if (row.duplicateNameWarning) Text("تطابق اسم مع سجل موجود")
                        if (row.nonQuadrupleNameWarning) Text("الاسم أقل من رباعي")
                    } }
                }
            }
        }
    }

    private fun confirmImport() {
        if (!verifySessionOrRedirect()) return
        val request = model.beginConfirmation(currentOwner()) ?: return
        val preview = request.preview
        val riskyNames = preview.validNewRows.count { it.duplicateNameWarning }
        showMessage("تأكيد استيراد الأسماء الجديدة فقط", "ستستورد ${preview.validNewRows.size} صفوف جديدة، وستُستبعد ${preview.rejectedRows.size} صفوف متعارضة/غير صالحة." +
                    "\nيوجد $riskyNames تطابق اسم يتطلب التأكد أنه فرد مختلف." +
                    "\nوسيُحفظ اسم الشفت الأصلي لـ ${preview.unknownShiftRows.size} صفوف غير معروفة." +
                    "\n\nهل راجعت الأسماء والتعارضات وتوافق على استيراد الصالح فقط؟"
            ,
            positive = "أوافق على استيراد الصالح فقط", negative = "إلغاء",
            onCancel = { model.cancelConfirmation(request) }) { commitPreviewInBackground(request) }
    }

    private fun commitPreviewInBackground(request: ImportConfirmation) {
        if (!verifySessionOrRedirect() || !model.beginCommit(request, currentOwner())) {
            model.cancelConfirmation(request)
            return
        }
        val owner = request.owner
        val preview = request.preview
        runAuthorizedTask(task = {
            AppDiagnostics.track(Operation.IMPORT_COMMIT) {
                val current = repo.requireActiveSession()
                check(current.sessionOwnerId == owner.first && current.authVersion == owner.second) { "تغيرت الجلسة؛ أعد المعاينة" }
                repo.commitExcelImport(preview)
            }
        }, onResult = { result ->
            if (!model.finishCommit(request, result.isSuccess)) return@runAuthorizedTask
            result.onSuccess { res ->
                showMessage("نتيجة الاستيراد", buildString {
                    append("تم استيراد ${res.importedCount} فردا بنجاح.\n")
                    append("الصفوف المرفوضة بعد المعاينة: ${res.rejectedCount}\n")
                    append("المسندون لشفت غير محدد: ${res.unknownShiftAssignedCount}\n")
                    append("التحذيرات: ${res.warningsCount}")
                    if (res.details.isNotEmpty()) append("\n${res.details.joinToString("\n")}")
                }, positive = "حسنا")
            }.onFailure { e ->
                showMessage("فشل الاستيراد — لم تُعتمد دفعة جديدة", if (e is DomainException) (e.message ?: "تعذر إتمام العملية") else "تعذر حفظ الصفوف؛ لم يتم اعتماد الدفعة. راجع الملف ثم أعد المعاينة", positive = "حسنا")
            }
        })
    }

    override fun onDestroy() {
        importScreenClosed = true
        if (::model.isInitialized) model.clearView()
        super.onDestroy()
    }
}
