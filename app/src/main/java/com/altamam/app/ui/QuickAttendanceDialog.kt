package com.altamam.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.altamam.app.data.AlTamamRepositoryContract
import com.altamam.app.model.*
import com.altamam.app.ui.compose.*
import com.altamam.app.ui.state.QuickAttendanceState
import com.altamam.app.ui.state.QuickPreviewRequest

/** Secure Compose dialog within daily attendance; no writes until the exact preview is confirmed. */
internal class QuickAttendanceDialog(
    private val host: BaseAuthActivity,
    private val repo: AlTamamRepositoryContract,
    private val onApproved: (Int) -> Unit,
    private val onClosed: () -> Unit,
    private val onImage: (Boolean) -> Unit
) {
    private val model = QuickAttendanceState()
    private var imageBusy by mutableStateOf(false)
    private var imageError by mutableStateOf("")
    private var fromImage by mutableStateOf(false)
    private var reviewedImageDate by mutableStateOf<String?>(null)
    private var commonEnd by mutableStateOf<String?>(null)
    private var commonReason by mutableStateOf("")
    private fun dateReviewed(p: QuickAttendancePreview?) = !fromImage || (p != null && reviewedImageDate == p.date)
    fun beginImage(): Boolean {
        val state = model.state.value
        if (imageBusy || !state.opened || state.closed || state.busy || state.confirmation != null || state.grantRequest != null) return false
        imageBusy = true; imageError = ""; return true
    }
    fun finishImage(result: Result<String>?) {
        imageBusy = false
        result?.onSuccess { fromImage = true; reviewedImageDate = null; commonEnd = null; commonReason = ""; model.editText(it) }?.onFailure {
            imageError = UserFacingErrors.message(it, "تعذر قراءة الصورة؛ حاول بصورة أوضح")
        }
    }

    fun show() { if (!host.isFinishing && !host.isDestroyed) model.show() }
    fun close() { if (model.close()) onClosed() }

    @Composable
    fun Content() {
        val state by model.state.collectAsState()
        if (!state.opened || state.closed) return
        val busy = state.busy || imageBusy
        val input = state.input
        val sourceText = input.text
        val preview = state.preview
        val error = state.error
        Dialog(onDismissRequest = { if (!busy) close() }, properties = DialogProperties(
            dismissOnBackPress = !busy, dismissOnClickOutside = false,
            securePolicy = SecureFlagPolicy.SecureOn, usePlatformDefaultWidth = false)) {
            Surface(modifier = Modifier.fillMaxWidth(0.96f).fillMaxHeight(0.92f).imePadding(), shape = MaterialTheme.shapes.extraLarge) {
                BoxWithConstraints(Modifier.fillMaxSize().padding(TamamDesignTokens.screenHorizontal)) {
                    // In a short window (including the IME), fixed controls could consume the list.
                    val compact = maxHeight < 360.dp || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale
                    val header: @Composable () -> Unit = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) { TamamHeading("تمام سريع", "تحليل النص ومراجعة المطابقات") }
                            TextButton(onClick = { close() }, enabled = !busy, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("إغلاق") }
                        }
                        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    val footer: @Composable () -> Unit = {
                        Button(onClick = { confirm() }, enabled = !busy && preview?.canCommit == true && dateReviewed(preview), modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("اعتماد التمام بعد المعاينة") }
                    }
                    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.screenGap)) {
                        if (!compact) header()
                        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.screenGap)) {
                            if (compact) item(key = "quick-header") { header() }
                            item(key = "quick-input") {
                                TamamCard {
                                    TamamSectionHeader("إدخال النص أو صورة الكشف")
                                    OutlinedButton(onClick = { onImage(true) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("تصوير كشف الإجازات") }
                                    OutlinedButton(onClick = { onImage(false) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("استيراد صورة الكشف") }
                                    Text("قراءة صورة جديدة تستبدل النص الحالي. راجع النص المستخرج وصحح الأسماء والتاريخ. أضف عنوان الحالة (إجازة:) إذا لم يظهر في الصورة، ثم حدد نهاية الفترة والسبب لكل فرد قبل الاعتماد.")
                                    if (fromImage) {
                                        TamamDateButton(reviewedImageDate ?: com.altamam.app.util.DateUtils.todayStr(), enabled = !busy, onSelected = { reviewedImageDate = it }) {
                                            Text(reviewedImageDate?.let { "تاريخ الكشف: $it" } ?: "اختر تاريخ الكشف من الورقة")
                                        }
                                        OutlinedButton(onClick = {
                                            val date = reviewedImageDate ?: return@OutlinedButton
                                            model.editText("التاريخ: $date\nإجازة:\n$sourceText")
                                        }, enabled = !busy && reviewedImageDate != null && sourceText.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("إضافة عنوان وتاريخ لكشف أسماء فقط") }
                                    }
                                    if (imageError.isNotEmpty()) TamamBanner("قراءة الصورة", imageError, TamamBannerTone.WARNING)
                                    Text("الصق نص التمام مع التاريخ وعناوين الحالات والأسماء. الأعداد الإجمالية لا تعتمد كسجلات.")
                                    OutlinedTextField(sourceText, { value -> if (fromImage) reviewedImageDate = null; model.editText(value) },
                                        label = { Text("نص التمام اليومي") }, modifier = Modifier.fillMaxWidth(), enabled = !busy, minLines = 4, maxLines = 8,
                                        shape = MaterialTheme.shapes.small)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = { refresh(QuickAttendanceInput(sourceText)) }, enabled = !busy && sourceText.isNotBlank(), modifier = Modifier.weight(1f)) { Text("فحص النص والأسماء") }
                                        OutlinedButton(onClick = { model.editText(""); fromImage = false; reviewedImageDate = null }, enabled = !busy) { Text("مسح") }
                                    }
                                }
                            }
                            if (error.isNotEmpty()) item { TamamBanner("تعذر إكمال العملية", error, tone = TamamBannerTone.DANGER) }
                            val p = preview
                            if (p != null) {
                                item { TamamCard {
                                    TamamSectionHeader("نتيجة المعاينة")
                                    Text("التاريخ: ${p.date}", style = MaterialTheme.typography.titleMedium)
                                    if (fromImage) {
                                        TamamDateButton(reviewedImageDate ?: p.date, enabled = !busy, onSelected = { reviewedImageDate = it }) {
                                            Text(reviewedImageDate?.let { "التاريخ الذي راجعته: $it" } ?: "أكد تاريخ الكشف من الورقة")
                                        }
                                        if (!dateReviewed(p)) TamamBanner("تأكيد التاريخ مطلوب", "اختر التاريخ الصحيح من الورقة. إذا اختلف عن التاريخ المستخرج فصحح النص وأعد الفحص.", TamamBannerTone.WARNING)
                                    }
                                    val leaveRows = p.rows.filter { !it.excluded && !it.alreadyApproved && it.selected != null && it.grantRequired && it.status?.id == com.altamam.app.data.local.AlTamamDbHelper.STATUS_LEAVE_ID }
                                    if (fromImage && leaveRows.isNotEmpty()) {
                                        TamamSectionHeader("فترة موحدة للإجازات المطابقة")
                                        TamamDateButton(commonEnd ?: p.date, enabled = !busy, onSelected = { commonEnd = it }) { Text(commonEnd ?: "اختر نهاية الإجازة") }
                                        OutlinedTextField(commonReason, { commonReason = it }, enabled = !busy, label = { Text("سبب الإجازة المشترك") }, modifier = Modifier.fillMaxWidth())
                                        OutlinedButton(onClick = {
                                            val end = commonEnd ?: return@OutlinedButton
                                            val values = leaveRows.associate { it.entry.line to QuickGrantInput(end, commonReason.trim()) }
                                            refresh(input.copy(grants = input.grants + values))
                                        }, enabled = !busy && commonEnd?.let { it >= p.date } == true && commonReason.isNotBlank()) { Text("تطبيق الفترة على ${leaveRows.size} اسما وإعادة الفحص") }
                                    }
                                    val ext = LocalAlTamamColors.current
                                    TamamStatusPill("جاهز: ${p.ready.size}", ext.successContainer, ext.success)
                                    TamamStatusPill("بحاجة مراجعة: ${p.rows.count { !it.excluded && it.issue != null }}", ext.warningContainer, ext.warning)
                                    TamamStatusPill("مستبعد: ${p.rows.count { it.excluded }}", MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant)
                                    p.warnings.forEach { Text("تنبيه: $it", color = MaterialTheme.colorScheme.error) }
                                } }
                                items(p.rows, key = { it.entry.line }) { row ->
                                    TamamCard {
                                        Text("${row.entry.name} — ${row.status?.name ?: row.entry.statusLabel}", style = MaterialTheme.typography.titleMedium)
                                        row.selected?.let { Text("${it.fullName} | ${it.employeeCode} | ${it.rank} | ${it.shiftName}") }
                                        if (row.issue != null && !row.excluded) {
                                            TamamBanner("بحاجة مراجعة", row.issue, TamamBannerTone.WARNING)
                                        } else {
                                            Text(row.issue ?: row.note, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        if (!row.excluded && row.candidates.size > 1) row.candidates.forEach { candidate ->
                                            OutlinedButton(onClick = { refresh(input.copy(selectedIds = input.selectedIds + (row.entry.line to candidate.id))) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                                                Text("اختيار: ${candidate.fullName} (${candidate.employeeCode}) ${candidate.shiftName}")
                                            }
                                        }
                                        if (!row.excluded && row.grantRequired && row.selected != null) OutlinedButton(onClick = { model.requestGrant(p, row) }, enabled = !busy) { Text("تحديد نهاية الفترة والسبب") }
                                        TextButton(onClick = {
                                            val lines = if (row.excluded) input.excludedLines - row.entry.line else input.excludedLines + row.entry.line
                                            refresh(input.copy(excludedLines = lines))
                                        }, enabled = !busy) { Text(if (row.excluded) "إعادة السطر" else "استبعاد السطر من الاعتماد") }
                                    }
                                }
                            }
                            if (compact) item(key = "quick-footer") { footer() }
                        }
                        if (!compact) footer()
                    }
                }
            }
        }
        state.grantRequest?.let { (p, row) -> GrantDialog(p, row) }
        state.confirmation?.let { p ->
            TamamMessageDialog(
                title = "تأكيد اعتماد التمام",
                message = "التاريخ: ${p.date}\nالأفراد الجاهزون: ${p.ready.size}\nالمستبعدون: ${p.rows.count { it.excluded }}\nالمعتمدون سابقا دون تغيير: ${p.rows.count { it.alreadyApproved && !it.excluded }}\n" +
                    (if (p.warnings.isEmpty()) "" else "تنبيهات النص:\n${p.warnings.joinToString("\n")}\n") +
                    "راجع الأسماء والحالات والاستبدالات. سيتم الحفظ معا أو التراجع عن جميع التغييرات عند الفشل.",
                positive = "اعتماد", negative = "إلغاء",
                onDismiss = { model.cancelConfirmation() }, onConfirm = { commit(p) },
                warning = p.warnings.isNotEmpty()
            )
        }
    }

    @Composable
    private fun GrantDialog(p: QuickAttendancePreview, row: QuickAttendanceRow) {
        var end by remember(row.entry.line) { mutableStateOf(model.state.value.input.grants[row.entry.line]?.endDate) }
        var reason by remember(row.entry.line) { mutableStateOf(model.state.value.input.grants[row.entry.line]?.reason.orEmpty()) }
        AlertDialog(onDismissRequest = { model.cancelGrant() }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text("فترة ${row.status?.name}") }, text = { Column(Modifier.heightIn(max = TamamDesignTokens.dialogTextMaxHeight).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("البداية: ${p.date}")
                TamamDateButton(end ?: p.date, onSelected = { end = it }) { Text(end ?: "اختر تاريخ النهاية (حتى ليوم واحد)") }
                OutlinedTextField(reason, { reason = it }, label = { Text("السبب") }, modifier = Modifier.fillMaxWidth())
            } }, confirmButton = { Button(onClick = {
                val value = end ?: return@Button
                model.applyGrant(p, row, QuickGrantInput(value, reason))?.let(::loadPreview)
            }, enabled = end != null && reason.isNotBlank()) { Text("حفظ للمعاينة") } }, dismissButton = { TextButton(onClick = { model.cancelGrant() }) { Text("إلغاء") } })
    }

    private fun refresh(next: QuickAttendanceInput) {
        model.beginPreview(next)?.let(::loadPreview)
    }
    private fun loadPreview(request: QuickPreviewRequest) {
        host.onUserInteraction()
        host.runAuthorizedTask({ repo.previewQuickAttendance(request.input) }) { result ->
            model.finishPreview(request, result)
        }
    }
    private fun confirm() {
        if (!dateReviewed(model.state.value.preview)) return
        host.onUserInteraction()
        model.confirm()
    }
    private fun commit(p: QuickAttendancePreview) {
        if (!dateReviewed(p)) return
        val request = model.beginCommit(p) ?: return
        host.runAuthorizedTask({ repo.commitQuickAttendance(p) }) { result ->
            model.finishCommit(request, result)?.let { count -> close(); onApproved(count) }
        }
    }
}
