package com.altamam.app.ui

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import androidx.fragment.app.DialogFragment
import com.altamam.app.AlTamamApp
import com.altamam.app.R
import com.altamam.app.model.EmployeeProfileData
import com.altamam.app.ui.state.EmployeeProfileState
import com.altamam.app.ui.state.ProfilePeriodRequest
import com.altamam.app.ui.compose.*
import com.altamam.app.util.DateUtils
import com.altamam.app.util.UiHelper

/** Read-only profile. The fragment argument is only the stable employee ID; no private data is saved in UI state. */
class EmployeeProfileDialog : DialogFragment() {
    private val model = EmployeeProfileState()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        ComposeView(requireContext()).apply {
            isSaveEnabled = false
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { AlTamamTheme { ProfileContent() } }
        }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        super.onCreateDialog(savedInstanceState).also { it.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }

    override fun onStart() {
        super.onStart()
        dialog?.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setBackgroundDrawableResource(android.R.color.transparent)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val host = activity as? BaseAuthActivity ?: return
        val id = arguments?.getString(ARG_ID) ?: return
        val today = DateUtils.today()
        val request = model.open(id, DateUtils.formatDate(today.withDayOfMonth(1)), DateUtils.formatDate(today))
        host.runAuthorizedTask({ AlTamamApp.instance.repository.getEmployeeProfile(id) }) { result ->
            model.finishProfile(request, result)?.let(::refreshPeriodReport)
        }
    }

    override fun onDestroyView() {
        model.close()
        super.onDestroyView()
    }

    @Composable
    private fun ProfileContent() {
        val state by model.state.collectAsState()
        Surface(Modifier.padding(12.dp).fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(TamamDesignTokens.cardPadding), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                Text("الملف الشخصي للموظف", style = MaterialTheme.typography.titleLarge)
                Text("للقراءة فقط", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val p = state.profile
                val msg = state.error
                when {
                    msg != null -> TamamBanner("تعذر تحميل الملف", msg, TamamBannerTone.DANGER)
                    p == null -> TamamLoadingState("جاري تحميل ملف الموظف...")
                    else -> ProfileDetails(p, state.from, state.to, state.periodLines, state.periodLoading, state.periodError)
                }
                TextButton(onClick = { dismiss() }, modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("إغلاق") }
            }
        }
    }

    @Composable
    private fun ProfileDetails(profile: EmployeeProfileData, pStart: String, pEnd: String, periodLines: List<String>, periodLoading: Boolean, periodError: Boolean) {
        val emp = profile.employee
        val contentHeight = (LocalConfiguration.current.screenHeightDp - 180).coerceIn(120, 480).dp
        LazyColumn(Modifier.heightIn(max = contentHeight).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
            item {
                TamamCard {
                    Text(emp.fullName, style = MaterialTheme.typography.titleLarge)
                    Text("الرتبة: ${emp.rank}", style = MaterialTheme.typography.bodyMedium)
                    Text("الرقم (ع): ${emp.employeeCode}")
                    Text("الشفت الحالي: ${emp.shiftName}")
                    Text("تاريخ الإدراج: ${emp.joinedDate}")
                    Text("حالة العضوية: ${if (emp.isActive) "نشط ضمن القوة" else "مُزال بتاريخ ${emp.removedDate ?: "-"}"}")
                    if (profile.currentStatus != null) {
                        Text("الحالة الحالية", style = MaterialTheme.typography.labelLarge)
                        TamamStatusPill("${profile.currentStatus.name} (${profile.currentStatus.symbol})",
                            Color(UiHelper.parseColorSafe(profile.currentStatus.colorHex)), Color(UiHelper.parseColorSafe(profile.currentStatus.textColorHex)))
                        profile.currentStreak?.let { Text("المدة المتصلة الحالية: ${it.formatArabic()}") }
                    } else {
                        Text("لا توجد حالة يومية متاحة", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (profile.membershipPeriods.isNotEmpty()) {
                item { TamamSectionHeader("فترات العضوية", iconRes = R.drawable.ic_tamam_history) }
                items(profile.membershipPeriods) { period -> TamamCard { Text("بداية العضوية: ${period.startDate}"); Text("نهاية العضوية: ${period.endDate ?: "مستمرة"}", style = MaterialTheme.typography.bodySmall) } }
            }
            item {
                TamamCard {
                    TamamSectionHeader("تقرير قابل للتصفية بالفترة", iconRes = R.drawable.ic_tamam_filter)
                    Text("اختر بداية الفترة ونهايتها لعرض السجلات والمدد.", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = {
                        val today = DateUtils.today()
                        model.changePeriod(DateUtils.formatDate(today.withDayOfMonth(1)), DateUtils.formatDate(today))?.let(::refreshPeriodReport)
                    }, modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("الشهر الحالي حتى اليوم") }
                    OutlinedButton(onClick = {
                        val today = DateUtils.today()
                        model.changePeriod(DateUtils.formatDate(today.minusDays(6)), DateUtils.formatDate(today))?.let(::refreshPeriodReport)
                    }, modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("آخر 7 أيام") }
                    TamamDateButton(pStart, onSelected = { model.changePeriod(it, model.state.value.to)?.let(::refreshPeriodReport) }, modifier = Modifier.fillMaxWidth()) { Text("من: $pStart") }
                    TamamDateButton(pEnd, onSelected = { model.changePeriod(model.state.value.from, it)?.let(::refreshPeriodReport) }, modifier = Modifier.fillMaxWidth()) { Text("إلى: $pEnd") }
                }
            }
            if (periodLoading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            items(periodLines) { line -> Text(line, style = MaterialTheme.typography.bodyMedium, color = if (periodError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface) }
            if (periodError) item {
                OutlinedButton(onClick = { model.retryPeriod()?.let(::refreshPeriodReport) }, modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("إعادة تحميل تقرير الفترة") }
            }
            item { TamamSectionHeader("إجمالي مدد الحالات المسجلة (تاريخياً)", iconRes = R.drawable.ic_tamam_report) }
            if (profile.statusTotals.isEmpty()) item { Text("لا توجد سجلات بعد") }
            items(profile.statusTotals) { (st, cnt) -> TamamCard {
                TamamStatusPill("${st.name} (${st.symbol})", Color(UiHelper.parseColorSafe(st.colorHex)), Color(UiHelper.parseColorSafe(st.textColorHex)))
                Text("$cnt يوم", style = MaterialTheme.typography.titleMedium)
            } }
            item { TamamSectionHeader("السجل التاريخي (التنقلات وتغييرات البيانات)", iconRes = R.drawable.ic_tamam_history) }
            if (profile.history.isEmpty()) item { Text("لا توجد تغييرات تاريخية") }
            items(profile.history) { h -> TamamCard {
                Text("تاريخ السريان: ${h.effectiveDate}", style = MaterialTheme.typography.titleSmall)
                Text(h.fullName, style = MaterialTheme.typography.bodyMedium)
                Text("الرتبة: ${h.rank} | الرقم (ع): ${h.employeeCode}", style = MaterialTheme.typography.bodySmall)
                Text("الشفت: ${h.shiftName}", style = MaterialTheme.typography.bodySmall)
                Text("بواسطة: ${h.changedByName}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } }
            item { TamamSectionHeader("آخر السجلات اليومية", iconRes = R.drawable.ic_tamam_calendar) }
            if (profile.recentDailyLogs.isEmpty()) item { Text("لا توجد سجلات يومية") }
            items(profile.recentDailyLogs) { (rec, st) -> TamamCard {
                Text(rec.attendanceDate, style = MaterialTheme.typography.titleSmall)
                TamamStatusPill("${st.name} (${st.symbol})", Color(UiHelper.parseColorSafe(st.colorHex)), Color(UiHelper.parseColorSafe(st.textColorHex)))
                Text("الاعتماد: ${rec.approvedByName ?: "النظام"}", style = MaterialTheme.typography.bodySmall)
            } }
        }
    }

    private fun refreshPeriodReport(request: ProfilePeriodRequest) {
        val employeeId = request.employeeId
        val from = request.from
        val to = request.to
        val host = activity as? BaseAuthActivity ?: return
        val repo = AlTamamApp.instance.repository
        host.runAuthorizedTask({
            val (rep, periodLogs) = repo.getEmployeePeriodDetails(employeeId, from, to)
            buildString {
                append("الفترة: $from إلى $to (أيام مقيدة: ${rep.recordedDays} | خارج القوة: ${rep.outOfForceDays} | سجلات ناقصة: ${rep.missingEligibleDays})\n")
                if (periodLogs.isNotEmpty()) {
                    append("\nسجل الحالات اليومية للفترة:\n")
                    for ((rec, st) in periodLogs) {
                        append("• ${rec.attendanceDate}: ${st.name} (${st.symbol})")
                        if (st.isSmartPending) append(" — ${when (rec.pendingOriginType) {
                            "permission" -> "انتهى الإذن"
                            "leave" -> "انتهت الإجازة"
                            else -> "بانتظار تحديد الحالة"
                        }}")
                        append("\n")
                    }
                }
                if (rep.buckets.isEmpty()) append("لا توجد سجلات حالة في هذه الفترة")
                else for (b in rep.buckets) append("• ${b.labelOverride ?: b.status.name} (${b.status.symbol}): ${b.totalDays} يوم\n")
            }.trimEnd().lines().filter { it.isNotBlank() }
        }) { result ->
            model.finishPeriod(request, result)?.let(::refreshPeriodReport)
        }
    }

    companion object {
        private const val ARG_ID = "employee_id"
        internal const val TAG = "employee_profile"
        internal fun newInstance(employeeId: String) = EmployeeProfileDialog().apply {
            arguments = Bundle().apply { putString(ARG_ID, employeeId) }
        }
    }
}
