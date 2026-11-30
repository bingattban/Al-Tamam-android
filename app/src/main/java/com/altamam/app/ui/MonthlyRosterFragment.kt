package com.altamam.app.ui

import com.altamam.app.util.ExportPresentation
import com.altamam.app.model.DomainException
import com.altamam.app.model.UserFacingErrors
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.zIndex
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.launch
import com.altamam.app.ui.state.MonthlyScrollPolicy
import androidx.compose.foundation.ScrollState
import androidx.compose.ui.draw.clipToBounds
import com.altamam.app.AlTamamApp
import com.altamam.app.R
import com.altamam.app.ui.compose.*
import com.altamam.app.ui.state.MonthlyRosterViewModel
import com.altamam.app.ui.state.MonthlyExportSnapshot
import com.altamam.app.ui.state.MONTHLY_PAGE_SIZE
import com.altamam.app.util.DateUtils
import com.altamam.app.util.ExcelHelper
import com.altamam.app.util.AppDiagnostics
import com.altamam.app.util.AppDiagnostics.Operation
import com.altamam.app.util.GuardedFileTransfer
import com.altamam.app.util.UiHelper
import java.time.YearMonth
import java.util.concurrent.Future

/** Monthly roster: read-only Compose grid with pinned employee column and unchanged historical export contract. */
class MonthlyRosterFragment : Fragment() {
    private val pageSize = MONTHLY_PAGE_SIZE
    private val model: MonthlyRosterViewModel by lazy {
        val app = AlTamamApp.instance
        ViewModelProvider(this, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                require(modelClass == MonthlyRosterViewModel::class.java)
                return MonthlyRosterViewModel(
                    sessionOwner = { app.sessionManager.currentUser?.let { it.sessionOwnerId to it.authVersion } },
                    requireActiveSession = app.authGateway::requireActiveSession,
                    tabStateStore = app.tabStateStore,
                    listShifts = { app.catalogGateway.listShifts(includeEmptyUnassigned = false) },
                    readRoster = { month, shift, query, page, size -> app.rosterGateway.getMonthlyRosterPage(month, shift, query, page, size) },
                    submitRead = app.executors::submitRead,
                    postMain = app.executors::postMain,
                    postMainDelayed = app.executors::postMainDelayed,
                    removeMainCallbacks = app.executors::removeMainCallbacks
                ) as T
            }
        })[MonthlyRosterViewModel::class.java]
    }
    private var exportSnapshot: MonthlyExportSnapshot? = null
    private var exportTask: Future<*>? = null
    private var exportBusy by mutableStateOf(false)
    @Volatile private var exportGeneration = 0L

    private val exportExcelLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
    ) { uri ->
        val snapshot = exportSnapshot
        exportSnapshot = null
        if (uri == null || snapshot == null) { exportBusy = false; return@registerForActivityResult }
        val ctx = context?.applicationContext ?: run { exportBusy = false; return@registerForActivityResult }
        val generation = exportGeneration
        val checkAccess: () -> Unit = {
            if (generation != exportGeneration) throw DomainException("أغلقت شاشة التصدير")
            val user = AlTamamApp.instance.authGateway.requireActiveSession()
            if (!(user.sessionOwnerId == snapshot.userId && user.authVersion == snapshot.authVersion)) throw DomainException("تغيرت جلسة المستخدم؛ أعد اختيار التصدير")
        }
        exportTask = AlTamamApp.instance.executors.submitIo {
            val result = runCatching {
                AppDiagnostics.track(Operation.MONTHLY_EXCEL_EXPORT) {
                    GuardedFileTransfer.staged(ctx.cacheDir, ".xlsx", checkAccess, generate = { file ->
                        checkAccess()
                        val allRows = AlTamamApp.instance.sessionManager.withOwner(snapshot.userId to snapshot.authVersion) {
                            AlTamamApp.instance.rosterGateway.getMonthlyRoster(snapshot.month, snapshot.shiftId, snapshot.searchQuery)
                        }
                        checkAccess()
                        file.outputStream().use { out ->
                            ExcelHelper.exportMonthlyRosterToXlsx(out, snapshot.month, allRows, snapshot.shiftLabel, checkAccess)
                        }
                    }, publish = { file ->
                        checkAccess()
                        val stream = ctx.contentResolver.openOutputStream(uri, "wt")
                            ?: throw DomainException("تعذر فتح ملف Excel المختار للكتابة")
                        stream.use { out -> file.inputStream().use { GuardedFileTransfer.copy(it, out, checkAccess) } }
                    })
                }
            }
            AlTamamApp.instance.executors.postMain {
                if (generation != exportGeneration || !isAdded || view == null) return@postMain
                exportTask = null
                exportBusy = false
                val active = runCatching { AlTamamApp.instance.authGateway.requireActiveSession() }.getOrNull()
                if (active == null || active.sessionOwnerId != snapshot.userId || active.authVersion != snapshot.authVersion) return@postMain
                result.onSuccess { UiHelper.showNotice(requireContext(), "تم تصدير كشف التمام الشهري بنجاح", playSound = true) }
                    .onFailure { UiHelper.showNotice(requireContext(), UserFacingErrors.message(it, "فشل تصدير Excel؛ يرجى إعادة المحاولة")) }
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        model.bindView()
        return ComposeView(requireContext()).apply {
            id = com.altamam.app.R.id.compose_monthly
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { AlTamamTheme { MonthlyScreen() } }
        }
    }

    @Composable
    private fun MonthlyScreen() {
        val uiState by model.state.collectAsState()
        val month = uiState.filters.selectedMonth
        val selectedShiftId = uiState.filters.selectedShiftId
        val searchQuery = uiState.filters.searchQuery
        val shifts = uiState.shifts
        val currentRows = uiState.rows
        val totalCount = uiState.totalCount
        val loaded = uiState.loaded
        val failure = uiState.failure
        val page = uiState.filters.page
        val state = DateUtils.getMonthArchiveState(month)
        val ext = LocalAlTamamColors.current
        var showFilters by rememberSaveable { mutableStateOf(false) }
        var showNavigation by remember { mutableStateOf(false) }
        val scrollScope = rememberCoroutineScope()
        val today = DateUtils.today()
        val todayColumn = if (YearMonth.from(today) == month) today.dayOfMonth else -1
        val density = LocalDensity.current
        val todayOffset = with(density) {
            MonthlyScrollPolicy.todayOffset(todayColumn, 48.dp.roundToPx() + 68.dp.roundToPx() + 72.dp.roundToPx(), 90.dp.roundToPx(), 34.dp.roundToPx())
        }
        val filterActive = selectedShiftId != null || searchQuery.isNotBlank()
        val shiftLabel = shifts.firstOrNull { it.id == selectedShiftId }?.name
            ?: if (selectedShiftId == null) "الكل" else "الشفت المحدد"
        val horizontal = key(month, selectedShiftId, searchQuery) { rememberScrollState() }
        BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).imePadding().padding(horizontal = 6.dp, vertical = 6.dp)) {
            val compactControls = maxWidth < 340.dp || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale
            val filtersHeight = maxHeight * 0.34f
            // Capture the constraints here, before entering the nested ColumnScope.
            val nameWidth = (maxWidth * 0.42f).coerceIn(100.dp, 180.dp)
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(TamamDesignTokens.borderWidth, ext.cardBorder)
                ) {
                    val countPill: @Composable () -> Unit = {
                        TamamStatusPill(
                            text = if (loaded) "${totalCount} فرد" else if (failure != null) "غير متاح" else "جاري التحميل",
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                    if (compactControls) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            TamamHeading("التمام الشهري", "${state.arabicLabel} | للقراءة فقط")
                            countPill()
                        }
                    } else {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(Modifier.weight(1f)) { TamamHeading("التمام الشهري", "${state.arabicLabel} | للقراءة فقط") }
                            countPill()
                        }
                    }
                }
                Column(Modifier.heightIn(max = filtersHeight).verticalScroll(rememberScrollState())) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(TamamDesignTokens.borderWidth, ext.cardBorder)
                    ) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(
                                    onClick = { model.changeMonth(-1) },
                                    modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight).semantics { contentDescription = "الشهر السابق" },
                                    shape = MaterialTheme.shapes.small,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                                ) { Text("السابق") }
                                Text(
                                    DateUtils.formatYearMonthArabic(month),
                                    modifier = Modifier.weight(1f),
                                    textAlign = TextAlign.Center,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                OutlinedButton(
                                    onClick = { model.changeMonth(1) },
                                    modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight).semantics { contentDescription = "الشهر التالي" },
                                    shape = MaterialTheme.shapes.small,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                                ) { Text("التالي") }
                            }
                            val filterAction: @Composable (Modifier) -> Unit = { actionModifier ->
                                OutlinedButton(
                                    onClick = { showFilters = !showFilters },
                                    shape = MaterialTheme.shapes.small,
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        containerColor = if (filterActive) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                                        contentColor = if (filterActive) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.primary
                                    ),
                                    modifier = actionModifier.heightIn(min = TamamDesignTokens.actionMinHeight)
                                ) {
                                    Icon(painterResource(R.drawable.ic_tamam_filter), contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (showFilters) "إخفاء الفلاتر" else if (filterActive) "تصفية نشطة" else "بحث وتصفية")
                                }
                            }
                            val exportAction: @Composable (Modifier) -> Unit = { actionModifier ->
                                Button(
                                    onClick = { requestExport() },
                                    enabled = loaded && !exportBusy,
                                    shape = MaterialTheme.shapes.small,
                                    modifier = actionModifier.heightIn(min = TamamDesignTokens.actionMinHeight)
                                ) {
                                    Icon(painterResource(R.drawable.ic_tamam_export), contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (exportBusy) "جاري التصدير" else "تصدير Excel")
                                }
                            }
                            if (compactControls) {
                                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    filterAction(Modifier.fillMaxWidth())
                                    exportAction(Modifier.fillMaxWidth())
                                }
                            } else {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    filterAction(Modifier.weight(1f))
                                    exportAction(Modifier.weight(1f))
                                }
                            }
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "الشفت: $shiftLabel${if (searchQuery.isBlank()) "" else " | البحث: $searchQuery"}",
                                    modifier = Modifier.weight(1f),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                TextButton(
                                    onClick = { showNavigation = true },
                                    modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight),
                                    contentPadding = PaddingValues(horizontal = 6.dp)
                                ) { Text("تنقل ودليل") }
                            }
                            if (showFilters) {
                                TamamSelect<String?>(
                                    "الشفت",
                                    listOf(null) + shifts.map { it.id },
                                    selectedShiftId,
                                    { id -> shifts.firstOrNull { it.id == id }?.name ?: "الكل" }
                                ) { model.changeShift(it) }
                                TamamSearchField(
                                    value = searchQuery,
                                    onValueChange = { model.changeSearch(it) },
                                    label = "بحث بالاسم أو الرقم (ع)"
                                )
                                if (searchQuery.isNotBlank()) {
                                    TextButton(onClick = { model.changeSearch("") }) { Text("مسح البحث") }
                                }
                                Text(
                                    "التصدير يشمل كامل الكشف المفلتر، وليس الصفحة الحالية فقط.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    "الدليل: (·) شفت آخر • (!) سجل ناقص • (…) يوم مستقبلي • (-) خارج فترة القوة",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
                if (!loaded && failure == null) {
                    TamamLoadingState("جاري تحميل التمام الشهري...")
                }
                failure?.let {
                    TamamBanner(
                        title = "تعذر تحميل الكشف الشهري",
                        message = it,
                        tone = TamamBannerTone.DANGER,
                        actionLabel = "إعادة المحاولة",
                        onAction = { model.refresh() }
                    )
                }
                if (loaded) {
                    val first = page * pageSize
                    val rows = currentRows
                    val days = month.lengthOfMonth()
                    if (rows.isEmpty()) {
                        TamamEmptyState(
                            title = "لا توجد سجلات مطابقة لهذا الشهر",
                            subtitle = "جرّب تغيير الشهر أو مسح الفلاتر الحالية",
                            iconRes = R.drawable.ic_tamam_calendar
                        )
                    } else {
                        val prefixPx = with(LocalDensity.current) { 48.dp.roundToPx() + 68.dp.roundToPx() + 72.dp.roundToPx() }
                        // Sum rounded cell widths so header, body and scroll extent agree at every density.
                        val tableWidth = with(LocalDensity.current) {
                            (prefixPx + nameWidth.roundToPx() + 90.dp.roundToPx() + days * 34.dp.roundToPx()).toDp()
                        }
                        Surface(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            shape = MaterialTheme.shapes.medium,
                            border = BorderStroke(TamamDesignTokens.borderWidth, ext.cardBorder),
                            color = MaterialTheme.colorScheme.surface
                        ) {
                            // One horizontal scroll owner for the header and every visible row.
                            Column(Modifier.fillMaxSize().horizontalScroll(horizontal).width(tableWidth)) {
                                // Fixed header: only the body scrolls vertically.
                                Row(Modifier.fillMaxWidth().background(ext.headerBg).height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
                                    GridCell("الرقم", 48, true)
                                    GridCell("الرقم (ع)", 68, true)
                                    GridCell("الرتبة", 72, true)
                                    Box(Modifier.width(nameWidth).fillMaxHeight().heightIn(min = 42.dp)
                                        .pinnedName(horizontal, prefixPx).background(ext.headerBg)
                                        .padding(horizontal = 6.dp, vertical = 4.dp), contentAlignment = Alignment.CenterStart) {
                                        Text("الاسم", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = ext.headerContent)
                                    }
                                    GridCell("الشفت", 90, true)
                                    for (d in 1..days) GridCell(d.toString(), 34, true, highlight = d == todayColumn)
                                }
                                // A page change returns the vertical list to its first row; horizontal position stays.
                                key(page) {
                                    LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                                        itemsIndexed(rows, key = { _, row -> row.employeeId }) { index, row ->
                                            val rowBg = if (index % 2 == 0) MaterialTheme.colorScheme.surface else ext.tableStripe
                                            Row(
                                                Modifier.fillMaxWidth().background(rowBg).clipToBounds()
                                                    .clickable { openProfile(row.employeeId) }
                                                    .height(IntrinsicSize.Min),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                GridCell((first + index + 1).toString(), 48)
                                                GridCell(row.employeeCode, 68)
                                                GridCell(row.rank, 72)
                                                Column(
                                                    Modifier.width(nameWidth).fillMaxHeight().heightIn(min = 44.dp)
                                                        .pinnedName(horizontal, prefixPx).background(rowBg)
                                                        .padding(horizontal = 6.dp, vertical = 4.dp),
                                                    verticalArrangement = Arrangement.Center
                                                ) {
                                                    Text(row.fullName, style = MaterialTheme.typography.bodySmall,
                                                        fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                                                }
                                                GridCell(row.shiftName, 90)
                                                for (d in 1..days) {
                                                    val st = row.dayStatuses[d]
                                                    val description = st?.name ?: when {
                                                        d in row.outsideSelectedShiftDays -> "هذا اليوم في شفت آخر خارج الشفت المحدد"
                                                        d in row.missingEligibleDays -> "سجل حضور ناقص بحاجة للمراجعة"
                                                        d in row.futureUnrecordedDays -> "يوم مستقبلي بلا اعتماد"
                                                        else -> "خارج فترة القوة"
                                                    }
                                                    Box(
                                                        Modifier
                                                            .width(34.dp)
                                                            .heightIn(min = 42.dp)
                                                            .then(if (d == todayColumn) Modifier.background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)) else Modifier)
                                                            .semantics { contentDescription = "$d: $description" },
                                                        contentAlignment = Alignment.Center
                                                    ) {
                                                        if (st != null) {
                                                            val badgeColors = remember(st.colorHex, st.textColorHex) {
                                                                val bg = Color(UiHelper.parseColorSafe(st.colorHex))
                                                                bg to readableForeground(Color(UiHelper.parseColorSafe(st.textColorHex)), bg)
                                                            }
                                                            Box(Modifier.background(badgeColors.first, MaterialTheme.shapes.extraSmall)) {
                                                                Text(
                                                                    st.symbol,
                                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                                                                    style = MaterialTheme.typography.labelSmall,
                                                                    fontWeight = FontWeight.Bold,
                                                                    color = badgeColors.second
                                                                )
                                                            }
                                                        } else {
                                                            Text(
                                                                row.daySymbol(d),
                                                                style = MaterialTheme.typography.bodySmall,
                                                                color = if (d in row.missingEligibleDays) ext.warning else MaterialTheme.colorScheme.onSurfaceVariant
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                            HorizontalDivider(thickness = TamamDesignTokens.rosterDividerWidth, color = ext.cardBorder.copy(alpha = 0.6f))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (rows.isNotEmpty()) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(TamamDesignTokens.borderWidth, ext.cardBorder)
                        ) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                                TextButton(
                                    onClick = { model.changePage(-1) }, enabled = page > 0,
                                    modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight).semantics { contentDescription = "الصفحة السابقة" }
                                ) { Text("السابق") }
                                Text(
                                    "${first + 1}–${minOf(first + pageSize, totalCount)} من ${totalCount}\nصفحة ${page + 1} من ${((totalCount - 1) / pageSize) + 1}",
                                    modifier = Modifier.weight(1f),
                                    textAlign = TextAlign.Center,
                                    style = MaterialTheme.typography.labelMedium
                                )
                                TextButton(
                                    onClick = { model.changePage(1) }, enabled = first + pageSize < totalCount,
                                    modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight).semantics { contentDescription = "الصفحة التالية" }
                                ) { Text("التالي") }
                            }
                        }
                    }
                }
            }
        }
        if (showNavigation) {
            AlertDialog(
                onDismissRequest = { showNavigation = false },
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                title = { Text("التنقل داخل الكشف") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        OutlinedButton(
                            onClick = {
                                showNavigation = false
                                scrollScope.launch { horizontal.animateScrollTo(0) }
                            },
                            enabled = loaded && currentRows.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)
                        ) { Text("بداية الكشف") }
                        OutlinedButton(
                            onClick = {
                                showNavigation = false
                                scrollScope.launch { horizontal.animateScrollTo(todayOffset.coerceAtMost(horizontal.maxValue)) }
                            },
                            enabled = loaded && currentRows.isNotEmpty() && todayColumn > 0,
                            modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)
                        ) { Text("اليوم الحالي") }
                        OutlinedButton(
                            onClick = {
                                showNavigation = false
                                scrollScope.launch { horizontal.animateScrollTo(horizontal.maxValue) }
                            },
                            enabled = loaded && currentRows.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)
                        ) { Text("نهاية الكشف") }
                        HorizontalDivider()
                        Text("دليل الرموز", style = MaterialTheme.typography.titleSmall)
                        Text("· شفت آخر\n! سجل ناقص بحاجة للمراجعة\n… يوم مستقبلي بلا اعتماد\n- خارج فترة القوة", style = MaterialTheme.typography.bodyMedium)
                        Text("يظهر اليوم الحالي بلون مميز عند عرض الشهر الحالي.", style = MaterialTheme.typography.bodySmall)
                    }
                },
                confirmButton = { TextButton(onClick = { showNavigation = false }) { Text("إغلاق") } }
            )
        }
    }

    private fun Modifier.pinnedName(scroll: ScrollState, prefixPx: Int): Modifier =
        zIndex(1f).offset { IntOffset((scroll.value - prefixPx).coerceAtLeast(0), 0) }

    @Composable
    private fun GridCell(text: String, width: Int, header: Boolean = false, highlight: Boolean = false) {
        val ext = LocalAlTamamColors.current
        Box(
            Modifier.width(width.dp).heightIn(min = 42.dp)
                .then(if (highlight) Modifier.background(MaterialTheme.colorScheme.primaryContainer)
                    .semantics { contentDescription = "اليوم الحالي: $text" } else Modifier)
                .padding(3.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text,
                textAlign = TextAlign.Center,
                maxLines = if (header) 2 else 1,
                overflow = TextOverflow.Ellipsis,
                style = if (header) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodySmall,
                fontWeight = if (header) FontWeight.Bold else FontWeight.Normal,
                color = if (highlight) MaterialTheme.colorScheme.onPrimaryContainer else if (header) ext.headerContent else MaterialTheme.colorScheme.onSurface
            )
        }
    }

    private fun openProfile(employeeId: String) {
        val ctx = context ?: return
        if (!model.canOpenProfile(employeeId)) { model.refresh(); return }
        UiHelper.showEmployeeProfileDialog(ctx, employeeId)
    }

    private fun requestExport() {
        val ctx = context ?: return
        if (exportBusy) return
        try {
            val snapshot = model.exportSnapshot() ?: return
            exportSnapshot = snapshot
            exportBusy = true
            exportExcelLauncher.launch(ExportPresentation.monthlyFileName(snapshot.month))
        } catch (e: Exception) {
            exportSnapshot = null
            exportBusy = false
            UiHelper.showNotice(ctx, UserFacingErrors.message(e, "تعذر التصدير"))
        }
    }

    override fun onResume() { super.onResume(); model.refresh(resetPage = false) }

    override fun onStop() {
        // Cancel waiting reads and invalidate delivery; onResume reloads under the current session.
        model.clearView()
        super.onStop()
    }

    override fun onDestroyView() {
        exportGeneration++
        exportTask?.cancel(false)
        exportTask = null
        exportSnapshot = null
        exportBusy = false
        model.clearView()
        super.onDestroyView()
    }
}
