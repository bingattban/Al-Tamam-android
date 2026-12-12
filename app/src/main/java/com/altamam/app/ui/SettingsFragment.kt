package com.altamam.app.ui

import com.altamam.app.model.UserFacingErrors
import android.app.Activity
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import com.altamam.app.ui.state.SettingsViewModel
import com.altamam.app.ui.state.SettingsDraft
import com.altamam.app.ui.state.SettingsRequest
import com.altamam.app.ui.state.SettingsUiState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.altamam.app.AlTamamApp
import com.altamam.app.R
import com.altamam.app.model.UserRole
import com.altamam.app.ui.compose.*
import com.altamam.app.util.FontHelper
import com.altamam.app.util.UiHelper
import com.altamam.app.util.FieldDiagnostics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

class SettingsFragment : Fragment() {
    private val fieldLogExport = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val ctx = context
        if (uri != null && ctx != null && FieldDiagnostics.enabled(ctx)) FieldDiagnostics.export(ctx, uri)
    }
    private val model: SettingsViewModel by lazy { ViewModelProvider(this)[SettingsViewModel::class.java] }
    private fun ownerNow() = AlTamamApp.instance.sessionManager.currentUser?.let { it.sessionOwnerId to it.authVersion }
    private var toneRequest: SettingsRequest? = null
    private val ringtoneLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = toneRequest ?: return@registerForActivityResult
        toneRequest = null
        @Suppress("DEPRECATION")
        val uri: Uri? = result.data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
        val value = if (result.resultCode == Activity.RESULT_OK) uri?.toString() ?: "" else null
        if (model.finishTone(request, ownerNow(), value) && value != null && isAdded && view != null) {
            UiHelper.showNotice(requireContext(), "تم اختيار نغمة الإشعار")
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val app = AlTamamApp.instance
        model.openView(app.sessionManager.currentUser, app.sessionManager.getSettings())
        return ComposeView(requireContext()).apply {
            id = com.altamam.app.R.id.compose_settings
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val state by model.state.collectAsState()
                AlTamamTheme(themeMode = state.saved.themeMode) { SettingsScreen(state) }
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val app = AlTamamApp.instance
        val id = app.sessionManager.currentUser?.linkedEmployeeId ?: return
        val host = activity as? BaseAuthActivity ?: return
        val request = model.beginLinked(ownerNow()) ?: return
        host.runAuthorizedTask({ app.repository.getEmployeeProfile(id).employee }) { result ->
            if (!isAdded || this.view == null) return@runAuthorizedTask
            model.finishLinked(request, ownerNow(), result.fold({ "${it.rank} ${it.fullName} — الرقم (ع): ${it.employeeCode}" }, { "غير متاح حاليا" }))
        }
    }

    @Composable
    private fun SettingsScreen(state: SettingsUiState) {
        val user = state.user
        val saving = state.busy || user == null
        val linkedLabel = state.linkedLabel
        val app = AlTamamApp.instance
        val ctx = requireContext()
        val ext = LocalAlTamamColors.current
        val themeKeys = SettingsDraft.themes
        val themeLabels = listOf("تلقائي (حسب مظهر الجهاز)", "المظهر الفاتح", "المظهر الداكن")
        val timeoutOptions = SettingsDraft.timeouts
        val durationOptions = SettingsDraft.durations
        val (theme, timeout, duration, lead, sound) = state.draft
        TamamPage {
            TamamHeading("الإعدادات", "إدارة الحساب والمظهر وتفضيلات التطبيق")
            if (FieldDiagnostics.enabled(ctx)) {
                TamamCard {
                    TamamSectionHeader("النسخة الميدانية التجريبية", iconRes = R.drawable.ic_tamam_shield)
                    Text("تصدير أحداث التشغيل الفعلية وبصمة APK دون محتوى بيانات المستخدمين.")
                    OutlinedButton(onClick = { fieldLogExport.launch("Al-Tamam-field-log.txt") },
                        modifier = Modifier.fillMaxWidth()) { Text("تصدير سجل التشغيل") }
                }
            }
            TamamCard {
                TamamSectionHeader("الحساب الحالي", iconRes = R.drawable.ic_tamam_person)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TamamIconBadge(iconRes = R.drawable.ic_tamam_person, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(user?.fullName ?: "-", style = MaterialTheme.typography.titleMedium)
                        Text("اسم المستخدم: ${user?.username ?: "-"}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Text("الصلاحية: ${user?.role?.arabicLabel ?: "-"}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (linkedLabel.isNotEmpty()) {
                    HorizontalDivider(color = ext.cardBorder)
                    Text("الفرد المرتبط: $linkedLabel", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                OutlinedButton(
                    onClick = { showChangePasswordDialog() },
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight),
                    enabled = !saving
                ) {
                    Icon(painterResource(R.drawable.ic_tamam_lock), contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("تغيير كلمة المرور الخاصة")
                }
            }
            TamamCard {
                TamamSectionHeader("المظهر", iconRes = R.drawable.ic_tamam_tune)
                TamamSelect("مظهر التطبيق (فاتح / داكن)", themeKeys, theme, { themeLabels[themeKeys.indexOf(it)] }, !saving) { value -> model.edit(ownerNow()) { it.copy(theme = value) } }
            }
            TamamCard {
                TamamSectionHeader("أمان الجلسة", iconRes = R.drawable.ic_tamam_lock)
                TamamSelect("مهلة الخروج التلقائي عند عدم النشاط", timeoutOptions, timeout, { "$it دقيقة" }, !saving) { value -> model.edit(ownerNow()) { it.copy(timeout = value) } }
                Text("تطبق المهلة بعد حفظ التفضيلات.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TamamCard {
                TamamSectionHeader("الإشعارات والأصوات", iconRes = R.drawable.ic_tamam_notifications)
                TamamSelect("مدة بقاء الإشعار داخل التطبيق", durationOptions, duration, { "$it ثوانٍ" }, !saving) { value -> model.edit(ownerNow()) { it.copy(duration = value) } }
                OutlinedTextField(
                    lead,
                    { value -> model.edit(ownerNow()) { it.copy(lead = value) } },
                    label = { Text("مهلة التنبيه المبكر بالدقائق") },
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !saving,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = state.leadMinutes == null,
                    supportingText = if (state.leadMinutes == null) ({ Text("أدخل قيمة من 0 إلى 1440 دقيقة") }) else null
                )
                Text(
                    "0 = فوري، حتى 1440 دقيقة قبل نهاية آخر يوم للإجازة أو الإذن بتوقيت اليمن. الإعداد للعرض فقط.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.headingGap)) {
                        Text("تفعيل نغمة الإشعار", style = MaterialTheme.typography.bodyMedium)
                        Text(if (sound) "مفعلة" else "متوقفة", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = sound, onCheckedChange = { value -> model.edit(ownerNow()) { it.copy(sound = value) } }, enabled = !saving)
                }
                OutlinedButton(
                    onClick = {
                        val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                            putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION)
                            putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "اختر نغمة إشعارات التمام")
                        }
                        val request = model.beginTone(ownerNow())
                        if (request != null) {
                            toneRequest = request
                            try { ringtoneLauncher.launch(intent) }
                            catch (e: Exception) {
                                toneRequest = null
                                model.finishTone(request, ownerNow(), null)
                                UiHelper.showNotice(ctx, UserFacingErrors.message(e, "تعذر اختيار النغمة"))
                            }
                        }
                    },
                    enabled = !saving,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)
                ) {
                    Icon(painterResource(R.drawable.ic_tamam_notifications), contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("اختيار نغمة الإشعار")
                }
            }
            TamamCard {
                TamamSectionHeader("حفظ التفضيلات", iconRes = R.drawable.ic_tamam_check)
                Text("يحفظ هذا الزر إعدادات المظهر والجلسة والإشعارات معا.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (state.hasUnsavedChanges) {
                    TamamBanner("تغييرات غير محفوظة", "احفظ التفضيلات لاعتمادها أو ألغ التغييرات للعودة إلى آخر إعدادات محفوظة.", tone = TamamBannerTone.WARNING)
                } else {
                    Text("لا توجد تغييرات معلقة", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Button(
                    onClick = {
                        if (model.leadMinutes() == null) UiHelper.showNotice(ctx, "مهلة التنبيه يجب أن تكون من 0 إلى 1440 دقيقة")
                        else saveSettings()
                    },
                    enabled = !saving,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)
                ) { Text(if (state.saving) "جار الحفظ..." else "حفظ كافة الإعدادات") }
                if (state.hasUnsavedChanges) {
                    OutlinedButton(onClick = { model.discardDraft(ownerNow()) }, enabled = !saving,
                        shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)) {
                        Text("إلغاء التغييرات غير المحفوظة")
                    }
                }
            }
            if (user?.role == UserRole.SUPER_ADMIN || user?.role == UserRole.ADMIN) {
                OutlinedCard(
                    onClick = {
                        try {
                            if (saving) return@OutlinedCard
                            val current = app.repository.requireActiveSession()
                            if (!model.matches(current.sessionOwnerId to current.authVersion)) throw com.altamam.app.model.DomainException("تغيرت الجلسة؛ أعد فتح الشاشة")
                            if (current.role != UserRole.SUPER_ADMIN && current.role != UserRole.ADMIN) throw com.altamam.app.model.DomainException("الفحص والاستعادة محصوران بالإدارة العامة والإدارة")
                            startActivity(Intent(ctx, BackupActivity::class.java))
                        } catch (e: Exception) {
                            UiHelper.showNotice(ctx, UserFacingErrors.message(e, "انتهت الجلسة؛ يرجى تسجيل الدخول"))
                        }
                    },
                    shape = MaterialTheme.shapes.medium,
                    border = BorderStroke(1.dp, ext.cardBorder),
                    colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TamamIconBadge(iconRes = R.drawable.ic_tamam_shield, tint = MaterialTheme.colorScheme.secondary)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("النسخ الاحتياطي والاستعادة", style = MaterialTheme.typography.titleMedium)
                            Text("الفحص والاستعادة للإدارة العامة والإدارة؛ إنشاء وتصدير النسخ الكاملة للإدارة العامة فقط", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Icon(painterResource(R.drawable.ic_tamam_chevron_left), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                    }
                }
            }
            OutlinedButton(
                onClick = {
                    val owner = ownerNow()
                    if (owner != null && model.matches(owner)) {
                        runCatching { app.sessionManager.withOwner(owner) { app.repository.logout() } }
                        (activity as? BaseAuthActivity)?.redirectAfterPasswordChange()
                    }
                },
                enabled = !saving,
                shape = MaterialTheme.shapes.small,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
            ) {
                Icon(painterResource(R.drawable.ic_tamam_logout), contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("تسجيل الخروج")
            }
        }
        state.passwordOwner?.let { ChangePasswordDialog(it) }
    }

    override fun onDestroyView() {
        toneRequest = null
        model.clearView()
        super.onDestroyView()
    }

    private fun saveSettings() {
        val host = activity as? BaseAuthActivity ?: return
        val ctx = context ?: return
        val request = model.beginSave(ownerNow(), FontHelper.FONT_PAIRED) ?: return
        val updated = request.updated
        host.runAuthorizedTask({ AlTamamApp.instance.repository.saveAuthorizedSettings(updated) }) { result ->
            if (!isAdded || view == null) return@runAuthorizedTask
            if (!model.finishSave(request, ownerNow(), result.isSuccess)) return@runAuthorizedTask
            result.onSuccess {
                AlTamamThemeState.sync(updated)
                host.refreshInactivitySchedule()
                (host as? MainActivity)?.refreshAlertPresentation()
                UiHelper.showNotice(ctx, "تم حفظ تفضيلات العرض ومهلة الخمول بنجاح", playSound = true)
            }.onFailure { e -> UiHelper.showNotice(ctx, UserFacingErrors.message(e, "تعذر حفظ الإعدادات")) }
        }
    }

    private fun showChangePasswordDialog() {
        val ctx = context ?: return
        try {
            val user = AlTamamApp.instance.repository.requireActiveSession()
            model.openPassword(user.sessionOwnerId to user.authVersion)
        } catch (e: Exception) {
            UiHelper.showNotice(ctx, UserFacingErrors.message(e, "انتهت الجلسة؛ يرجى تسجيل الدخول"))
        }
    }

    @Composable
    private fun ChangePasswordDialog(owner: Pair<String, Long>) {
        val ctx = requireContext()
        var old by remember(owner) { mutableStateOf("") }
        var new by remember(owner) { mutableStateOf("") }
        var confirm by remember(owner) { mutableStateOf("") }
        var error by remember(owner) { mutableStateOf<String?>(null) }
        fun close() { old = ""; new = ""; confirm = ""; model.closePassword(owner) }
        AlertDialog(
            onDismissRequest = { close() },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            shape = MaterialTheme.shapes.large,
            title = { Text("تغيير كلمة المرور", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(Modifier.heightIn(max = TamamDesignTokens.dialogTextMaxHeight).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PasswordField(old, { old = it }, "كلمة المرور الحالية")
                    PasswordField(new, { new = it }, "كلمة المرور الجديدة")
                    PasswordField(confirm, { confirm = it }, "تأكيد كلمة المرور الجديدة")
                    Text("6 خانات وحرف إنجليزي على الأقل", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                Button(onClick = {
                    // The existing repository operation intentionally invalidates the session on success.
                    // Keep this completion path explicit rather than using a callback that requires the old session.
                    val request = model.beginPassword(owner, ownerNow()) ?: return@Button
                    try {
                        val repo = AlTamamApp.instance.repository
                        val current = repo.requireActiveSession()
                        if (owner != (current.sessionOwnerId to current.authVersion)) throw com.altamam.app.model.DomainException("تغيرت الجلسة؛ أعد فتح الشاشة")
                        AlTamamApp.instance.sessionManager.withOwner(owner) { repo.changeOwnPassword(old, new, confirm) }
                        model.finishPassword(request, true)
                        close()
                        UiHelper.showNotice(ctx, "تم تغيير كلمة المرور. يرجى تسجيل الدخول مجدداً", playSound = true)
                        (activity as? BaseAuthActivity)?.redirectAfterPasswordChange()
                    } catch (e: Exception) {
                        model.finishPassword(request, false)
                        error = UserFacingErrors.message(e, "تعذر تغيير كلمة المرور")
                    }
                }, shape = MaterialTheme.shapes.small, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("تحديث") }
            },
            dismissButton = { TextButton(onClick = { close() }, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("إلغاء") } }
        )
    }

    @Composable
    private fun PasswordField(value: String, onChange: (String) -> Unit, label: String) {
        OutlinedTextField(
            value,
            onChange,
            label = { Text(label) },
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
        )
    }
}
