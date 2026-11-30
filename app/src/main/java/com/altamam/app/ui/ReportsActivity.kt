package com.altamam.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import com.altamam.app.ui.compose.*
import com.altamam.app.R

import com.altamam.app.model.DomainException
import com.altamam.app.model.UserFacingErrors
import androidx.compose.foundation.Image
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileOutputStream
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.ViewModelProvider
import com.altamam.app.ui.state.ReportsViewModel
import com.altamam.app.ui.state.PdfSnapshot
import com.altamam.app.model.EmployeePeriodReport
import com.altamam.app.util.ExportPresentation
import com.altamam.app.util.PdfReportExporter
import com.altamam.app.util.UiHelper
import com.altamam.app.util.AppDiagnostics
import com.altamam.app.util.AppDiagnostics.Operation
import com.altamam.app.util.GuardedFileTransfer
import com.altamam.app.util.LifecycleTaskQueue

/**
 * Sections 6.4 & 15: Multi-Employee Reports, In-App Preview & Arabic RTL PDF Export (with Cairo/Tajawal TTF).
 */
class ReportsActivity : BaseAuthActivity() {

    private lateinit var model: ReportsViewModel
    private val previewTasks = LifecycleTaskQueue()
    @Volatile private var fileScreenClosed = false
    private var pendingPdf: PdfSnapshot? = null
    private var pdfExportBusy by mutableStateOf(false)
    private var pdfPreviewBusy by mutableStateOf(false)
    private data class RenderedPdf(val file: File, val snapshot: PdfSnapshot, val count: Int)
    // Worker-visible identity of the currently open preview; Compose state stays on the main thread.
    @Volatile private var pagePreviewOwner: RenderedPdf? = null
    private var renderedPdf by mutableStateOf<RenderedPdf?>(null)
    private var pageBitmap by mutableStateOf<Bitmap?>(null)
    private var pageIndex by mutableStateOf(0)
    private var requestedPageIndex = 0
    private var pageBusy by mutableStateOf(false)
    private var pageError by mutableStateOf("")
    private fun ownerValid(snapshot: PdfSnapshot): Boolean = verifySessionOrRedirect() &&
        activeUser?.let { it.sessionOwnerId == snapshot.userId && it.authVersion == snapshot.authVersion } == true


    // Shared by generation, preview and publication; never touch Activity UI from workers.
    private fun requirePdfAccess(snapshot: PdfSnapshot): com.altamam.app.model.UserAccount {
        if (fileScreenClosed) throw DomainException("أغلقت شاشة التقارير")
        val current = repo.requireActiveSession()
        if (current.sessionOwnerId != snapshot.userId || current.authVersion != snapshot.authVersion) {
            throw DomainException("تغيرت جلسة المستخدم؛ أعد إنشاء التقرير")
        }
        return current
    }

    private val exportPdfLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri ->
        val snapshot = pendingPdf
        pendingPdf = null
        if (uri == null || snapshot == null) return@registerForActivityResult
        if (!ownerValid(snapshot)) return@registerForActivityResult
        pdfExportBusy = true
        runAuthorizedTask(task = {
            AppDiagnostics.track(Operation.PDF_EXPORT) {
                val user = requirePdfAccess(snapshot)
                val checkAccess: () -> Unit = { requirePdfAccess(snapshot); Unit }
                GuardedFileTransfer.staged(cacheDir, ".pdf", checkAccess, generate = { tmp ->
                    FileOutputStream(tmp).use { PdfReportExporter.exportReportsToPdf(this, it, snapshot.reports, user.fullName, checkAccess) }
                }, publish = { tmp ->
                    checkAccess()
                    val stream = contentResolver.openOutputStream(uri, "wt")
                        ?: throw DomainException("تعذر فتح ملف PDF المختار للكتابة")
                    stream.use { out -> tmp.inputStream().use { GuardedFileTransfer.copy(it, out, checkAccess) } }
                })
            }
        }, onResult = { result ->
            pdfExportBusy = false
            result.onSuccess { UiHelper.showNotice(this, "تم تصدير تقرير PDF العربي بنجاح", playSound = true) }
                .onFailure { UiHelper.showNotice(this, UserFacingErrors.message(it, "فشل تصدير PDF؛ يرجى إعادة المحاولة")) }
        })
    }

    private fun launchPdfExport(snapshot: PdfSnapshot) {
        val reports = snapshot.reports
        if (reports.isEmpty() || pendingPdf != null || pdfExportBusy || !ownerValid(snapshot)) return
        pendingPdf = snapshot
        try {
            exportPdfLauncher.launch(ExportPresentation.reportFileName(reports))
        } catch (e: Exception) {
            pendingPdf = null
            UiHelper.showNotice(this, UserFacingErrors.message(e, "تعذر فتح منتقي الملفات"))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return

        val user = activeUser ?: return
        model = ViewModelProvider(this)[ReportsViewModel::class.java]
        model.openView(user)
        setContentView(ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { AlTamamTheme { ReportScreen() } }
        })
        refreshReportEmployeeSelection()
    }

    @Composable
    private fun ReportScreen() {
        val state by model.state.collectAsState()
        val employees = state.employees
        val selectedIds = state.selectedIds
        val visibleEmployees = remember(employees, state.searchQuery) { state.visibleEmployees() }
        val visibleSelected = visibleEmployees.count { it.id in selectedIds }
        val hiddenSelected = selectedIds.size - visibleSelected
        val startDateStr = state.startDateStr
        val endDateStr = state.endDateStr
        val enabled = !state.selectionLoading && !state.reportBusy && state.reportPreview == null && renderedPdf == null
        TamamScreen("التقارير وتصدير PDF", "تقارير تاريخية للفترة المحددة") {
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                item {
                    TamamCard {
                        TamamSectionHeader("فترة التقرير", iconRes = R.drawable.ic_tamam_date)
                        BoxWithConstraints(Modifier.fillMaxWidth()) {
                            if (maxWidth < 340.dp || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale) {
                                Column(verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                                    TamamDateButton(startDateStr, onSelected = { refreshReportEmployeeSelection(from = it) }, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text("من: $startDateStr") }
                                    TamamDateButton(endDateStr, onSelected = { refreshReportEmployeeSelection(to = it) }, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text("إلى: $endDateStr") }
                                }
                            } else Row(horizontalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                                TamamDateButton(startDateStr, onSelected = { refreshReportEmployeeSelection(from = it) }, enabled = enabled, modifier = Modifier.weight(1f)) { Text("من: $startDateStr") }
                                TamamDateButton(endDateStr, onSelected = { refreshReportEmployeeSelection(to = it) }, enabled = enabled, modifier = Modifier.weight(1f)) { Text("إلى: $endDateStr") }
                            }
                        }
                        Text("يتم عرض الأفراد الذين تشملهم الفترة المحددة، بما في ذلك العضويات السابقة.", style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = { model.toggleAll() }, enabled = enabled && employees.isNotEmpty(), modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)) {
                            Text(if (employees.isNotEmpty() && selectedIds.size == employees.size) "إلغاء تحديد الكل" else "تحديد الكل")
                        }
                    }
                }
                if (state.selectionLoading || state.reportBusy) item {
                    Text(if (state.selectionLoading) "جاري تحميل الأفراد..." else "جاري إعداد التقرير...", style = MaterialTheme.typography.bodySmall)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (!state.selectionLoading && employees.isEmpty()) item {
                    TamamEmptyState("لا توجد أسماء متاحة للفترة المحددة. تحقق من التواريخ.")
                }
                if (!state.selectionLoading && employees.isNotEmpty()) item {
                    TamamSectionHeader("اختيار الأفراد", iconRes = R.drawable.ic_tamam_people)
                    OutlinedTextField(state.searchQuery, model::search, enabled = enabled,
                        label = { Text("بحث بالاسم أو الرقم (ع) أو الرتبة أو الشفت") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    if (state.searchQuery.isNotEmpty()) {
                        TextButton(onClick = { model.search("") }, enabled = enabled, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("مسح البحث") }
                        OutlinedButton(onClick = model::toggleVisible, enabled = enabled && visibleEmployees.isNotEmpty(), modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)) {
                            Text(if (visibleEmployees.isNotEmpty() && visibleSelected == visibleEmployees.size) "إلغاء تحديد نتائج البحث" else "تحديد نتائج البحث")
                        }
                        Text("نتائج البحث: ${visibleEmployees.size}", style = MaterialTheme.typography.bodySmall)
                        if (visibleEmployees.isEmpty()) TamamEmptyState("لا توجد أسماء مطابقة للبحث")
                    }
                }
                itemsIndexed(visibleEmployees, key = { _, emp -> emp.id }) { idx, emp -> TamamCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = emp.id in selectedIds, enabled = enabled, onCheckedChange = { checked ->
                            model.select(emp.id, checked)
                        })
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.headingGap)) {
                            Text("${idx + 1}. ${emp.fullName}", style = MaterialTheme.typography.titleMedium,
                                color = if (emp.id in selectedIds) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                            Text("الرقم (ع): ${emp.employeeCode} | الرتبة: ${emp.rank}", style = MaterialTheme.typography.bodySmall)
                            Text("الشفت: ${emp.shiftName}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                } }
            }
            TamamCard {
                TamamSectionHeader("المحدد: ${selectedIds.size} من ${employees.size}", iconRes = R.drawable.ic_tamam_check)
                if (hiddenSelected > 0) Text("خارج نتائج البحث: $hiddenSelected (يشملهم التقرير)", style = MaterialTheme.typography.bodySmall)
                Button(onClick = { generateAndPreview() }, enabled = enabled && selectedIds.isNotEmpty(), modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("معاينة التقرير") }
            }
        }
        state.reportPreview?.let { ReportPreviewDialog(it) }
        renderedPdf?.let { RenderedPdfDialog(it) }
    }

    private fun refreshReportEmployeeSelection(from: String = model.state.value.startDateStr, to: String = model.state.value.endDateStr) {
        val request = model.beginSelection(from, to) ?: return
        runAuthorizedTask(task = { repo.listEmployeesForReporting(request.from, request.to) }, latestKey = "report-selection", onResult = { result ->
            if (model.finishSelection(request, result)) result.onFailure {
                UiHelper.showNotice(this, UserFacingErrors.message(it, "فترة تقرير غير صالحة"))
            }
        })
    }

    private fun generateAndPreview() {
        if (model.state.value.selectedIds.isEmpty()) {
            UiHelper.showNotice(this, "يرجى تحديد موظف واحد على الأقل")
            return
        }
        if (!verifySessionOrRedirect()) return
        val request = model.beginReport(activeUser?.let { it.sessionOwnerId to it.authVersion }) ?: return
        val ids = request.ids; val from = request.from; val to = request.to
        runAuthorizedTask(task = { AppDiagnostics.track(Operation.REPORT_GENERATION) { repo.generateReports(ids, from, to) } }, onResult = { result ->
            if (model.finishReport(request, result)) {
                result.onSuccess { if (it.isEmpty()) UiHelper.showNotice(this, "لا توجد تقارير للفترة المحددة") }
                    .onFailure { UiHelper.showNotice(this, UserFacingErrors.message(it, "تعذر إنشاء التقرير")) }
            }
        })
    }

    private fun reportText(rep: EmployeePeriodReport): String {
        return buildString {
                append("${rep.employee.rank} / ${rep.employee.fullName} (ع: ${rep.employee.employeeCode})\n")
                append("الشفت المرجعي لنهاية الفترة: ${rep.employee.shiftName}\n")
                if (rep.historicalIdentityPeriods.isNotEmpty()) {
                    append("البيانات التاريخية حسب تاريخ سريانها:\n")
                    rep.historicalIdentityPeriods.forEach { h ->
                        append("• ${h.fromDate} إلى ${h.toDate}: ${h.employeeCode} | ${h.rank} | ${h.fullName} | ${h.shiftName}\n")
                    }
                }
                append("أيام الفترة: ${rep.totalCalendarDays} | المقيدة: ${rep.recordedDays} | خارج القوة: ${rep.outOfForceDays} | سجلات ناقصة: ${rep.missingEligibleDays}\n")
                for (b in rep.buckets) {
                    val title = b.labelOverride ?: "${b.status.name} (${b.status.symbol})"
                    append("\n• $title: ${b.totalDays} يوم")
                    if (b.groupLeaveDaysCount > 0) {
                        append(" [إجازة شفت جماعية: ${b.groupLeaveDaysCount} يوم]")
                    }
                    if (b.individualDates.isNotEmpty()) {
                        append("\n   التواريخ: ${b.individualDates.joinToString("، ")}")
                    }
                }
            }
    }

    @Composable
    private fun ReportPreviewDialog(snapshot: PdfSnapshot) {
        val reports = snapshot.reports
        AlertDialog(onDismissRequest = { if (!pdfPreviewBusy) model.closePreview(snapshot) },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, dismissOnBackPress = !pdfPreviewBusy, dismissOnClickOutside = !pdfPreviewBusy),
            title = { Text("معاينة بيانات التقرير قبل التصدير") }, text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Surface(color = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer, shape = MaterialTheme.shapes.medium) {
                        Column(Modifier.fillMaxWidth().padding(TamamDesignTokens.cardPadding), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.headingGap)) {
                            Text("الفترة: ${reports.first().startDate} إلى ${reports.first().endDate}", style = MaterialTheme.typography.titleSmall)
                            Text("عدد الأفراد: ${reports.size}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    LazyColumn(Modifier.heightIn(max = minOf(360.dp, LocalConfiguration.current.screenHeightDp.dp * 0.32f)), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        itemsIndexed(reports, key = { index, _ -> index }) { _, rep -> TamamCard { Text(reportText(rep)) } }
                    }
                    OutlinedButton(onClick = { showRenderedPdfPreview(snapshot) }, enabled = !pdfPreviewBusy, modifier = Modifier.fillMaxWidth()) { Text("معاينة صفحات PDF") }
                    if (pdfPreviewBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }, confirmButton = { TextButton(onClick = { launchPdfExport(snapshot) }, enabled = !pdfPreviewBusy && !pdfExportBusy) { Text("تصدير PDF عربي") } },
            dismissButton = { TextButton(onClick = { model.closePreview(snapshot) }, enabled = !pdfPreviewBusy) { Text("إغلاق") } })
    }

    /** Real native PDF rendering; no mock preview or extra PDF SDK. */
    private fun showRenderedPdfPreview(snapshot: PdfSnapshot) {
        if (pdfPreviewBusy || !ownerValid(snapshot)) return
        val user = activeUser ?: return
        pdfPreviewBusy = true
        previewTasks.submit {
            val result = runCatching {
                AppDiagnostics.track(Operation.PDF_PREVIEW) {
                    val checkAccess: () -> Unit = { requirePdfAccess(snapshot); Unit }
                    checkAccess()
                    val tmp = File.createTempFile(GuardedFileTransfer.previewPrefix, ".pdf", cacheDir)
                    try {
                        FileOutputStream(tmp).use { PdfReportExporter.exportReportsToPdf(this, it, snapshot.reports, user.fullName, checkAccess) }
                        val count = withPdfRenderer(tmp) { it.pageCount }
                        checkAccess()
                        require(count > 0) { "تقرير PDF فارغ" }
                        RenderedPdf(tmp, snapshot, count)
                    } catch (e: Throwable) { tmp.delete(); throw e }
                }
            }
            runOnUiThread {
                pdfPreviewBusy = false
                if (isFinishing || isDestroyed || !ownerValid(snapshot) || model.state.value.reportPreview !== snapshot) {
                    result.getOrNull()?.file?.delete()
                    return@runOnUiThread
                }
                result.onSuccess { pdf ->
                    model.closePreview(snapshot)
                    pagePreviewOwner = pdf
                    renderedPdf = pdf
                    loadPage(pdf, 0)
                }.onFailure { UiHelper.showNotice(this, UserFacingErrors.message(it, "تعذرت معاينة PDF؛ يرجى إعادة المحاولة")) }
            }
        }
    }

    private fun <T> withPdfRenderer(pdfFile: File, block: (PdfRenderer) -> T): T {
        val descriptor = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = try { PdfRenderer(descriptor) } catch (e: Throwable) { descriptor.close(); throw e }
        return renderer.use(block)
    }

    private fun loadPage(pdf: RenderedPdf, index: Int) {
        if (pageBusy || index !in 0 until pdf.count || !ownerValid(pdf.snapshot)) return
        requestedPageIndex = index
        pageBusy = true; pageError = ""
        previewTasks.submitLatest("pdf-page") {
            val result = runCatching {
                AppDiagnostics.track(Operation.PDF_PAGE) {
                    if (pagePreviewOwner !== pdf) throw DomainException("أغلقت معاينة PDF")
                    requirePdfAccess(pdf.snapshot)
                    var allocated: Bitmap? = null
                    try {
                        val rendered = withPdfRenderer(pdf.file) { renderer -> renderer.openPage(index).use { page ->
                            // Preserve preview resolution; explicitly release only bitmaps never displayed.
                            val scale = minOf(2.0, 2048.0 / maxOf(page.width, page.height))
                            if (pagePreviewOwner !== pdf) throw DomainException("أغلقت معاينة PDF")
                            val bitmap = Bitmap.createBitmap(maxOf(1, (page.width * scale).toInt()), maxOf(1, (page.height * scale).toInt()), Bitmap.Config.ARGB_8888)
                            allocated = bitmap
                            bitmap.eraseColor(android.graphics.Color.WHITE)
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            bitmap
                        } }
                        requirePdfAccess(pdf.snapshot)
                        if (pagePreviewOwner !== pdf) throw DomainException("أغلقت معاينة PDF")
                        rendered
                    } catch (e: Throwable) {
                        allocated?.recycle()
                        throw e
                    }
                }
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed && renderedPdf === pdf && ownerValid(pdf.snapshot)) {
                    pageBusy = false
                    result.onSuccess { pageBitmap = it; pageIndex = index }
                        .onFailure { pageError = UserFacingErrors.message(it, "تعذر عرض الصفحة") }
                } else {
                    // Never recycle a bitmap handed to Compose; it may still be drawing it.
                    result.getOrNull()?.recycle()
                }
            }
        }
    }

    @Composable
    private fun RenderedPdfDialog(pdf: RenderedPdf) {
        AlertDialog(onDismissRequest = { closeRenderedPdf() },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text("معاينة ملف PDF الفعلي") }, text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { loadPage(pdf, pageIndex - 1) }, enabled = !pageBusy && pageIndex > 0) { Text("السابق") }
                        Surface(modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer, shape = MaterialTheme.shapes.small) {
                            Text("${pageIndex + 1} / ${pdf.count}", modifier = Modifier.padding(vertical = 8.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.titleSmall)
                        }
                        TextButton(onClick = { loadPage(pdf, pageIndex + 1) }, enabled = !pageBusy && pageIndex + 1 < pdf.count) { Text("التالي") }
                    }
                    if (pageBusy) {
                        Text("جاري تحميل الصفحة ${requestedPageIndex + 1}...", style = MaterialTheme.typography.bodySmall)
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    if (pageError.isNotBlank()) { Text("تعذر عرض الصفحة ${requestedPageIndex + 1}: $pageError", color = MaterialTheme.colorScheme.error); TextButton(onClick = { loadPage(pdf, requestedPageIndex) }) { Text("إعادة المحاولة") } }
                    pageBitmap?.let { bitmap ->
                        Column(Modifier.heightIn(max = minOf(400.dp, LocalConfiguration.current.screenHeightDp.dp * 0.40f)).verticalScroll(rememberScrollState())) {
                            Image(bitmap = remember(bitmap) { bitmap.asImageBitmap() }, contentDescription = "صفحة PDF ${pageIndex + 1}", modifier = Modifier.fillMaxWidth().aspectRatio(bitmap.width.toFloat() / bitmap.height))
                        }
                    }
                }
            }, confirmButton = { TextButton(onClick = { launchPdfExport(pdf.snapshot) }, enabled = !pageBusy && !pdfExportBusy) { Text("حفظ PDF") } },
            dismissButton = { TextButton(onClick = { closeRenderedPdf() }) { Text("إغلاق") } })
    }

    private fun closeRenderedPdf() {
        pagePreviewOwner = null
        previewTasks.cancelLatest("pdf-page")
        renderedPdf?.file?.let { pdfFile -> pdfFile.delete() }
        renderedPdf = null; pageBitmap = null; pageIndex = 0; requestedPageIndex = 0; pageBusy = false; pageError = ""
    }

    override fun onDestroy() {
        fileScreenClosed = true
        previewTasks.close()
        closeRenderedPdf()
        pendingPdf = null
        if (::model.isInitialized) model.clearView()
        super.onDestroy()
    }
}
