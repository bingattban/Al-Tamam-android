package com.altamam.app.ui

import com.altamam.app.model.UserFacingErrors
import android.os.Bundle
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import com.altamam.app.util.AttendanceImageOcr
import com.altamam.app.util.GuardedFileTransfer
import java.io.File
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.altamam.app.R
import com.altamam.app.data.local.AlTamamDbHelper
import com.altamam.app.ui.compose.*
import com.altamam.app.ui.state.DailySelectionPolicy
import com.altamam.app.ui.state.DailyAttendanceViewModel
import com.altamam.app.ui.state.DailyApprovalRequest
import com.altamam.app.util.DateUtils
import com.altamam.app.util.UiHelper

/** Daily attendance; the existing preview and transaction engine remains authoritative. */
class DailyAttendanceActivity : BaseAuthActivity() {
    private lateinit var model: DailyAttendanceViewModel
    private var quickDialog: QuickAttendanceDialog? by mutableStateOf(null)

    private var imageTarget: QuickAttendanceDialog? = null
    private var cameraFile: File? = null
    private var cameraUri: Uri? = null
    private val pickAttendanceImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        completeImageSelection(uri)
    }
    private val takeAttendanceImage = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        completeImageSelection(if (ok) cameraUri else null)
    }

    private fun selectAttendanceImage(camera: Boolean) {
        val dialog = quickDialog ?: return
        if (!verifySessionOrRedirect() || !dialog.beginImage()) return
        imageTarget = dialog
        try {
            if (camera) {
                cameraFile = GuardedFileTransfer.createCameraCapture(cacheDir)
                cameraUri = FileProvider.getUriForFile(this, "$packageName.attendance.camera", cameraFile!!)
                takeAttendanceImage.launch(cameraUri!!)
            } else pickAttendanceImage.launch("image/*")
        } catch (e: Exception) { cleanupCamera(); imageTarget = null; dialog.finishImage(Result.failure(e)) }
    }

    private fun cleanupCamera() {
        cameraFile?.delete(); cameraFile = null; cameraUri = null
    }

    private fun completeImageSelection(uri: Uri?) {
        val dialog = imageTarget
        imageTarget = null
        if (uri == null || dialog == null || dialog !== quickDialog || !verifySessionOrRedirect()) {
            cleanupCamera(); dialog?.finishImage(null); return
        }
        val captured = cameraFile
        cameraUri = null
        runAuthorizedTask({
            try { AttendanceImageOcr.recognize(applicationContext, uri) { repo.requireActiveSession(); Unit } }
            finally { captured?.delete() }
        }) { result ->
            captured?.delete()
            if (cameraFile == captured) cameraFile = null
            if (dialog === quickDialog) dialog.finishImage(result)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        model = ViewModelProvider(this, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                require(modelClass == DailyAttendanceViewModel::class.java)
                return DailyAttendanceViewModel(DateUtils::todayStr,
                    AlTamamDbHelper.STATUS_LEAVE_ID, AlTamamDbHelper.STATUS_PERMISSION_ID) as T
            }
        })[DailyAttendanceViewModel::class.java]
        model.openView()
        setContentView(ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { AlTamamTheme { DailyScreen(); MessageDialogs() } }
        })
        loadDailyOptions()
    }

    private fun loadDailyOptions() {
        val token = model.beginLoad() ?: return
        runAuthorizedTask({ Triple(repo.listActiveEmployees(), repo.listStatuses(includeArchived = false), repo.listShifts(includeEmptyUnassigned = false)) }) { result ->
            model.finishLoad(token, result)
        }
    }

    @Composable
    private fun DailyScreen() {
        val state by model.state.collectAsState()
        val allEmployees = state.allEmployees
        val selectableStatuses = state.selectableStatuses
        val shifts = state.shifts
        val selectedEmployeeIds = state.selectedEmployeeIds
        val selectedStatusIndex = state.selectedStatusIndex
        val startDateStr = state.startDateStr
        val endDateStr = state.endDateStr
        val reasonText = state.reasonText
        val searchQuery = state.searchQuery
        val approvalBusy = state.approvalBusy
        val selectedLeaveScopeShiftId = state.selectedLeaveScopeShiftId
        val dataLoading = state.dataLoading
        val dataError = state.dataError
        val ext = LocalAlTamamColors.current
        val status = selectableStatuses.getOrNull(selectedStatusIndex)
        val isLeave = status?.id == AlTamamDbHelper.STATUS_LEAVE_ID
        val isPerm = status?.id == AlTamamDbHelper.STATUS_PERMISSION_ID
        val enabled = !approvalBusy && quickDialog == null && !dataLoading && dataError == null
        val filtered = remember(allEmployees, searchQuery) { state.filtered }
        val scopeShift = selectedLeaveScopeShiftId
        val visibleIds = remember(filtered) { filtered.map { it.id }.toSet() }
        val selection = selectedEmployeeIds
        val visibleSelected = DailySelectionPolicy.visibleCount(selection, visibleIds)
        val hiddenSelected = selection.size - visibleSelected
        val count = if (scopeShift == null) selection.size else remember(allEmployees, scopeShift) { allEmployees.count { it.shiftId == scopeShift } }

        TamamScreen(
            title = "التمام اليومي",
            subtitle = DateUtils.formatOfficialArabicHeader()
        ) {
            if (dataLoading) TamamLoadingState("جار تحميل القوة والحالات...")
            dataError?.let {
                TamamBanner(
                    title = "تعذر تحميل بيانات التمام",
                    message = it,
                    tone = TamamBannerTone.DANGER,
                    actionLabel = "إعادة المحاولة",
                    onAction = { loadDailyOptions() }
                )
            }
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                item {
                    TamamCard {
                        TamamSectionHeader("إعداد التمام")
                        FilledTonalButton(
                            onClick = { showQuickAttendance() },
                            enabled = enabled,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)
                        ) {
                            Icon(painterResource(R.drawable.ic_tamam_bolt), contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("تمام سريع")
                        }
                        if (status != null) TamamSelect(
                            "الحالة المطلوب اعتمادها",
                            selectableStatuses.indices.toList(),
                            selectedStatusIndex,
                            { index -> selectableStatuses[index].let { "${it.name} (${it.symbol})" } },
                            enabled
                        ) {
                            model.selectStatus(it)
                        }
                        status?.let {
                            TamamStatusPill(
                                text = "${it.name} (${it.symbol})",
                                containerColor = Color(UiHelper.parseColorSafe(it.colorHex)),
                                contentColor = Color(UiHelper.parseColorSafe(it.textColorHex, android.graphics.Color.WHITE))
                            )
                        }
                        if (isLeave || isPerm) {
                            TamamSectionHeader("فترة الإجازة أو الإذن")
                            DailyAdaptivePair(
                                first = { modifier -> TamamDateButton(startDateStr, onSelected = model::startDate, modifier = modifier, enabled = enabled) { Text("من: $startDateStr") } },
                                second = { modifier -> TamamDateButton(endDateStr, onSelected = model::endDate, modifier = modifier, enabled = enabled) { Text("إلى: $endDateStr") } }
                            )
                            OutlinedTextField(
                                reasonText,
                                model::reason,
                                label = { Text("السبب (إجازة أو إذن)") },
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier.fillMaxWidth(),
                                enabled = enabled,
                                singleLine = true
                            )
                            if (isLeave) TamamSelect<String?>(
                                "نطاق الإجازة",
                                listOf(null) + shifts.map { it.id },
                                selectedLeaveScopeShiftId,
                                { id -> shifts.firstOrNull { it.id == id }?.let { "إجازة جماعية: ${it.name} (${it.activeEmployeeCount} فرد)" } ?: "إجازة فردية" },
                                enabled
                            ) { model.selectScope(it) }
                        }
                    }
                }
                item {
                    TamamCard {
                        TamamSectionHeader("البحث وتحديد الأفراد")
                        TamamSearchField(
                            value = searchQuery,
                            onValueChange = model::search,
                            label = "بحث بالاسم أو الرقم (ع) أو الشفت",
                            enabled = enabled
                        )
                        Surface(color = ext.headerBg, contentColor = ext.headerContent, shape = MaterialTheme.shapes.small) {
                            Text("أسماء القوة (${filtered.size} من ${allEmployees.size})", style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp))
                        }
                        if (scopeShift != null) {
                            TamamBanner("إجازة شفت جماعية", "يشمل الاعتماد جميع أفراد الشفت المحدد ($count فرد)، وليس نتائج البحث فقط.", TamamBannerTone.INFO)
                        }
                        if (scopeShift == null) {
                            Row(verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("تحديد شفت كامل", style = MaterialTheme.typography.labelLarge,
                                    modifier = Modifier.weight(1f))
                                Box(Modifier.weight(1.3f)) {
                                    var expanded by remember { mutableStateOf(false) }
                                    OutlinedButton(onClick = { expanded = true },
                                        enabled = enabled && shifts.isNotEmpty(),
                                        modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight),
                                        shape = MaterialTheme.shapes.small) {
                                        Text(shifts.firstOrNull { it.id == state.selectedFullShiftId }?.name ?: "اختر الشفت",
                                            modifier = Modifier.weight(1f))
                                        Icon(painterResource(R.drawable.ic_tamam_chevron_down), contentDescription = "الشفتات المسجلة",
                                            modifier = Modifier.size(18.dp))
                                    }
                                    DropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
                                        DropdownMenuItem(text = { Text("إلغاء تحديد الشفت") }, onClick = {
                                            expanded = false; model.selectFullShift(null)
                                        })
                                        shifts.forEach { shift ->
                                            val memberCount = allEmployees.count { it.isActive && it.shiftId == shift.id }
                                            DropdownMenuItem(text = { Text("${shift.name} ($memberCount فرد)") }, onClick = {
                                                expanded = false; model.selectFullShift(shift.id)
                                            })
                                        }
                                    }
                                }
                            }
                            if (state.selectedFullShiftId != null) {
                                TamamBanner("تحديد شفت كامل", "تم تحديد جميع أفراد الشفت النشطين ($count فرد)، وليس نتائج البحث فقط. التعديل اليدوي يحول التحديد إلى أفراد.", TamamBannerTone.INFO)
                            }
                        }
                    }
                }
                if (scopeShift == null && count > 0) {
                    item {
                        TamamCard {
                            TamamSectionHeader("المحددون: $count", iconRes = R.drawable.ic_tamam_check)
                            Text("ظاهرون: $visibleSelected • خارج البحث: $hiddenSelected", style = MaterialTheme.typography.bodyMedium)
                            if (hiddenSelected > 0) {
                                TamamBanner("تنبيه التحديد", "توجد أسماء محددة خارج نتائج البحث الحالية؛ ستدخل في المعاينة والاعتماد ما لم تلغ تحديدها.", TamamBannerTone.WARNING)
                            }
                            DailyAdaptivePair(
                                first = { modifier -> TextButton(modifier = modifier.heightIn(min = TamamDesignTokens.actionMinHeight), enabled = enabled, onClick = {
                                    val names = allEmployees.filter { it.id in selectedEmployeeIds }
                                        .joinToString("\n") { "• ${it.fullName} (${it.employeeCode})" }
                                    showMessage("الأفراد المحددون ($count)", names)
                                }) { Text("عرض المحددين") } },
                                second = { modifier -> TextButton(modifier = modifier.heightIn(min = TamamDesignTokens.actionMinHeight), enabled = enabled, onClick = { model.clearSelection() }) { Text("مسح الكل") } }
                            )
                        }
                    }
                }
                if (!dataLoading && filtered.isEmpty()) {
                    item { TamamEmptyState("لا توجد نتائج مطابقة للبحث", iconRes = R.drawable.ic_tamam_people) }
                }
                itemsIndexed(filtered, key = { _, emp -> emp.id }) { index, emp ->
                    val checked = if (scopeShift != null) emp.shiftId == scopeShift else emp.id in selectedEmployeeIds
                    val rowColor = when {
                        checked -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                        index % 2 != 0 -> ext.tableStripe
                        else -> MaterialTheme.colorScheme.surface
                    }
                    OutlinedCard(
                        enabled = enabled && scopeShift == null,
                        onClick = {
                            if (enabled && scopeShift == null) {
                                model.selectEmployee(emp.id, !checked)
                            }
                        },
                        shape = MaterialTheme.shapes.small,
                        border = BorderStroke(1.dp, if (checked) MaterialTheme.colorScheme.primary else ext.cardBorder),
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.outlinedCardColors(
                            containerColor = rowColor,
                            disabledContainerColor = rowColor,
                            disabledContentColor = MaterialTheme.colorScheme.onSurface
                        )
                    ) {
                        Row(Modifier.heightIn(min = TamamDesignTokens.rosterRowMinHeight).padding(horizontal = 8.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Checkbox(
                                checked,
                                onCheckedChange = { chosen ->
                                    model.selectEmployee(emp.id, chosen)
                                },
                                enabled = enabled && scopeShift == null
                            )
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("${index + 1}. ${emp.fullName}", style = MaterialTheme.typography.titleSmall)
                                Text("الرقم (ع): ${emp.employeeCode} • ${emp.rank}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text("الشفت: ${emp.shiftName}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            Surface(
                color = ext.headerBg,
                contentColor = ext.headerContent,
                shadowElevation = 4.dp,
                shape = MaterialTheme.shapes.medium,
                border = BorderStroke(1.dp, ext.cardBorder)
            ) {
                DailyAdaptivePair(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    first = { modifier -> Column(modifier) {
                        Text(
                            if (scopeShift == null) "المحددون: $count${if (hiddenSelected > 0) " (خارج البحث: $hiddenSelected)" else ""}" else "إجازة شفت جماعية: $count فرد",
                            style = MaterialTheme.typography.titleSmall
                        )
                        status?.let {
                            TamamStatusPill(text = "الحالة: ${it.name} (${it.symbol})",
                                containerColor = Color(UiHelper.parseColorSafe(it.colorHex)),
                                contentColor = Color(UiHelper.parseColorSafe(it.textColorHex, android.graphics.Color.WHITE)),
                                underlay = ext.headerBg)
                        }
                    } },
                    second = { modifier -> Button(
                        onClick = { handleApproveClick() },
                        enabled = enabled && status != null && count > 0,
                        shape = MaterialTheme.shapes.small,
                        modifier = modifier.heightIn(min = TamamDesignTokens.actionMinHeight)
                    ) {
                        Icon(painterResource(R.drawable.ic_tamam_check), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (approvalBusy) "جار المعالجة..." else "معاينة الاعتماد")
                    } }
                )
            }
        }
        quickDialog?.Content()
    }

    @Composable
    private fun DailyAdaptivePair(
        modifier: Modifier = Modifier.fillMaxWidth(),
        first: @Composable (Modifier) -> Unit,
        second: @Composable (Modifier) -> Unit
    ) {
        BoxWithConstraints(modifier) {
            val stacked = maxWidth < 360.dp || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale
            if (stacked) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                    first(Modifier.fillMaxWidth())
                    second(Modifier.fillMaxWidth())
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap), verticalAlignment = Alignment.CenterVertically) {
                    first(Modifier.weight(1f))
                    second(Modifier.weight(1f))
                }
            }
        }
    }

    private fun showQuickAttendance() {
        val state = model.state.value
        val approvalBusy = state.approvalBusy
        if (approvalBusy || quickDialog != null || state.dataLoading || state.dataError != null) return
        if (!verifySessionOrRedirect()) return
        quickDialog = QuickAttendanceDialog(this, repo,
            onApproved = { count ->
                model.clearSelection()
                UiHelper.showNotice(this, "تم اعتماد التمام السريع بنجاح ($count سجل يومي)", playSound = true)
            },
            onClosed = { quickDialog = null },
            onImage = ::selectAttendanceImage
        ).also { it.show() }
    }

    override fun onDestroy() {
        quickDialog?.close()
        cleanupCamera(); imageTarget = null
        if (::model.isInitialized) model.clearView()
        super.onDestroy()
    }

    private fun handleApproveClick() {
        if (quickDialog != null || !verifySessionOrRedirect()) return
        val owner = activeUser?.let { it.sessionOwnerId to it.authVersion } ?: return
        val request = model.beginPreview(owner) ?: return
        val (ids, statusId, start, end, reason, scopeShiftId) = request
        runAuthorizedTask(task = { repo.previewDailyApproval(ids, statusId, start, end, reason, scopeShiftId, fullShiftId = request.fullShiftId) }, onResult = { result ->
            if (!model.isPending(request) || isFinishing || isDestroyed || !verifySessionOrRedirect()) return@runAuthorizedTask
            try {
                val preview = result.getOrThrow()
                val conflicts = preview.conflicts
                if (conflicts.isNotEmpty()) {
                    model.cancelPreview(request)
                    showMessage("تعارض مع إجازة أو إذن معتمد — لا يمكن الاعتماد", "تم العثور على ${conflicts.size} تعارضات خلال الفترة $start إلى $end:\n\n" +
                            conflicts.take(25).joinToString("\n") { "• $it" } +
                            if (conflicts.size > 25) "\n... و${conflicts.size - 25} تعارضا إضافيا" else "", positive = "إغلاق ومراجعة التواريخ")
                    return@runAuthorizedTask
                }
                if (!model.acceptPreview(request, preview)) {
                    model.cancelPreview(request)
                    return@runAuthorizedTask
                }
                val replacements = preview.replacements
                val replacementWarning = if (replacements.isEmpty()) "لا توجد حالات مختلفة سيتم استبدالها." else
                    "تنبيه: توجد ${replacements.size} أسماء ذات حالات مسجلة مختلفة ستتغير عند الاعتماد:\n" +
                    replacements.take(20).joinToString("\n") { "• $it" } +
                    if (replacements.size > 20) "\n... و${replacements.size - 20} أسماء إضافية" else ""
                val nameList = preview.members.joinToString("\n") { "• ${it.rank} ${it.fullName} (${it.employeeCode})" }
                val scopeDescription = when {
                    scopeShiftId != null -> "إجازة جماعية: ${preview.members.firstOrNull()?.shiftName ?: "غير محدد"}"
                    request.fullShiftId != null -> "تحديد شفت كامل: ${preview.members.firstOrNull()?.shiftName ?: "غير محدد"}"
                    else -> "اعتماد فردي"
                }
                showMessage("معاينة نهائية قبل الاعتماد — ${preview.members.size} فرد",
                    "$scopeDescription\nالحالة: ${preview.status.name}\nالفترة: $start إلى $end\n" +
                        "السبب: ${reason.ifBlank { "غير محدد" }}\n\n" +
                        "لا توجد إجازات أو أذونات متعارضة في المعاينة الحالية.\n" +
                        "$replacementWarning\n" +
                        "ستُعاد مراجعة التعارضات والأعضاء داخل المعاملة قبل الحفظ.\n\n$nameList",
                    positive = "اعتماد بعد المعاينة", negative = "إلغاء", onCancel = { model.cancelPreview(request) }) {
                        executeApprove(request, preview.signature)
                    }
            } catch (e: Exception) {
                model.cancelPreview(request)
                showMessage("تعذرت المعاينة", UserFacingErrors.message(e, "يرجى التحقق من الفترة والأفراد وإعادة المحاولة"), positive = "حسنا")
            }
        })
    }

    private fun executeApprove(request: DailyApprovalRequest, signature: String) {
        if (!verifySessionOrRedirect()) return
        val owner = activeUser?.let { it.sessionOwnerId to it.authVersion }
        if (!model.beginCommit(request, signature, owner)) return
        val (empIds, statusId, start, end, reason, scopeShiftId) = request
        runAuthorizedTask(task = {
            repo.approveDailyStatus(
                empIds, statusId, start, end, reason, scopeShiftId,
                expectedGroupEmployeeIds = if (scopeShiftId != null) empIds else null,
                expectedPreviewSignature = signature,
                fullShiftId = request.fullShiftId
            )
        }, onResult = { result ->
            if (!model.finishCommit(request, result.isSuccess) || isFinishing || isDestroyed || !verifySessionOrRedirect()) return@runAuthorizedTask
            result.onSuccess { count ->
                UiHelper.showNotice(this, "تم اعتماد التمام بنجاح ($count سجل يومي)", playSound = true)
            }.onFailure { e ->
                showMessage("تعذر الاعتماد", UserFacingErrors.message(e, "حدث خطأ غير متوقع"), positive = "حسناً")
            }
        })
    }
}
