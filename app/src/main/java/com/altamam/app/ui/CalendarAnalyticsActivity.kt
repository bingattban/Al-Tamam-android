package com.altamam.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import com.altamam.app.ui.compose.*
import com.altamam.app.R

import android.os.Bundle
import androidx.lifecycle.ViewModelProvider
import com.altamam.app.ui.state.CalendarAnalyticsViewModel
import com.altamam.app.model.MonthlyEmployeeRow
import com.altamam.app.util.DateUtils
import com.altamam.app.util.UiHelper
import java.time.YearMonth

/**
 * Sections 13 & 14: Color-Coded Attendance Calendar (Employee or Shift + overlap/pending detection)
 * + Analytics with Shift & Period-to-Period Comparison.
 */
class CalendarAnalyticsActivity : BaseAuthActivity() {

    private lateinit var model: CalendarAnalyticsViewModel

    override fun onDestroy() {
        if (::model.isInitialized) model.clearView()
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        val user = activeUser ?: return
        model = ViewModelProvider(this)[CalendarAnalyticsViewModel::class.java]
        model.openView(user)
        setContentView(ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { AlTamamTheme { CalendarScreen(); MessageDialogs() } }
        })
        val request = model.beginOptions() ?: return
        runAuthorizedTask(task = { repo.listEmployeesForReporting("0001-01-01", DateUtils.todayStr()) to repo.listShifts(includeEmptyUnassigned = false) }, onResult = { result ->
            if (model.finishOptions(request, result) && result.isSuccess) { renderCalendar(); renderAnalytics() }
        })
    }

    @Composable
    private fun CalendarScreen() {
        var analyticsTab by remember { mutableStateOf(false) }
        val state by model.state.collectAsState()
        val employees = state.employees; val shifts = state.shifts
        val selectedMonth = state.selectedMonth; val selectedEmpIndex = state.selectedEmpIndex
        val selectedCalendarShiftId = state.selectedCalendarShiftId
        val selectedAnalyticsShiftId = state.selectedAnalyticsShiftId
        val selectedAnalyticsEmployeeId = state.selectedAnalyticsEmployeeId
        val compareStartA = state.compareStartA; val compareEndA = state.compareEndA
        val compareStartB = state.compareStartB; val compareEndB = state.compareEndB
        val calendarLoading = state.calendarLoading; val calendarError = state.calendarError
        val analyticsLoading = state.analyticsLoading; val analyticsError = state.analyticsError
        val individualRow = state.individualRow; val shiftRows = state.shiftRows; val summaries = state.summaries
        val employeeById = remember(employees) { employees.associateBy { it.id } }
        val shiftById = remember(shifts) { shifts.associateBy { it.id } }
        TamamScreen("التقويم والتحليلات", "متابعة الحالات ومقارنة الفترات") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!analyticsTab) Button(onClick = { analyticsTab = false }, modifier = Modifier.weight(1f)) { Text("التقويم") }
                else OutlinedButton(onClick = { analyticsTab = false }, modifier = Modifier.weight(1f)) { Text("التقويم") }
                if (analyticsTab) Button(onClick = { analyticsTab = true }, modifier = Modifier.weight(1f)) { Text("التحليلات") }
                else OutlinedButton(onClick = { analyticsTab = true }, modifier = Modifier.weight(1f)) { Text("التحليلات") }
            }
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!analyticsTab) {
                    item { TamamCard {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { model.changeCalendar { current -> current.copy(selectedMonth = current.selectedMonth.minusMonths(1)) }; renderCalendar() }) { Text("السابق") }
                            Text(DateUtils.formatYearMonthArabic(selectedMonth), modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                            TextButton(onClick = { model.changeCalendar { current -> current.copy(selectedMonth = current.selectedMonth.plusMonths(1)) }; renderCalendar() }) { Text("التالي") }
                        }
                        TamamSelect<String?>("نوع التقويم", listOf(null) + shifts.map { it.id }, selectedCalendarShiftId, { id -> shiftById[id]?.let { "شفت: ${it.name}" } ?: "عرض فردي" }) { model.changeCalendar { current -> current.copy(selectedCalendarShiftId = it) }; renderCalendar() }
                        if (selectedCalendarShiftId == null && employees.isNotEmpty()) TamamSelect("الفرد", employees.indices.toList(), selectedEmpIndex, { i -> employees[i].let { "${it.employeeCode} — ${it.fullName}" } }) { model.changeCalendar { current -> current.copy(selectedEmpIndex = it) }; renderCalendar() }
                        TamamSectionHeader("دليل رموز التقويم", iconRes = R.drawable.ic_tamam_calendar)
                        Text("! سجل ناقص | … يوم مستقبلي | · شفت آخر | - خارج القوة", style = MaterialTheme.typography.bodySmall)
                    } }
                    if (calendarLoading) item { Text("جاري تحميل التقويم...", style = MaterialTheme.typography.bodySmall); LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    calendarError?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.error) } }
                    if (!calendarLoading && calendarError == null) {
                        if (selectedCalendarShiftId == null) item { EmployeeCalendar(selectedMonth, individualRow) }
                        else {
                            if (shiftRows.isEmpty()) item { Text("لا يوجد أفراد في هذا الشفت خلال الشهر المحدد.") }
                            else item { Text("ملخص أفراد الشفت (${shiftRows.size})", style = MaterialTheme.typography.titleMedium) }
                            items(shiftRows, key = { it.employeeId }) { r -> ShiftCalendarRow(selectedMonth, r) }
                            if (shiftRows.isNotEmpty()) item { OverlapNotes(selectedMonth, shiftRows) }
                        }
                    }
                } else {
                    item { TamamCard {
                        TamamSectionHeader("نطاق التحليل", iconRes = R.drawable.ic_tamam_filter)
                        TamamSelect<String?>("الشفت", listOf(null) + shifts.map { it.id }, selectedAnalyticsShiftId, { id -> shiftById[id]?.name ?: "جميع الشفتات" }) { model.changeAnalytics { current -> current.copy(selectedAnalyticsShiftId = it) }; renderAnalytics() }
                        TamamSelect<String?>("الفرد", listOf(null) + employees.map { it.id }, selectedAnalyticsEmployeeId, { id -> employeeById[id]?.let { "${it.employeeCode} — ${it.fullName}" } ?: "جميع الأفراد" }) { model.changeAnalytics { current -> current.copy(selectedAnalyticsEmployeeId = it) }; renderAnalytics() }
                        TamamSectionHeader("الفترة الأولى", iconRes = R.drawable.ic_tamam_date)
                        DateRange(compareStartA, compareEndA, { model.changeAnalytics { current -> current.copy(compareStartA = it) }; renderAnalytics() }, { model.changeAnalytics { current -> current.copy(compareEndA = it) }; renderAnalytics() })
                        TamamSectionHeader("الفترة الثانية", iconRes = R.drawable.ic_tamam_date)
                        DateRange(compareStartB, compareEndB, { model.changeAnalytics { current -> current.copy(compareStartB = it) }; renderAnalytics() }, { model.changeAnalytics { current -> current.copy(compareEndB = it) }; renderAnalytics() })
                        Text("المقارنة بالأيام المسجلة فعليا؛ الحالات المعلقة والسجلات الناقصة منفصلة.")
                    } }
                    if (analyticsLoading) item { Text("جاري مقارنة الفترات...", style = MaterialTheme.typography.bodySmall); LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    analyticsError?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.error) } }
                    summaries?.let { (summary, comparison) -> item { AnalyticsCards(summary, comparison) } }
                }
            }
        }
    }

    @Composable
    private fun DateRange(from: String, to: String, onFrom: (String) -> Unit, onTo: (String) -> Unit) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth < 340.dp || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale) {
                Column(verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                    TamamDateButton(from, onSelected = onFrom, modifier = Modifier.fillMaxWidth()) { Text("من: $from") }
                    TamamDateButton(to, onSelected = onTo, modifier = Modifier.fillMaxWidth()) { Text("إلى: $to") }
                }
            } else Row(horizontalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                TamamDateButton(from, onSelected = onFrom, modifier = Modifier.weight(1f)) { Text("من: $from") }
                TamamDateButton(to, onSelected = onTo, modifier = Modifier.weight(1f)) { Text("إلى: $to") }
            }
        }
    }

    private fun renderCalendar() {
        val request = model.beginCalendar() ?: return
        val month = request.month; val shiftId = request.shiftId; val emp = request.employee
        if (shiftId != null) {
            runAuthorizedTask(task = { repo.getMonthlyRoster(month, shiftIdFilter = shiftId) }, latestKey = "calendar", onResult = { result -> model.finishCalendar(request, result) })
        } else if (emp != null) {
            runAuthorizedTask(task = { repo.getMonthlyRoster(month, employeeIdFilter = emp.id) }, latestKey = "calendar", onResult = { result -> model.finishCalendar(request, result) })
        }
    }

    @Composable
    private fun DayBadge(symbol: String, status: com.altamam.app.model.AttendanceStatus?, modifier: Modifier = Modifier) {
        val ext = LocalAlTamamColors.current
        val bg = status?.let { androidx.compose.ui.graphics.Color(UiHelper.parseColorSafe(it.colorHex)) }
            ?: if (symbol == "!") ext.warningContainer else MaterialTheme.colorScheme.surfaceVariant
        val fg = status?.let { androidx.compose.ui.graphics.Color(UiHelper.parseColorSafe(it.textColorHex)) }
            ?: if (symbol == "!") ext.warning else MaterialTheme.colorScheme.onSurfaceVariant
        val description = when (symbol) {
            "!" -> "سجل ناقص"
            "…" -> "يوم مستقبلي"
            "·" -> "شفت آخر"
            "-" -> "خارج القوة"
            else -> status?.name ?: symbol
        }
        Surface(modifier = modifier.semantics { contentDescription = description }, color = bg, contentColor = readableForeground(fg, bg), shape = MaterialTheme.shapes.extraSmall) {
            Text(symbol, Modifier.padding(vertical = 6.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }

    @Composable
    private fun CalendarWeekdayHeader() {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (day in listOf("س", "ح", "ن", "ث", "ر", "خ", "ج")) {
                Surface(modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer, shape = MaterialTheme.shapes.extraSmall) {
                    Text(day, Modifier.padding(vertical = 6.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }

    @Composable
    private fun EmployeeCalendar(month: YearMonth, rosterRow: MonthlyEmployeeRow?) {
        TamamCard {
            TamamSectionHeader(rosterRow?.fullName ?: "لا توجد عضوية في هذا الشهر", iconRes = R.drawable.ic_tamam_person)
            CalendarWeekdayHeader()
            for (week in DateUtils.calendarWeeks(month)) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (dNum in week) {
                        if (dNum == null) { Spacer(Modifier.weight(1f)); continue }
                        val status = rosterRow?.dayStatuses?.get(dNum)
                        val record = rosterRow?.dayRecords?.get(dNum)
                        val symbol = rosterRow?.daySymbol(dNum) ?: "-"
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(dNum.toString(), style = MaterialTheme.typography.bodySmall)
                            if (status != null && record != null) {
                                androidx.compose.material3.Surface(onClick = {
                                    showMessage("${DateUtils.formatDate(month.atDay(dNum))} — ${rosterRow?.fullName.orEmpty()}", "الحالة: ${status.name} (${status.symbol})\n${record.reason.orEmpty()}", positive = "إغلاق")
                                }, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraSmall) { DayBadge(symbol, status, Modifier.fillMaxWidth()) }
                            } else DayBadge(symbol, status, Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun ShiftCalendarRow(month: YearMonth, r: MonthlyEmployeeRow) {
        TamamCard {
            TamamSectionHeader("${r.rank} ${r.fullName}", iconRes = R.drawable.ic_tamam_person)
            Text(r.dayStatuses.values.groupingBy { it.symbol }.eachCount().entries.joinToString(" | ") { "${it.key}: ${it.value}" }.ifBlank { "لا سجلات" })
            if (r.missingEligibleDays.isNotEmpty()) Text("سجلات ناقصة: ${r.missingEligibleDays.size}")
            CalendarWeekdayHeader()
            for (week in DateUtils.calendarWeeks(month)) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (day in week) {
                        if (day == null) { Spacer(Modifier.weight(1f)); continue }
                        val status = r.dayStatuses[day]
                        val symbol = if (day in r.outsideSelectedShiftDays) "·" else r.daySymbol(day)
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(day.toString(), style = MaterialTheme.typography.bodySmall)
                            DayBadge(symbol, status, Modifier.fillMaxWidth())
                        }
                    }
                }
            }
            TextButton(onClick = { UiHelper.showEmployeeProfileDialog(this@CalendarAnalyticsActivity, r.employeeId) }) { Text("الملف الشخصي") }
        }
    }

    @Composable
    private fun OverlapNotes(month: YearMonth, roster: List<MonthlyEmployeeRow>) {
        val overlapNotes = remember(month, roster) {
            buildList {
                for (d in 1..month.lengthOfMonth()) {
                    val leaveOrPermNames = roster.filter { it.dayStatuses[d]?.codeKey in setOf("leave", "permission") }.map { it.fullName }
                    val pendingNames = roster.filter { it.dayStatuses[d]?.isSmartPending == true }.map { it.fullName }
                    if (leaveOrPermNames.size >= 2) add("يوم $d: تزامن إجازات/أذونات لـ ${leaveOrPermNames.size} أفراد (${leaveOrPermNames.take(3).joinToString("، ")}) — ليس تعارضا بالضرورة")
                    if (pendingNames.isNotEmpty()) add("يوم $d: حالات معلقة (؟) لـ ${pendingNames.size} أفراد")
                }
            }
        }
        if (overlapNotes.isNotEmpty()) TamamCard {
            TamamSectionHeader("ملاحظات التزامن والحالات المعلقة", iconRes = R.drawable.ic_tamam_warning)
            overlapNotes.forEach { Text(it) }
        }
    }

    private fun renderAnalytics() {
        val request = model.beginAnalytics() ?: return
        val shift = request.shift; val employee = request.employee
        val aStart = request.aStart; val aEnd = request.aEnd
        val bStart = request.bStart; val bEnd = request.bEnd
        runAuthorizedTask(task = {
            val summary = repo.getAnalytics(aStart, aEnd, shift, employee)
            val comparison = repo.getAnalytics(bStart, bEnd, shift, employee)
            summary to comparison
        }, latestKey = "analytics", onResult = { result -> model.finishAnalytics(request, result) })
    }

    @Composable
    private fun ComparisonValue(label: String, value: Int, modifier: Modifier = Modifier, scale: Int, first: Boolean) {
        val colors = MaterialTheme.colorScheme
        val container = if (first) colors.primaryContainer else colors.secondaryContainer
        val foreground = if (first) colors.onPrimaryContainer else colors.onSecondaryContainer
        val fraction = if (scale > 0) (value.toFloat() / scale).coerceIn(0f, 1f) else 0f
        Surface(modifier = modifier, color = container, contentColor = foreground, shape = MaterialTheme.shapes.small) {
            Column(Modifier.padding(TamamDesignTokens.sectionGap), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.headingGap)) {
                Text(label, style = MaterialTheme.typography.labelMedium)
                Text(value.toString(), style = MaterialTheme.typography.titleLarge)
                Box(Modifier.fillMaxWidth().height(6.dp).clip(MaterialTheme.shapes.extraSmall).background(foreground.copy(alpha = 0.14f))) {
                    if (fraction > 0f) Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(foreground))
                }
            }
        }
    }

    @Composable
    private fun AnalyticsCards(summary: com.altamam.app.model.AnalyticsSummary, comparison: com.altamam.app.model.AnalyticsSummary) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TamamCard {
                TamamSectionHeader("مقارنة الفترات", iconRes = R.drawable.ic_tamam_report)
                Text("الأولى: ${summary.startDate} إلى ${summary.endDate}")
                Text("الثانية: ${comparison.startDate} إلى ${comparison.endDate}")
                Text("الأشرطة تقارن العدد داخل كل بند فقط.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val customA = summary.totalRecordedDays - summary.presentDays - summary.absentDays - summary.leaveDays - summary.permissionDays - summary.pendingDays
                val customB = comparison.totalRecordedDays - comparison.presentDays - comparison.absentDays - comparison.leaveDays - comparison.permissionDays - comparison.pendingDays
                listOf(Triple("إجمالي الأيام", summary.totalRecordedDays, comparison.totalRecordedDays), Triple("موجود", summary.presentDays, comparison.presentDays), Triple("غياب", summary.absentDays, comparison.absentDays), Triple("إجازة", summary.leaveDays, comparison.leaveDays), Triple("إذن", summary.permissionDays, comparison.permissionDays), Triple("معلق (؟)", summary.pendingDays, comparison.pendingDays), Triple("سجلات مستحقة ناقصة", summary.missingEligibleDays, comparison.missingEligibleDays), Triple("حالات مخصصة", customA, customB)).forEach { (label, a, b) ->
                    HorizontalDivider()
                    Column(verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.headingGap)) {
                        Text(label, style = MaterialTheme.typography.titleSmall)
                        val scale = maxOf(a, b, 0)
                        BoxWithConstraints(Modifier.fillMaxWidth()) {
                            if (maxWidth < 280.dp || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale) {
                                Column(verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.headingGap)) {
                                    ComparisonValue("الأولى", a, Modifier.fillMaxWidth(), scale = scale, first = true)
                                    ComparisonValue("الثانية", b, Modifier.fillMaxWidth(), scale = scale, first = false)
                                }
                            } else Row(horizontalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                                ComparisonValue("الأولى", a, Modifier.weight(1f), scale = scale, first = true)
                                ComparisonValue("الثانية", b, Modifier.weight(1f), scale = scale, first = false)
                            }
                        }
                    }
                }
            }
            if (summary.statusBreakdown.isNotEmpty()) TamamCard {
                TamamSectionHeader("أكثر الحالات تكرارا — الفترة الأولى", iconRes = R.drawable.ic_tamam_report)
                summary.statusBreakdown.forEach { (st, cnt) ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                        DayBadge(st.symbol, st, Modifier.widthIn(min = 36.dp))
                        Column(Modifier.weight(1f)) {
                            Text(st.name, style = MaterialTheme.typography.titleSmall)
                            Text("$cnt يوم", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            val firstByShift = summary.byShift.associateBy { it.shiftName }
            val secondByShift = comparison.byShift.associateBy { it.shiftName }
            val comparableShiftNames = (firstByShift.keys + secondByShift.keys).distinct().sorted()
            if (comparableShiftNames.isNotEmpty()) TamamCard {
                TamamSectionHeader("مقارنة الشفتات: الأولى / الثانية", iconRes = R.drawable.ic_tamam_people)
                comparableShiftNames.forEach { name ->
                    val a = firstByShift[name]; val b = secondByShift[name]
                    Text(name, style = MaterialTheme.typography.titleSmall)
                    Text("الإجمالي ${a?.totalRecordedDays ?: 0} / ${b?.totalRecordedDays ?: 0} | م ${a?.presentDays ?: 0}/${b?.presentDays ?: 0} | غ ${a?.absentDays ?: 0}/${b?.absentDays ?: 0} | ج ${a?.leaveDays ?: 0}/${b?.leaveDays ?: 0} | ن ${a?.permissionDays ?: 0}/${b?.permissionDays ?: 0} | ؟ ${a?.pendingDays ?: 0}/${b?.pendingDays ?: 0} | مخصصة ${a?.customDays ?: 0}/${b?.customDays ?: 0}")
                    HorizontalDivider()
                }
            }
        }
    }
}
