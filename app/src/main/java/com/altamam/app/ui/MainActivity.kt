package com.altamam.app.ui

import com.altamam.app.model.UserFacingErrors
import android.content.Intent
import android.os.Bundle
import androidx.fragment.app.Fragment
import com.altamam.app.R
import com.altamam.app.model.SmartNotification
import com.altamam.app.databinding.ActivityMainBinding
import com.altamam.app.util.DateUtils
import androidx.lifecycle.ViewModelProvider
import com.altamam.app.ui.state.NotificationsViewModel
import java.time.Instant
import com.altamam.app.util.UiHelper
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.altamam.app.ui.compose.*

class MainActivity : BaseAuthActivity() {

    private lateinit var binding: ActivityMainBinding
    private var selectedTab by mutableIntStateOf(R.id.nav_home)
    private lateinit var notificationsModel: NotificationsViewModel
    private val notificationRefresh = Runnable { refreshNotificationCounterAsync() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return

        notificationsModel = ViewModelProvider(this)[NotificationsViewModel::class.java]
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        selectedTab = savedInstanceState?.getInt("selected_tab", R.id.nav_home) ?: R.id.nav_home
        syncAppearance()
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            view.setPadding(view.paddingLeft, top, view.paddingRight, view.paddingBottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
        binding.bottomNav.apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { AlTamamTheme { MainNavigation() } }
        }
        if (savedInstanceState == null || supportFragmentManager.findFragmentById(R.id.fragmentContainer) == null) showTab(selectedTab)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("selected_tab", selectedTab)
        super.onSaveInstanceState(outState)
    }

    @Composable
    internal fun HomeActions() {
        if (selectedTab != R.id.nav_home) return
        val notifications by notificationsModel.state.collectAsState()
        val ext = LocalAlTamamColors.current
        Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { showSmartNotificationsDialog() }, enabled = !notifications.dialogLoading) {
                    BadgedBox(
                        badge = {
                            if (notifications.readFailed) {
                                Badge(containerColor = ext.warning, contentColor = readableForeground(MaterialTheme.colorScheme.onSurface, ext.warning)) { Text("!") }
                            } else if (notifications.unread > 0) {
                                Badge(containerColor = ext.danger, contentColor = readableForeground(MaterialTheme.colorScheme.onSurface, ext.danger)) {
                                    Text(if (notifications.unread > 99) "99+" else notifications.unread.toString())
                                }
                            }
                        }
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_tamam_notifications),
                            contentDescription = notifications.label,
                            tint = ext.headerContent,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
                IconButton(onClick = { openCalendar() }) {
                    Icon(
                        painter = painterResource(R.drawable.ic_tamam_calendar),
                        contentDescription = "التقويم",
                        tint = ext.headerContent,
                        modifier = Modifier.size(22.dp)
                    )
                }
        }
        notifications.dialog?.let { NotificationDialog(it) }
    }

    @Composable
    private fun MainNavigation() {
        val ext = LocalAlTamamColors.current
        val background = MaterialTheme.colorScheme.background.toArgb()
        SideEffect { binding.root.setBackgroundColor(background) }
        val tabs = listOf(
            Triple(R.id.nav_home, R.string.nav_home, R.drawable.nav_home_compose),
            Triple(R.id.nav_monthly, R.string.nav_monthly, R.drawable.nav_monthly_compose),
            Triple(R.id.nav_management, R.string.nav_management, R.drawable.nav_management_compose),
            Triple(R.id.nav_settings, R.string.nav_settings, R.drawable.nav_settings_compose)
        )
        Column {
            HorizontalDivider(thickness = 1.dp, color = ext.cardBorder)
            NavigationBar(
                containerColor = MaterialTheme.colorScheme.surface,
                tonalElevation = 0.dp
            ) {
                tabs.forEach { (id, label, image) ->
                    NavigationBarItem(
                        selected = selectedTab == id,
                        onClick = {
                            if (selectedTab != id && verifySessionOrRedirect() && !supportFragmentManager.isStateSaved) showTab(id)
                        },
                        icon = { Icon(painterResource(image), contentDescription = null, modifier = Modifier.size(22.dp)) },
                        label = {
                            Text(stringResource(label),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (selectedTab == id) FontWeight.Bold else FontWeight.Medium,
                                textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        },
                        alwaysShowLabel = true,
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            selectedTextColor = MaterialTheme.colorScheme.primary,
                            indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    )
                }
            }
        }
    }

    private fun openCalendar() {
        if (verifySessionOrRedirect()) startActivity(Intent(this, CalendarAnalyticsActivity::class.java))
    }

    override fun onResume() {
        super.onResume()
        if (!isFinishing && ::binding.isInitialized) {
            val user = activeUser ?: return
            notificationsModel.resume(user.sessionOwnerId to user.authVersion)
            syncAppearance()
            refreshNotificationCounterAsync()
        }
    }

    private fun syncAppearance() {
        AlTamamThemeState.sync(app.sessionManager.getSettings())
    }

    private fun showTab(tabId: Int) {
        val fragment: Fragment = when (tabId) {
            R.id.nav_home -> HomeFragment()
            R.id.nav_monthly -> MonthlyRosterFragment()
            R.id.nav_management -> ManagementFragment()
            R.id.nav_settings -> SettingsFragment()
            else -> HomeFragment()
        }
        if (tabId != R.id.nav_home) {
            closeNotifications()
        }
        selectedTab = tabId
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment)
            .commit()
    }

    /** Read-only reminders are refreshed only while the main screen is visible. */
    internal fun refreshAlertPresentation() {
        syncAppearance()
        refreshNotificationCounterAsync()
    }

    private fun refreshNotificationCounterAsync() {
        if (isFinishing || isDestroyed || !::binding.isInitialized) return
        val request = notificationsModel.beginRefresh(DateUtils.today()) ?: return
        window.decorView.removeCallbacks(notificationRefresh)
        runAuthorizedTask({ repo.getSmartNotifications() }, latestKey = "smart-notifications") { result ->
            val owner = activeUser?.let { it.sessionOwnerId to it.authVersion }
            val lead = app.sessionManager.getSettings().notificationLeadMinutes
            val delivery = notificationsModel.finish(request, owner, result, lead, Instant.now()) ?: return@runAuthorizedTask
            if (delivery.dueCount > 0) {
                // Displaying a reminder does not mark it as read.
                UiHelper.showNotice(this, "لديك ${delivery.dueCount} تنبيه جديد. راجع مركز التنبيهات.", playSound = true)
            }
            if (delivery.dialogFailed) result.onFailure {
                UiHelper.showNotice(this, UserFacingErrors.message(it, "تعذر تحميل التنبيهات"))
            }
            syncAppearance()
            window.decorView.postDelayed(notificationRefresh, delivery.delayMillis)
        }
    }

    override fun onPause() {
        if (::notificationsModel.isInitialized) notificationsModel.pause()
        cancelAuthorizedRead("smart-notifications")
        window.decorView.removeCallbacks(notificationRefresh)
        super.onPause()
    }

    override fun onDestroy() {
        // Retained ViewModel cleanup belongs to onCleared; onPause invalidates pending reads.
        window.decorView.removeCallbacks(notificationRefresh)
        super.onDestroy()
    }

    private fun showSmartNotificationsDialog() {
        if (selectedTab != R.id.nav_home || !verifySessionOrRedirect()) return
        val user = activeUser ?: return
        if (!notificationsModel.requestDialog(user.sessionOwnerId to user.authVersion)) return
        UiHelper.showNotice(this, "جارٍ فحص التنبيهات والسجلات التاريخية...")
        refreshNotificationCounterAsync()
    }

    private fun closeNotifications() { notificationsModel.closeDialog() }

    private fun notificationSessionValid(notifs: List<SmartNotification>): Boolean {
        if (selectedTab != R.id.nav_home || !verifySessionOrRedirect()) return false
        val user = activeUser ?: return false
        return notificationsModel.canRead(notifs, user.sessionOwnerId to user.authVersion, DateUtils.today())
    }

    @Composable
    private fun NotificationDialog(notifs: List<SmartNotification>) {
        val ext = LocalAlTamamColors.current
        AlertDialog(
            onDismissRequest = { closeNotifications() },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            shape = MaterialTheme.shapes.large,
            title = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(painterResource(R.drawable.ic_tamam_notifications), contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
                    Text("مركز التنبيهات الذكي (${notifs.size})", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                }
            },
            text = {
                if (notifs.isEmpty()) {
                    TamamEmptyState("لا توجد تنبيهات معلقة حالياً.", iconRes = R.drawable.ic_tamam_notifications)
                } else {
                    LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        item {
                            TamamCard {
                                TamamSectionHeader("إجمالي التنبيهات: ${notifs.size}", iconRes = R.drawable.ic_tamam_notifications)
                                Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(TamamDesignTokens.sectionGap), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.headingGap)) {
                                        Text("غير مقروءة: ${notifs.count { !it.isRead }}", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
                                        Text("مقروءة: ${notifs.count { it.isRead }}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
                                    }
                                }
                            }
                        }
                        items(notifs, key = { it.id }) { n ->
                            val isUrgent = n.severity == "urgent"
                            val isWarning = n.severity == "warning"
                            val tag = if (n.isReminderNote) "ملاحظة" else when (n.severity) { "urgent" -> "عاجل"; "warning" -> "تنبيه"; else -> "مراجعة" }
                            val pillBg = when { isUrgent -> ext.dangerContainer; isWarning -> ext.warningContainer; else -> ext.infoContainer }
                            val pillFg = when { isUrgent -> ext.danger; isWarning -> ext.warning; else -> ext.info }
                            OutlinedCard(
                                onClick = {
                                    if (notificationSessionValid(notifs)) {
                                        activeUser?.let { app.sessionManager.markNotificationRead(n.id, it) }
                                        notificationsModel.afterMarkRead()
                                        refreshNotificationCounterAsync()
                                        n.employeeId?.let { UiHelper.showEmployeeProfileDialog(this@MainActivity, it) }
                                    } else closeNotifications()
                                },
                                shape = MaterialTheme.shapes.small,
                                border = BorderStroke(1.dp, if (n.isRead) ext.cardBorder else pillFg.copy(alpha = 0.45f)),
                                colors = CardDefaults.outlinedCardColors(
                                    containerColor = if (n.isRead) MaterialTheme.colorScheme.surface else pillBg.copy(alpha = 0.35f)
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(Modifier.padding(TamamDesignTokens.bannerPadding), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.bannerGap)) {
                                    TamamStatusPill(text = tag, containerColor = pillBg, contentColor = pillFg)
                                    Text(if (n.isRead) "مقروء" else "غير مقروء", style = MaterialTheme.typography.labelMedium,
                                        color = TamamReadableAccent(if (n.isRead) MaterialTheme.colorScheme.onSurfaceVariant else pillFg))
                                    Text(n.title, style = MaterialTheme.typography.titleMedium)
                                    Text(n.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { closeNotifications() }) { Text("إغلاق") } },
            dismissButton = {
                if (notifs.isNotEmpty()) TextButton(onClick = {
                    if (notificationSessionValid(notifs)) {
                        activeUser?.let { actor -> notifs.forEach { app.sessionManager.markNotificationRead(it.id, actor) } }
                        notificationsModel.afterMarkRead(); refreshNotificationCounterAsync()
                    } else closeNotifications()
                }) { Text("تحديد الكل كمقروء") }
            }
        )
    }
}
