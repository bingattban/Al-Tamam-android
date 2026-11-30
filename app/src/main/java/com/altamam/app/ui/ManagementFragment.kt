package com.altamam.app.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.DrawableRes
import androidx.fragment.app.Fragment
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.altamam.app.AlTamamApp
import com.altamam.app.R
import com.altamam.app.model.UserFacingErrors
import com.altamam.app.model.UserRole
import com.altamam.app.ui.compose.*
import com.altamam.app.util.UiHelper

/** Tab 3: native Compose navigation; authorization remains in the repository and target screens. */
class ManagementFragment : Fragment() {
    private data class HubItem(
        val title: String,
        val subtitle: String,
        val accentHex: String,
        @DrawableRes val iconRes: Int,
        val targetActivity: Class<*>,
        val adminOnly: Boolean = false,
        val focusSection: String? = null
    )

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        val user = AlTamamApp.instance.sessionManager.currentUser
        val isAdminOrSuper = user?.role == UserRole.SUPER_ADMIN || user?.role == UserRole.ADMIN
        val workforceItems = listOf(
            HubItem("التمام اليومي", "اعتماد الحضور والإجازات والأذونات", "#1565C0", R.drawable.ic_tamam_check, DailyAttendanceActivity::class.java),
            HubItem("أسماء القوة", "إدارة الأفراد وتاريخهم الوظيفي", "#0F2D4A", R.drawable.ic_tamam_people, PersonnelActivity::class.java),
            HubItem("استدراك حالة سابقة", "تصحيح الحالات وتوثيق التعديلات", "#E65100", R.drawable.ic_tamam_history, CorrectionActivity::class.java),
            HubItem("التقارير وتصدير PDF", "معاينة وتصدير التقارير العربية", "#6A1B9A", R.drawable.ic_tamam_report, ReportsActivity::class.java)
        )
        val statusItems = listOf(
            HubItem("الحالات", "الحالات الأساسية والمخصصة", "#1F6F78", R.drawable.ic_tamam_tune, StatusesShiftsActivity::class.java, focusSection = "statuses"),
            HubItem("الشفتات", "إدارة الشفتات وأفرادها", "#00695C", R.drawable.ic_tamam_calendar, StatusesShiftsActivity::class.java, focusSection = "shifts"),
            HubItem("استيراد اكسل", "معاينة الملف والتحقق قبل الاستيراد", "#2E7D32", R.drawable.ic_tamam_export, ExcelImportActivity::class.java)
        )
        val standaloneItems = listOf(
            HubItem("الملاحظات", "ملاحظات وتنبيهات مجدولة", "#195B82", R.drawable.ic_tamam_notifications, ReminderNotesActivity::class.java, adminOnly = true),
            HubItem("إدارة المستخدمين", "إدارة الحسابات والصلاحيات", "#AD1457", R.drawable.ic_tamam_person, UsersActivity::class.java, adminOnly = true),
            HubItem("سجل العمليات", "تاريخ العمليات والمنفذون", "#37474F", R.drawable.ic_tamam_shield, AuditLogActivity::class.java)
        ).filter { !it.adminOnly || isAdminOrSuper }

        val root = ComposeView(ctx).apply {
            id = com.altamam.app.R.id.compose_management
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                AlTamamTheme {
                    TamamPage {
                        TamamHeading("الإدارة", "أقسام الإدارة والعمليات اليومية")
                        HubGroup("إدارة القوة", "التمام والأفراد والتقارير", "#1565C0", R.drawable.ic_tamam_people, workforceItems, ctx)
                        HubGroup("الحالات والكشوفات", "الحالات والشفتات واستيراد اكسل", "#00695C", R.drawable.ic_tamam_tune, statusItems, ctx)
                        if (standaloneItems.isNotEmpty()) {
                            TamamSectionHeader("الرقابة والصلاحيات", iconRes = R.drawable.ic_tamam_shield)
                            HubItems(standaloneItems, ctx)
                        }
                    }
                }
            }
        }
        return root
    }

    @Composable
    private fun HubGroup(
        title: String,
        subtitle: String,
        accent: String,
        @DrawableRes iconRes: Int,
        items: List<HubItem>,
        ctx: Context
    ) {
        var expanded by rememberSaveable { mutableStateOf(false) }
        val ext = LocalAlTamamColors.current
        val accentColor = TamamReadableAccent(Color(UiHelper.parseColorSafe(accent)))
        OutlinedCard(
            onClick = {
                try {
                    AlTamamApp.instance.repository.requireActiveSession()
                    expanded = !expanded
                } catch (e: Exception) {
                    UiHelper.showNotice(ctx, UserFacingErrors.message(e, "انتهت الجلسة؛ يرجى تسجيل الدخول"))
                }
            },
            shape = MaterialTheme.shapes.medium,
            border = BorderStroke(1.dp, if (expanded) accentColor.copy(alpha = 0.45f) else ext.cardBorder),
            colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                Modifier.padding(TamamDesignTokens.cardPadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                TamamIconBadge(iconRes = iconRes, tint = accentColor)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("${items.size} أقسام • ${if (expanded) "طي القائمة" else "عرض القائمة"}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(
                    painter = painterResource(if (expanded) R.drawable.ic_tamam_chevron_down else R.drawable.ic_tamam_chevron_left),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(TamamDesignTokens.standardIconSize)
                )
            }
        }
        if (expanded) HubItems(items, ctx)
    }

    @Composable
    private fun HubItems(items: List<HubItem>, ctx: Context) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val twoColumns = maxWidth >= 380.dp && LocalDensity.current.fontScale < TamamDesignTokens.largeFontScale
            Column(verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                if (twoColumns) {
                    items.chunked(2).forEach { pair ->
                        if (pair.size == 1) {
                            ItemCard(pair.single(), ctx, Modifier.fillMaxWidth(), compact = false)
                        } else {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                                pair.forEach { ItemCard(it, ctx, Modifier.weight(1f), compact = true) }
                            }
                        }
                    }
                } else items.forEach { ItemCard(it, ctx, Modifier.fillMaxWidth(), compact = false) }
            }
        }
    }

    @Composable
    private fun ItemCard(item: HubItem, ctx: Context, modifier: Modifier, compact: Boolean) {
        val ext = LocalAlTamamColors.current
        val accentColor = TamamReadableAccent(Color(UiHelper.parseColorSafe(item.accentHex)))
        OutlinedCard(
            onClick = { openItem(ctx, item) },
            shape = MaterialTheme.shapes.medium,
            border = BorderStroke(1.dp, ext.cardBorder),
            colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = modifier
        ) {
            if (compact) {
                Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TamamIconBadge(iconRes = item.iconRes, tint = accentColor)
                        Spacer(Modifier.weight(1f))
                        Icon(painterResource(R.drawable.ic_tamam_chevron_left), contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                    }
                    Text(item.title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                    Text(item.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TamamIconBadge(iconRes = item.iconRes, tint = accentColor)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(item.title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                        Text(item.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(painterResource(R.drawable.ic_tamam_chevron_left), contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                }
            }
        }
    }

    private fun openItem(ctx: Context, item: HubItem) {
        try {
            val current = AlTamamApp.instance.repository.requireActiveSession()
            if (item.adminOnly && current.role != UserRole.ADMIN && current.role != UserRole.SUPER_ADMIN) {
                throw SecurityException("غير مصرح لك بفتح إدارة المستخدمين")
            }
            startActivity(Intent(ctx, item.targetActivity).apply {
                item.focusSection?.let { putExtra("focus_section", it) }
            })
        } catch (e: Exception) {
            UiHelper.showNotice(ctx, UserFacingErrors.message(e, "انتهت الجلسة؛ يرجى تسجيل الدخول"))
        }
    }
}
