package com.altamam.app.ui
import android.graphics.Color

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.altamam.app.AlTamamApp
import com.altamam.app.R
import com.altamam.app.model.HomeSummaryCard
import com.altamam.app.ui.compose.*
import com.altamam.app.ui.state.HomeViewModel
import com.altamam.app.ui.state.Snapshot
import com.altamam.app.ui.state.SelectedList
import com.altamam.app.util.DateUtils
import com.altamam.app.util.UiHelper

/**
 * Tab 1: Home Screen — Strictly Read-Only (Section 4).
 */
class HomeFragment : Fragment() {

    private val model: HomeViewModel by lazy {
        val app = AlTamamApp.instance
        ViewModelProvider(this, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                require(modelClass == HomeViewModel::class.java)
                return HomeViewModel(
                    today = DateUtils::today,
                    sessionOwner = { app.sessionManager.currentUser?.let { it.sessionOwnerId to it.authVersion } },
                    requireActiveSession = app.authGateway::requireActiveSession,
                    readHome = app.attendanceGateway::getHomeData,
                    submitRead = app.executors::submitRead,
                    postMain = app.executors::postMain
                ) as T
            }
        })[HomeViewModel::class.java]
    }

    override fun onDestroyView() {
        model.clearView()
        super.onDestroyView()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return ComposeView(requireContext()).apply {
            id = com.altamam.app.R.id.compose_home
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                AlTamamTheme {
                    val uiState by model.state.collectAsState()
                    TamamPage {
                        val data = uiState.snapshot
                        val ext = LocalAlTamamColors.current
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large,
                            color = ext.headerBg,
                            contentColor = ext.headerContent
                        ) {
                            Column(Modifier.padding(TamamDesignTokens.cardPadding),
                                verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.headingGap)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text("التمام اليومي", style = MaterialTheme.typography.headlineSmall,
                                        color = ext.headerContent, modifier = Modifier.weight(1f))
                                    (activity as? MainActivity)?.HomeActions()
                                }
                                Text(DateUtils.formatOfficialArabicHeader(data?.date ?: DateUtils.today()),
                                    style = MaterialTheme.typography.bodyMedium, color = ext.headerSubtle)
                            }
                        }
                        Text(
                            "شاشة عرض فقط — اضغط على أي بطاقة لاستعراض القائمة والمدة المتصلة",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val message = uiState.error
                        if (message != null) {
                            TamamBanner(
                                title = "تعذر تحميل التمام",
                                message = message,
                                tone = TamamBannerTone.DANGER,
                                actionLabel = "إعادة المحاولة",
                                onAction = { renderHome() }
                            )
                        } else if (data == null) {
                            TamamLoadingState("جار تحميل التمام اليومي...")
                        } else {
                            val totalCard = data.cards.firstOrNull { it.key == "total" }
                            val total = totalCard?.count ?: 0
                            val accounted = data.cards.filter { it.key != "total" }.sumOf { it.count }
                            val incomplete = data.rows.count { it.status == null || it.dailyAttendance == null }
                            val presentCount = data.rows.count { it.status?.codeKey == "present" }

                            if (accounted != total || incomplete > 0) {
                                TamamBanner(
                                    title = "تنبيه سلامة البيانات",
                                    message = "القوة النشطة $total، بسجلات حضور معتمدة $accounted، وسجلات ناقصة/غير معروفة $incomplete. لا تحسب الناقصة غيابا أو حضورا.",
                                    tone = TamamBannerTone.WARNING
                                )
                            }

                            if (totalCard != null) {
                                HeroTotalCard(totalCard, presentCount, if (accounted == total && incomplete == 0) data.cards.filter { it.key != "total" } else emptyList()) { openCard(data, totalCard) }
                            }

                            val detailCards = data.cards.filter { it.key != "total" }
                            if (detailCards.isNotEmpty()) {
                                TamamSectionHeader("توزيع حالات اليوم", iconRes = R.drawable.ic_tamam_people, badgeText = "${detailCards.size} حالات")
                                BoxWithConstraints(Modifier.fillMaxWidth()) {
                                    val columns = if (maxWidth < 320.dp || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale) 1 else 2
                                    Column(verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                                        detailCards.chunked(columns).forEach { group ->
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                                                group.forEach { card -> SummaryCard(card, Modifier.weight(1f)) { openCard(data, card) } }
                                                repeat(columns - group.size) { Spacer(Modifier.weight(1f)) }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    uiState.selectedList?.let { ReadOnlyListDialog(it) }
                }
            }
        }
    }

    override fun onResume() { super.onResume(); renderHome() }

    override fun onStop() {
        // Cancel waiting reads and invalidate delivery; onResume reloads under the current session.
        model.clearView()
        super.onStop()
    }

    private fun renderHome() {
        if (context == null || view == null) return
        model.refresh()
    }

    @Composable
    private fun HeroTotalCard(card: HomeSummaryCard, presentCount: Int, statusCards: List<HomeSummaryCard>, onClick: () -> Unit) {
        val ext = LocalAlTamamColors.current
        Surface(
            onClick = onClick,
            color = ext.headerBg,
            contentColor = ext.headerContent,
            shape = MaterialTheme.shapes.large,
            shadowElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(TamamDesignTokens.cardPadding), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.cardGap)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                    TamamIconBadge(R.drawable.ic_tamam_people, ext.headerContent,
                        containerColor = ext.headerContent.copy(alpha = 0.14f), underlay = ext.headerBg)
                    Text(card.title, style = MaterialTheme.typography.titleMedium, color = ext.headerSubtle,
                        modifier = Modifier.weight(1f))
                }
                Text(card.count.toString(), style = MaterialTheme.typography.displaySmall,
                    fontWeight = FontWeight.Bold, color = ext.headerContent)
                Text("الموجود: $presentCount", style = MaterialTheme.typography.titleSmall, color = ext.headerContent)
                // Decorative distribution only; detailed counts remain the accessible, authoritative labels.
                val segments = statusCards.filter { it.count > 0 }
                if (card.count > 0 && statusCards.all { it.count >= 0 } && segments.sumOf { it.count.toLong() } == card.count.toLong()) {
                    Row(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp))) {
                        segments.forEach { segment ->
                            Box(Modifier.weight(segment.count.toFloat()).fillMaxHeight().background(ComposeColor(UiHelper.parseColorSafe(segment.bgColorHex))))
                        }
                    }
                }
                HorizontalDivider(color = ext.headerContent.copy(alpha = 0.24f))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap), verticalAlignment = Alignment.CenterVertically) {
                    Text("إجمالي القوة المسجلة", style = MaterialTheme.typography.bodySmall, color = ext.headerSubtle,
                        modifier = Modifier.weight(1f))
                    Text("عرض الكل", style = MaterialTheme.typography.labelMedium, color = ext.headerContent)
                    Icon(painterResource(R.drawable.ic_tamam_chevron_left), contentDescription = null, tint = ext.headerContent, modifier = Modifier.size(16.dp))
                }
            }
        }
    }

    @Composable
    private fun SummaryCard(card: HomeSummaryCard, modifier: Modifier, onClick: () -> Unit) {
        val ext = LocalAlTamamColors.current
        val accent = ComposeColor(UiHelper.parseColorSafe(card.bgColorHex))
        val pillFg = ComposeColor(UiHelper.parseColorSafe(card.textColorHex, Color.WHITE))
        val cardBackground = lerp(MaterialTheme.colorScheme.surface, accent, 0.10f)
        val cardForeground = readableForeground(accent, cardBackground)
        OutlinedCard(
            onClick = onClick,
            modifier = modifier.heightIn(min = 108.dp),
            shape = MaterialTheme.shapes.medium,
            border = BorderStroke(1.dp, ext.cardBorder),
            colors = CardDefaults.outlinedCardColors(containerColor = cardBackground)
        ) {
            Column(Modifier.fillMaxWidth()) {
                Box(Modifier.fillMaxWidth().height(4.dp).background(accent))
                Column(
                    Modifier.fillMaxWidth().padding(TamamDesignTokens.cardPadding),
                    verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)
                ) {
                    Text(card.count.toString(), style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold, color = cardForeground)
                    Text(card.title, style = MaterialTheme.typography.titleSmall,
                        color = readableForeground(MaterialTheme.colorScheme.onSurfaceVariant, cardBackground))
                    if (card.key != "total" && card.key != "integrity_gap") {
                        TamamStatusPill(text = card.symbol, containerColor = accent, contentColor = pillFg,
                            underlay = cardBackground)
                    }
                }
            }
        }
    }

    private fun openCard(data: Snapshot, card: HomeSummaryCard) {
        val ctx = context ?: return
        val current = runCatching { AlTamamApp.instance.repository.requireActiveSession() }.getOrNull()
        if (current == null || current.sessionOwnerId != data.owner || current.authVersion != data.revision || data.date != DateUtils.today()) {
            renderHome()
            UiHelper.showNotice(ctx, "أعد تحميل بيانات التمام")
            return
        }
        model.selectCard(data, card)
    }

    @Composable
    private fun ReadOnlyListDialog(selection: SelectedList) {
        val ext = LocalAlTamamColors.current
        val rows = selection.rows
        val headers = listOf("الرقم (تسلسلي)", "الرقم (ع)", "الرتبة", "الاسم", "الشفت") +
            (if (selection.showStatusCol) listOf("الحالة") else emptyList()) + "المدة"
        val widths = listOf(72, 82, 86, 180, 100) + (if (selection.showStatusCol) listOf(100) else emptyList()) + 150
        AlertDialog(
            onDismissRequest = { model.dismissSelection() },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, usePlatformDefaultWidth = false),
            modifier = Modifier.fillMaxWidth(0.95f),
            shape = MaterialTheme.shapes.large,
            title = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${selection.title} (${rows.size})", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                }
            },
            text = {
                if (rows.isEmpty()) Text("لا يوجد موظفون ضمن هذه القائمة اليوم.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("اضغط على الاسم لعرض الملف الشخصي", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val horizontal = rememberScrollState()
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        border = BorderStroke(1.dp, ext.cardBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.fillMaxWidth().horizontalScroll(horizontal).width(widths.sum().dp)) {
                            Surface(color = ext.headerBg, contentColor = ext.headerContent) { TableRow(headers, widths, isHeader = true) }
                            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp)) {
                                itemsIndexed(rows, key = { _, row -> row.employee.id }) { idx, row ->
                                    val emp = row.employee
                                    val cells = listOf((idx + 1).toString(), emp.employeeCode, emp.rank, emp.fullName, emp.shiftName) +
                                        (if (selection.showStatusCol) listOf(row.contextualStatusName) else emptyList()) +
                                        (row.streak?.formatArabic() ?: "غير محددة — سجل ناقص")
                                    Surface(
                                        color = if (idx % 2 == 0) MaterialTheme.colorScheme.surface else ext.tableStripe,
                                        modifier = Modifier.clickable { openProfile(selection, emp.id) }
                                    ) { TableRow(cells, widths, isHeader = false) }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { model.dismissSelection() }) { Text("إغلاق") } }
        )
    }

    @Composable
    private fun TableRow(cells: List<String>, widths: List<Int>, isHeader: Boolean = false) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            cells.forEachIndexed { i, text ->
                Text(
                    text,
                    Modifier.width(widths[i].dp).padding(horizontal = 8.dp, vertical = 10.dp),
                    style = if (isHeader) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodySmall,
                    fontWeight = if (isHeader) FontWeight.Bold else FontWeight.Normal
                )
            }
        }
    }

    private fun openProfile(selection: SelectedList, employeeId: String) {
        val ctx = context ?: return
        val data = selection.snapshot
        val user = runCatching { AlTamamApp.instance.repository.requireActiveSession() }.getOrNull()
        model.dismissSelection()
        if (user == null || user.sessionOwnerId != data.owner || user.authVersion != data.revision || data.date != DateUtils.today()) {
            renderHome(); UiHelper.showNotice(ctx, "أعد تحميل بيانات التمام"); return
        }
        UiHelper.showEmployeeProfileDialog(ctx, employeeId)
    }
}
