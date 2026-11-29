package com.altamam.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import com.altamam.app.ui.compose.*

import com.altamam.app.model.UserFacingErrors
import android.os.Bundle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.altamam.app.ui.state.CorrectionViewModel
import com.altamam.app.util.DateUtils
import com.altamam.app.util.UiHelper

/**
 * Section 6.1.ج & 10: Single-employee Past Status Correction within last 10 days
 * Exceptional closed-month correction is a separate root-only mode.
 */
class CorrectionActivity : BaseAuthActivity() {

    private lateinit var model: CorrectionViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        val user = activeUser ?: return
        model = ViewModelProvider(this, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                require(modelClass == CorrectionViewModel::class.java)
                return CorrectionViewModel(DateUtils::today) as T
            }
        })[CorrectionViewModel::class.java]
        model.openView(user)

        setContentView(ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { AlTamamTheme { CorrectionScreen(); MessageDialogs() } }
        })
        loadOptions()
    }

    private fun loadOptions() {
        val token = model.beginLoad() ?: return
        runAuthorizedTask(task = { repo.listActiveEmployees() to repo.listStatuses(includeArchived = false) }, onResult = { result ->
            if (model.finishLoad(token, result)) loadExistingRange()
        })
    }

    @Composable
    private fun CorrectionScreen() {
        val state by model.state.collectAsState()
        val employees = state.employees
        val statuses = state.statuses
        val selectedEmployeeIndex = state.selectedEmployeeIndex
        val statusIndex = state.statusIndex
        val startDateStr = state.startDateStr
        val endDateStr = state.endDateStr
        val existingRecords = state.existingRecords
        val reason = state.reason
        val busy = state.busy
        val exceptionalMode = state.exceptionalMode
        TamamScreen("استدراك حالة سابقة", "فردي فقط — اليوم والتسعة الأيام السابقة") {
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item { TamamCard {
                    TamamSectionHeader("الفرد والفترة")
                    TamamBanner("ضوابط الاستدراك", "يجوز استدراك إجازة أو إذن للأيام المحددة دون إنشاء منحة جديدة، ولا يُلغى أي اعتماد سابق. يلي آخر يوم مستدرك حالة (؟) ما لم يوجد اعتماد محفوظ.", TamamBannerTone.INFO)
                    if (state.canExceptional) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Checkbox(checked = exceptionalMode, onCheckedChange = model::exceptional, enabled = !busy)
                            Text("استدراك استثنائي لشهر مغلق نهائيا")
                        }
                    }
                    if (employees.isNotEmpty()) TamamSelect("الفرد", employees.indices.toList(), selectedEmployeeIndex, { i -> employees[i].let { "${it.employeeCode} | ${it.rank} ${it.fullName}" } }, !busy) { if (model.selectEmployee(it)) loadExistingRange() }
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val startButton: @Composable (Modifier) -> Unit = { modifier ->
                            TamamDateButton(startDateStr, onSelected = { if (model.startDate(it)) loadExistingRange() }, enabled = !busy, modifier = modifier) { Text("من: $startDateStr") }
                        }
                        val endButton: @Composable (Modifier) -> Unit = { modifier ->
                            TamamDateButton(endDateStr, onSelected = { if (model.endDate(it)) loadExistingRange() }, enabled = !busy, modifier = modifier) { Text("إلى: $endDateStr") }
                        }
                        if (maxWidth < 340.dp || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale) {
                            Column(verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                                startButton(Modifier.fillMaxWidth())
                                endButton(Modifier.fillMaxWidth())
                            }
                        } else Row(horizontalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                            startButton(Modifier.weight(1f))
                            endButton(Modifier.weight(1f))
                        }
                    }
                } }
                item { TamamCard {
                    TamamSectionHeader("الحالات المقيدة حاليا")
                    Text(existingRecords, style = MaterialTheme.typography.bodyMedium)
                } }
                item { TamamCard {
                    TamamSectionHeader("الحالة الجديدة والسبب")
                    if (statuses.isNotEmpty()) TamamSelect("الحالة المستدركة", statuses.indices.toList(), statusIndex, { i -> statuses[i].let { "${it.name} (${it.symbol})" } }, !busy) { model.selectStatus(it) }
                    OutlinedTextField(reason, model::reason, label = { Text(if (exceptionalMode) "سبب الاستدراك الاستثنائي (إلزامي)" else "سبب الاستدراك (اختياري)") }, enabled = !busy, modifier = Modifier.fillMaxWidth())
                    Button(onClick = { previewCorrection() }, enabled = !busy && employees.isNotEmpty() && statuses.isNotEmpty(), modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight), shape = MaterialTheme.shapes.small) { Text("معاينة الاستدراك ثم الاعتماد") }
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                } }
            }
        }
    }

    private fun previewCorrection() {
        val request = model.beginPreview(activeUser?.let { it.sessionOwnerId to it.authVersion }) ?: return
        runAuthorizedTask(task = { repo.previewPastCorrectionImpact(request.employeeId, request.start, request.end, request.statusId, request.reason, request.exceptional) }, onResult = { result ->
            if (!model.isPending(request)) return@runAuthorizedTask
            result.onSuccess { impact ->
                val previewDetails = model.acceptPreview(request, impact) ?: run {
                    model.cancelPreview(request)
                    UiHelper.showNotice(this, "تعذر التحقق من معاينة الاستدراك؛ أعد المحاولة")
                    return@onSuccess
                }
                showMessage("مراجعة الأثر قبل اعتماد الاستدراك", previewDetails,
                    positive = "اعتماد", negative = "إلغاء", onCancel = { model.cancelPreview(request) }) {
                        if (!verifySessionOrRedirect() || !model.beginCommit(request, impact.signature, activeUser?.let { it.sessionOwnerId to it.authVersion })) {
                            model.cancelPreview(request)
                            return@showMessage
                        }
                        runAuthorizedTask(task = {
                            repo.applyPastCorrection(employeeId = request.employeeId, startDateStr = request.start, endDateStr = request.end,
                                newStatusId = request.statusId, reason = request.reason, exceptionalClosedMonthOverride = request.exceptional, expectedPreviewSignature = impact.signature)
                        }, onResult = commitResult@{ committed ->
                            if (!model.finishCommit(request)) return@commitResult
                            committed.onSuccess { updated -> loadExistingRange(); UiHelper.showNotice(this, "نجح استدراك وإعادة احتساب $updated سجل مع حفظ سجل العمليات", playSound = true) }
                                .onFailure { UiHelper.showNotice(this, UserFacingErrors.message(it, "تعذر اعتماد الاستدراك")) }
                        })
                }
            }.onFailure { model.cancelPreview(request); UiHelper.showNotice(this, UserFacingErrors.message(it, "تعذر معاينة الاستدراك")) }
        })
    }

    private fun loadExistingRange() {
        val request = model.beginRange() ?: return
        runAuthorizedTask(task = { repo.getEmployeeAttendanceInRange(request.employeeId, request.start, request.end) }, onResult = { result ->
            model.finishRange(request, result)
        })
    }

    override fun onDestroy() {
        if (::model.isInitialized) model.clearView()
        super.onDestroy()
    }
}
