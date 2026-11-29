package com.altamam.app.ui

import android.os.Bundle
import android.app.TimePickerDialog
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import com.altamam.app.util.AlertPresentationPolicy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import kotlinx.coroutines.delay
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import com.altamam.app.model.*
import com.altamam.app.ui.compose.*
import com.altamam.app.util.DateUtils
import androidx.compose.runtime.saveable.rememberSaveable

/** Notes use the existing authorized notification feed; no direct storage access from UI. */
class ReminderNotesActivity : BaseAuthActivity() {
    private var notes by mutableStateOf<List<SmartNotification>>(emptyList())
    private var busy by mutableStateOf(false)
    private var error by mutableStateOf("")
    private var foreground by mutableStateOf(false)
    override fun screenAccessError(user: UserAccount): String? =
        if (user.role in setOf(UserRole.ADMIN, UserRole.SUPER_ADMIN)) null else "الملاحظات متاحة للإدارة والإدارة العامة فقط"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing || activeUser == null) return
        setContentView(ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { AlTamamTheme { NotesScreen(); MessageDialogs() } }
        })
        reload()
    }

    override fun onResume() { super.onResume(); foreground = true }
    override fun onPause() { foreground = false; super.onPause() }

    private fun reload() {
        busy = true
        error = ""
        runAuthorizedTask({ repo.listReminderNotes() }) { result ->
            busy = false
            result.onSuccess { notes = it }.onFailure { error = UserFacingErrors.message(it, "تعذر تحميل الملاحظات") }
        }
    }

    private fun confirmStateChange(note: SmartNotification, delete: Boolean) {
        showMessage(if (delete) "تأكيد حذف الملاحظة" else "تأكيد إيقاف التنبيه",
            "ستتوقف العروض المتبقية لجميع المستخدمين. ${if (delete) "ستختفي الملاحظة من القائمة." else "ستبقى الملاحظة في سجل الإدارة."}",
            if (delete) "حذف" else "إيقاف", "إلغاء", onConfirm = {
                busy = true; error = ""
                runAuthorizedTask({ repo.changeReminderNoteState(note.id, delete) }) { result ->
                    busy = false
                    result.onSuccess { reload() }.onFailure { error = UserFacingErrors.message(it, "تعذر تعديل الملاحظة") }
                }
            })
    }

    @Composable private fun NotesScreen() {
        var title by remember { mutableStateOf("") }
        var message by remember { mutableStateOf("") }
        var reminderDate by rememberSaveable { mutableStateOf(DateUtils.todayStr()) }
        var reminderTime by rememberSaveable { mutableStateOf(LocalTime.now(DateUtils.OFFICIAL_ZONE_ID).format(DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT))) }
        var repeats by rememberSaveable { mutableStateOf("1") }
        var intervalMinutes by rememberSaveable { mutableStateOf(5) }
        var filter by remember { mutableStateOf<AlertPresentationPolicy.ReminderState?>(null) }
        var now by remember { mutableStateOf(java.time.Instant.now()) }
        LaunchedEffect(foreground) {
            if (foreground) while (true) { now = java.time.Instant.now(); delay(15_000L) }
        }
        val visibleNotes = notes.filter { filter == null || AlertPresentationPolicy.reminderState(it, now) == filter }
        val repeatCount = repeats.toIntOrNull()?.takeIf { it in 1..AlertPresentationPolicy.MAX_REMINDER_REPEATS }
        val validDate = DateUtils.isValidIsoDate(reminderDate) && !DateUtils.parseDate(reminderDate).isBefore(DateUtils.today())
        TamamScreen("الملاحظات", "إرسال تذكيرات لجميع المستخدمين") {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error.isNotEmpty()) TamamBanner("تعذر إكمال العملية", error, TamamBannerTone.DANGER)
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                item {
                    TamamCard {
                        TamamSectionHeader("ملاحظة جديدة")
                        OutlinedTextField(title, { if (it.length <= 120) title = it }, enabled = !busy, label = { Text("العنوان") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                        OutlinedTextField(message, { if (it.length <= 2000) message = it }, enabled = !busy, label = { Text("الملاحظة") }, modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 6)
                        TamamDateButton(reminderDate, Modifier.fillMaxWidth(), enabled = !busy, onSelected = { reminderDate = it }) {
                            Text("تاريخ ظهور التنبيه: $reminderDate")
                        }
                        OutlinedButton(onClick = {
                            val initial = LocalTime.parse(reminderTime)
                            val picker = TimePickerDialog(this@ReminderNotesActivity, { _, hour, minute ->
                                reminderTime = String.format(Locale.ROOT, "%02d:%02d", hour, minute)
                            }, initial.hour, initial.minute, true)
                            picker.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                            picker.show()
                        }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("ساعة ظهور التنبيه: $reminderTime") }
                        OutlinedTextField(repeats, { if (it.length <= 3 && it.all { c -> c in '0'..'9' }) repeats = it },
                            enabled = !busy, label = { Text("عدد مرات الظهور (1–100)") }, singleLine = true,
                            isError = repeatCount == null, keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number), modifier = Modifier.fillMaxWidth())
                        TamamSelect("الفاصل بين مرات الظهور", AlertPresentationPolicy.REMINDER_INTERVAL_OPTIONS, intervalMinutes, { "$it دقيقة" }, enabled = !busy) { intervalMinutes = it }
                        Text("نافذة منبثقة بتوقيت اليمن، ثم كل $intervalMinutes دقيقة بعد إغلاقها حتى يكتمل العدد لكل مستخدم. إذا كان الموعد قد فات اليوم تظهر عند أول فتح متاح.", style = MaterialTheme.typography.bodySmall)
                        if (!validDate) Text("اختر تاريخ اليوم أو تاريخا مستقبليا", color = MaterialTheme.colorScheme.error)
                        Button(onClick = {
                            val t = title.trim(); val m = message.trim(); val d = reminderDate; val time = reminderTime; val n = repeatCount ?: return@Button; val interval = intervalMinutes
                            showMessage("تأكيد حفظ الملاحظة", "ستظهر نافذة الملاحظة ابتداء من $d الساعة $time بتوقيت اليمن، $n مرة لكل مستخدم، بفاصل $interval دقيقة.", "حفظ", "إلغاء", onConfirm = {
                                busy = true; error = ""
                                runAuthorizedTask({ repo.addReminderNote(t, m, d, time, n, interval) }) { result ->
                                    busy = false
                                    result.onSuccess { title = ""; message = ""; reminderDate = DateUtils.todayStr(); repeats = "1"; intervalMinutes = 5; reload() }.onFailure { error = UserFacingErrors.message(it, "تعذر حفظ الملاحظة") }
                                }
                            })
                        }, enabled = !busy && validDate && repeatCount != null && title.isNotBlank() && message.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("حفظ الملاحظة") }
                    }
                }
                item {
                    TamamCard {
                        TamamSectionHeader("الملاحظات المحفوظة", badgeText = "${visibleNotes.size}/${notes.size}")
                        TamamSelect("عرض الملاحظات", listOf(null, AlertPresentationPolicy.ReminderState.SCHEDULED, AlertPresentationPolicy.ReminderState.DUE, AlertPresentationPolicy.ReminderState.STOPPED), filter,
                            { state -> when (state) {
                                null -> "الكل"
                                AlertPresentationPolicy.ReminderState.SCHEDULED -> "مجدولة"
                                AlertPresentationPolicy.ReminderState.DUE -> "حل موعدها"
                                AlertPresentationPolicy.ReminderState.STOPPED -> "موقوفة"
                            } }) { filter = it }
                        OutlinedButton(onClick = { reload() }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("تحديث القائمة") }
                    }
                }
                if (!busy && visibleNotes.isEmpty()) item { TamamEmptyState("لا توجد ملاحظات في هذا التصنيف", "يمكن تغيير التصنيف أو تحديث القائمة") }
                items(visibleNotes, key = { it.id }) { note ->
                    TamamCard {
                        Text(note.title, style = MaterialTheme.typography.titleMedium)
                        val scheduled = note.reminderDate
                        val state = AlertPresentationPolicy.reminderState(note, now)
                        val colors = LocalAlTamamColors.current
                        val (label, background, foreground) = when (state) {
                            AlertPresentationPolicy.ReminderState.STOPPED -> Triple("موقوفة", colors.dangerContainer, colors.danger)
                            AlertPresentationPolicy.ReminderState.SCHEDULED -> Triple("مجدولة", colors.infoContainer, colors.info)
                            AlertPresentationPolicy.ReminderState.DUE -> Triple("حل موعدها", colors.warningContainer, colors.warning)
                        }
                        TamamStatusPill(label, background, foreground)
                        Text(if (scheduled == null) "ظهور فوري" else "$scheduled — ${note.reminderTime} بتوقيت اليمن", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("عدد مرات الظهور لكل مستخدم: ${note.reminderRepeatCount} — الفاصل: ${note.reminderIntervalMinutes} دقيقة", style = MaterialTheme.typography.bodySmall)
                        Text(note.message)
                        OutlinedButton(onClick = { confirmStateChange(note, false) }, enabled = !busy && !note.reminderStopped, modifier = Modifier.fillMaxWidth()) { Text("إيقاف التنبيه") }
                        OutlinedButton(onClick = { confirmStateChange(note, true) }, enabled = !busy, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("حذف الملاحظة") }
                    }
                }
            }
        }
    }
}
