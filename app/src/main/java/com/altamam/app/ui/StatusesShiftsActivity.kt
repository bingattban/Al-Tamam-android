package com.altamam.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import com.altamam.app.ui.compose.*
import com.altamam.app.R
import androidx.lifecycle.ViewModelProvider
import com.altamam.app.ui.state.*

import com.altamam.app.model.UserFacingErrors
import android.graphics.Color
import android.os.Bundle
import com.altamam.app.model.AttendanceStatus
import com.altamam.app.model.Shift
import com.altamam.app.util.UiHelper
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

/**
 * Section 6.2 & 17.7: Statuses (4 immutable core + smart ? + custom add/edit/archive + definition history) & Shifts.
 */
class StatusesShiftsActivity : BaseAuthActivity() {

    private lateinit var model: CatalogViewModel
    private val focusSection: String by lazy { intent.getStringExtra("focus_section") ?: "all" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return

        val user = activeUser ?: return
        model = ViewModelProvider(this)[CatalogViewModel::class.java]
        model.openView(user)

        setContentView(ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { AlTamamTheme { CatalogScreen() } }
        })
        renderAll()
    }

    private fun ownerNow(): Pair<String, Long>? = if (verifySessionOrRedirect()) activeUser?.let { it.sessionOwnerId to it.authVersion } else null

    private fun renderAll() {
        val request = model.beginLoad() ?: return
        runAuthorizedTask(task = { repo.listStatuses(includeArchived = true) to repo.listShifts(includeEmptyUnassigned = false) }, onResult = { result ->
            if (model.finishLoad(request, result)) result.onFailure {
                UiHelper.showNotice(this, UserFacingErrors.message(it, "تعذر تحميل الحالات والشفتات"))
            }
        })
    }

    @Composable
    private fun CatalogScreen() {
        val state by model.state.collectAsState()
        val statuses = state.statuses
        val shifts = state.shifts
        val loading = state.loading || state.busy
        val title = when (focusSection) { "statuses" -> "إدارة الحالات"; "shifts" -> "إدارة الشفتات"; else -> "الحالات والشفتات" }
        TamamScreen(title, "التعريفات المعتمدة والسجل التاريخي") {
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (focusSection != "shifts") {
                    item {
                        TamamCard {
                            TamamSectionHeader("تعريفات الحالات", iconRes = R.drawable.ic_tamam_tune)
                            Text("الحالات النشطة: ${statuses.count { !it.isArchived }} • المؤرشفة: ${statuses.count { it.isArchived }}", style = MaterialTheme.typography.bodyMedium)
                            Button(onClick = { showAddOrEditStatusDialog(null) }, enabled = !loading, modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("إضافة حالة مخصصة جديدة") }
                        }
                    }
                    items(statuses, key = { "status-${it.id}" }) { st ->
                        TamamCard {
                            val bg = runCatching { androidx.compose.ui.graphics.Color(Color.parseColor(st.colorHex)) }.getOrDefault(MaterialTheme.colorScheme.primary)
                            val fg = runCatching { androidx.compose.ui.graphics.Color(Color.parseColor(st.textColorHex)) }.getOrDefault(MaterialTheme.colorScheme.onPrimary)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Surface(color = bg, contentColor = readableForeground(fg, bg), shape = MaterialTheme.shapes.small) { Text(st.symbol, Modifier.padding(12.dp), style = MaterialTheme.typography.titleMedium) }
                                Column(Modifier.weight(1f)) {
                                    Text(st.name, style = MaterialTheme.typography.titleMedium)
                                    Text(when { st.isSmartPending -> "حالة نظامية ذكية"; st.isSystem -> "حالة أساسية ثابتة"; st.isArchived -> "مخصصة (مؤرشفة)"; else -> "حالة مخصصة" })
                                    Text(st.colorHex, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            if (!st.isSystem && !st.isSmartPending) {
                                if (!st.isArchived) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = { showAddOrEditStatusDialog(st) }, enabled = !loading, modifier = Modifier.weight(1f)) { Text("تعديل") }
                                    OutlinedButton(onClick = { archiveStatus(st) }, enabled = !loading, modifier = Modifier.weight(1f)) { Text("أرشفة") }
                                }
                                TextButton(onClick = { showStatusHistoryDialog(st) }, enabled = !loading) { Text("تاريخ التعريف") }
                            }
                        }
                    }
                }
                if (focusSection != "statuses") {
                    item { TamamCard {
                        TamamSectionHeader("الشفتات المعروضة: ${shifts.size}", iconRes = R.drawable.ic_tamam_calendar)
                        Button(onClick = { showAddOrRenameShiftDialog(null) }, enabled = !loading, modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("إضافة شفت جديد") }
                    } }
                    items(shifts, key = { "shift-${it.id}" }) { sh ->
                        TamamCard {
                            TamamSectionHeader(sh.name, iconRes = R.drawable.ic_tamam_calendar)
                            Text("عدد الأفراد النشطين: ${sh.activeEmployeeCount}" + if (sh.isDefaultUnassigned) " (شفت مؤقت لمراجعة الاستيراد)" else "")
                            if (!sh.isDefaultUnassigned) OutlinedButton(onClick = { showAddOrRenameShiftDialog(sh) }, enabled = !loading) { Text("تعديل الاسم") }
                        }
                    }
                }
            }
        }
        state.statusEdit?.let { StatusEditor(it) }
        state.shiftEdit?.let { ShiftEditor(it) }
        state.historyText?.let { (title, text) ->
            AlertDialog(onDismissRequest = { model.closeHistory() }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                title = { Text(title) }, text = { LazyColumn(Modifier.heightIn(max = 400.dp)) { item { Text(text) } } },
                confirmButton = { TextButton(onClick = { model.closeHistory() }) { Text("إغلاق") } })
        }
    }

    private fun archiveStatus(st: AttendanceStatus) {
        val token = model.beginArchive(st, ownerNow()) ?: return
        runAuthorizedTask(task = { repo.archiveOrDeleteCustomStatus(st.id, st) }, onResult = { result ->
            if (model.finishMutation(token, result.isSuccess)) result.onSuccess { renderAll(); UiHelper.showNotice(this, it) }
                .onFailure { UiHelper.showNotice(this, UserFacingErrors.message(it, "تعذرت العملية")) }
        })
    }

    private fun showStatusHistoryDialog(st: AttendanceStatus) {
        val token = model.beginHistory(st, ownerNow()) ?: return
        runAuthorizedTask({ repo.getStatusDefinitionHistory(st.id) }) { result ->
            if (model.finishHistory(token, st, result)) result.onFailure { UiHelper.showNotice(this, UserFacingErrors.message(it, "تعذر تحميل تاريخ الحالة")) }
        }
    }

    private fun showAddOrEditStatusDialog(existing: AttendanceStatus?) { model.openStatus(existing, ownerNow()) }
    private fun showAddOrRenameShiftDialog(existing: Shift?) { model.openShift(existing, ownerNow()) }

    @Composable
    private fun StatusEditor(edit: StatusEdit) {
        val state by model.state.collectAsState()
        val saving = state.busy
        val existing = edit.existing
        var name by remember(edit) { mutableStateOf(existing?.name ?: "") }
        var symbol by remember(edit) { mutableStateOf(existing?.symbol ?: "") }
        var color by remember(edit) { mutableStateOf(existing?.colorHex ?: "#6A1B9A") }
        var error by remember(edit) { mutableStateOf<String?>(null) }
        AlertDialog(onDismissRequest = { if (!saving) model.closeStatus() }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, dismissOnBackPress = !saving, dismissOnClickOutside = !saving),
            title = { Text(if (existing == null) "إضافة حالة مخصصة" else "تعديل حالة مخصصة") },
            text = { Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("اسم الحالة") }, enabled = !saving, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(symbol, { symbol = it }, label = { Text("الرمز") }, enabled = !saving, singleLine = true, modifier = Modifier.fillMaxWidth())
                StatusColorPalette(color, symbol, !saving) { color = it }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
            } }, confirmButton = { TextButton(enabled = !saving, onClick = {
                val n = name; val sy = symbol; val c = color
                val token = model.beginStatusSave(edit, ownerNow()) ?: return@TextButton
                error = null
                runAuthorizedTask({
                    if (existing == null) repo.addCustomStatus(n, sy, c)
                    else repo.updateCustomStatus(existing.id, n, sy, c, existing)
                }) { result ->
                    if (model.finishMutation(token, result.isSuccess)) result.onSuccess { renderAll(); UiHelper.showNotice(this, "تم حفظ الحالة بنجاح", playSound = true) }
                        .onFailure { error = UserFacingErrors.message(it, "تعذر حفظ الحالة") }
                }
            }) { Text("حفظ") } }, dismissButton = { TextButton(enabled = !saving, onClick = { model.closeStatus() }) { Text("إلغاء") } })
    }

    @Composable
    private fun StatusColorPalette(selected: String, symbol: String, enabled: Boolean, onSelect: (String) -> Unit) {
        // Dark and medium hues retain contrast with the stored white status glyph.
        val palette = listOf(
            "#B71C1C" to "أحمر داكن", "#AD1457" to "وردي داكن", "#6A1B9A" to "بنفسجي", "#4527A0" to "بنفسجي داكن", "#283593" to "نيلي",
            "#1565C0" to "أزرق", "#0277BD" to "أزرق سماوي", "#006064" to "سماوي داكن", "#00695C" to "تركوازي", "#2E7D32" to "أخضر",
            "#33691E" to "زيتوني", "#827717" to "ليموني داكن", "#795500" to "ذهبي داكن", "#A34B00" to "برتقالي", "#BF360C" to "برتقالي داكن",
            "#6D4C41" to "بني", "#455A64" to "أزرق رمادي", "#37474F" to "رمادي داكن", "#616161" to "رمادي", "#212121" to "فحمي"
        )
        val chosen = runCatching { ComposeColor(Color.parseColor(selected)) }.getOrDefault(MaterialTheme.colorScheme.primary)
        Text("اختر لون الحالة", style = MaterialTheme.typography.titleSmall)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Surface(color = chosen, contentColor = readableForeground(ComposeColor.White, chosen), shape = MaterialTheme.shapes.small) {
                Text(symbol.ifBlank { "رمز" }, Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
            }
            Text(palette.firstOrNull { it.first.equals(selected, true) }?.second ?: "اللون الحالي المحفوظ")
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val columns = ((maxWidth.value + 4f) / 52f).toInt().coerceIn(1, 5)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                palette.chunked(columns).forEach { colors ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        colors.forEach { (hex, label) ->
                            val bg = ComposeColor(Color.parseColor(hex))
                            val checked = hex.equals(selected, true)
                            Box(Modifier.weight(1f).height(48.dp)
                                .selectable(selected = checked, enabled = enabled, role = Role.RadioButton, onClick = { onSelect(hex) })
                                .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
                                Surface(modifier = Modifier.size(32.dp), shape = CircleShape, color = bg,
                                    border = BorderStroke(if (checked) 3.dp else 1.dp, if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)) {
                                    Box(contentAlignment = Alignment.Center) {
                                        if (checked) Text("✓", color = readableForeground(ComposeColor.White, bg))
                                    }
                                }
                            }
                        }
                        repeat(columns - colors.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }

    @Composable
    private fun ShiftEditor(edit: ShiftEdit) {
        val state by model.state.collectAsState()
        val saving = state.busy
        val existing = edit.existing
        var name by remember(edit) { mutableStateOf(existing?.name ?: "") }
        var error by remember(edit) { mutableStateOf<String?>(null) }
        AlertDialog(onDismissRequest = { if (!saving) model.closeShift() }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, dismissOnBackPress = !saving, dismissOnClickOutside = !saving),
            title = { Text(if (existing == null) "إضافة شفت جديد" else "تعديل اسم الشفت") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("اسم الشفت") }, enabled = !saving, singleLine = true, modifier = Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
            } }, confirmButton = { TextButton(enabled = !saving, onClick = {
                val n = name
                val token = model.beginShiftSave(edit, ownerNow()) ?: return@TextButton
                error = null
                runAuthorizedTask({ if (existing == null) repo.addShift(n) else repo.renameShift(existing.id, n, existing.name) }) { result ->
                    if (model.finishMutation(token, result.isSuccess)) result.onSuccess { renderAll(); UiHelper.showNotice(this, "تم حفظ الشفت بنجاح", playSound = true) }
                        .onFailure { error = UserFacingErrors.message(it, "تعذر حفظ الشفت") }
                }
            }) { Text("حفظ") } }, dismissButton = { TextButton(enabled = !saving, onClick = { model.closeShift() }) { Text("إلغاء") } })
    }
    override fun onDestroy() {
        if (::model.isInitialized) model.clearView()
        super.onDestroy()
    }
}
