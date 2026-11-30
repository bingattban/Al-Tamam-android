package com.altamam.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import com.altamam.app.ui.compose.*
import com.altamam.app.R

import com.altamam.app.model.UserFacingErrors
import android.os.Bundle
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.altamam.app.model.Employee
import androidx.lifecycle.ViewModelProvider
import com.altamam.app.ui.state.*
import com.altamam.app.util.DateUtils
import com.altamam.app.util.UiHelper

/**
 * Section 6.1.ب: Force Personnel Roster — Add, Edit (with effective-dated history), Logical Removal (disabling linked supervisor).
 */
class PersonnelActivity : BaseAuthActivity() {

    private lateinit var model: PersonnelViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return

        val user = activeUser ?: return
        model = ViewModelProvider(this)[PersonnelViewModel::class.java]
        model.openView(user)

        setContentView(ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { AlTamamTheme { PersonnelScreen(); PersonnelDialogs(); MessageDialogs() } }
        })
        refreshList()
    }

    @Composable
    private fun PersonnelScreen() {
        val state by model.state.collectAsState()
        val employees = state.employees
        val loading = state.loading
        val mutationBusy = state.mutationBusy
        val searchQuery = state.searchQuery
        TamamScreen("أسماء القوة", "إدارة الأفراد والعضويات التاريخية") {
            val actionsEnabled = !loading && !mutationBusy
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val controlsHeight = maxHeight * 0.55f
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                    Column(Modifier.heightIn(max = controlsHeight).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                        BoxWithConstraints(Modifier.fillMaxWidth()) {
                            val wide = maxWidth >= 540.dp && LocalDensity.current.fontScale < TamamDesignTokens.largeFontScale
                            if (wide) {
                                Row(horizontalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                                    PersonnelActions(actionsEnabled, Modifier.weight(2f))
                                    RejoinAction(actionsEnabled, Modifier.weight(1f))
                                }
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                                    PersonnelActions(actionsEnabled, Modifier.fillMaxWidth())
                                    RejoinAction(actionsEnabled, Modifier.fillMaxWidth())
                                }
                            }
                        }
                        OutlinedTextField(searchQuery, { if (model.search(it)) refreshList() }, label = { Text("بحث بالاسم أو الرقم (ع) أو الرتبة") },
                            trailingIcon = { if (searchQuery.isNotBlank()) TextButton(onClick = { if (model.search("")) refreshList() }, enabled = !mutationBusy) { Text("مسح") } },
                            enabled = !mutationBusy, singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                    if (loading || mutationBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(if (loading) "جاري تحميل الأسماء..." else "عدد النتائج: ${employees.size}", style = MaterialTheme.typography.labelLarge)
                    if (!loading && employees.isEmpty()) Text("لا توجد أسماء مطابقة")
                    TamamRosterTable(employees, listOf("الرقم" to 42, "الرقم (ع)" to 76, "الرتبة" to 84,
                        "الاسم" to 190, "الشفت" to 90, "الإجراءات" to 184), Modifier.weight(1f), key = { it.id }) { index, emp ->
                        TamamRosterCell((index + 1).toString(), 42)
                        TamamRosterCell(emp.employeeCode, 76)
                        TamamRosterCell(emp.rank, 84)
                        TamamRosterCell(emp.fullName, 190)
                        TamamRosterCell(emp.shiftName, 90)
                        if (LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale) {
                            Column(Modifier.width(184.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                TextButton(onClick = { showEditEmployeeDialog(emp) }, enabled = actionsEnabled, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("تعديل") }
                                TextButton(onClick = { UiHelper.showEmployeeProfileDialog(this@PersonnelActivity, emp.id) }, enabled = actionsEnabled, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("الملف الشخصي") }
                            }
                        } else {
                            Row(Modifier.width(184.dp), horizontalArrangement = Arrangement.Center) {
                                TextButton(onClick = { showEditEmployeeDialog(emp) }, enabled = actionsEnabled, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("تعديل") }
                                TextButton(onClick = { UiHelper.showEmployeeProfileDialog(this@PersonnelActivity, emp.id) }, enabled = actionsEnabled, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("الملف الشخصي") }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun PersonnelActions(enabled: Boolean, modifier: Modifier) {
        BoxWithConstraints(modifier) {
            val stacked = maxWidth < 300.dp || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale
            if (stacked) {
                Column(verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                    Button(onClick = { showAddEmployeeDialog() }, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("إضافة فرد") }
                    OutlinedButton(onClick = { showRemoveEmployeesDialog() }, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("إزالة من القوة") }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                    Button(onClick = { showAddEmployeeDialog() }, enabled = enabled, modifier = Modifier.weight(1f).heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("إضافة فرد") }
                    OutlinedButton(onClick = { showRemoveEmployeesDialog() }, enabled = enabled, modifier = Modifier.weight(1f).heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("إزالة من القوة") }
                }
            }
        }
    }

    @Composable
    private fun RejoinAction(enabled: Boolean, modifier: Modifier) {
        OutlinedButton(onClick = { showRejoinDialog() }, enabled = enabled, modifier = modifier.heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("إعادة فرد للقوة") }
    }

    private fun refreshList() {
        val request = model.beginLoad() ?: return
        runAuthorizedTask(task = { repo.listShifts(includeEmptyUnassigned = true) to repo.listActiveEmployees(request.query) }, latestKey = "personnel-search", onResult = { result ->
            if (model.finishLoad(request, result)) result.onFailure { UiHelper.showNotice(this, UserFacingErrors.message(it, "تعذر تحميل الأفراد")) }
        })
    }

    private fun ownerNow(): Pair<String, Long>? = if (verifySessionOrRedirect()) activeUser?.let { it.sessionOwnerId to it.authVersion } else null
    private fun ownerValid(owner: Pair<String, Long>) = ownerNow() == owner

    private fun showAddEmployeeDialog() {
        val owner = ownerNow() ?: return
        if (!model.openEditor(null, owner) && model.state.value.shifts.none { !it.isDefaultUnassigned }) UiHelper.showNotice(this, "يرجى إضافة شفت أولاً")
    }

    private fun showEditEmployeeDialog(emp: Employee) {
        val owner = ownerNow() ?: return
        if (!model.openEditor(emp, owner) && model.state.value.shifts.none { !it.isDefaultUnassigned || it.id == emp.shiftId }) UiHelper.showNotice(this, "لا توجد شفتات صالحة")
    }

    @Composable
    private fun PersonnelDialogs() {
        val state by model.state.collectAsState()
        state.editor?.let { request -> key(request) { EmployeeEditor(request) } }
        state.selection?.let { request -> key(request) { MemberSelection(request) } }
    }

    @Composable
    private fun EmployeeEditor(request: Editor) {
        val state by model.state.collectAsState()
        val mutationBusy = state.mutationBusy
        val emp = request.emp
        var code by remember { mutableStateOf(emp?.employeeCode.orEmpty()) }
        var name by remember { mutableStateOf(emp?.fullName.orEmpty()) }
        var rank by remember { mutableStateOf(emp?.rank.orEmpty()) }
        var shiftId by remember { mutableStateOf(request.options.firstOrNull { it.id == emp?.shiftId }?.id ?: request.options.first().id) }
        var effectiveDate by remember { mutableStateOf(DateUtils.todayStr()) }
        var error by remember { mutableStateOf<String?>(null) }
        AlertDialog(onDismissRequest = { if (!mutationBusy) model.closeEditor() },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, dismissOnBackPress = !mutationBusy, dismissOnClickOutside = !mutationBusy),
            title = { Text(if (emp == null) "إضافة فرد جديد للقوة" else "تعديل بيانات فرد") },
            text = { Column(Modifier.heightIn(max = TamamDesignTokens.dialogTextMaxHeight).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                TamamSectionHeader("البيانات الأساسية", iconRes = R.drawable.ic_tamam_person)
                OutlinedTextField(code, { code = it }, label = { Text("الرقم (ع)") }, singleLine = true, enabled = !mutationBusy, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(name, { name = it }, label = { Text("الاسم الرباعي") }, singleLine = true, enabled = !mutationBusy, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(rank, { rank = it }, label = { Text("الرتبة") }, singleLine = true, enabled = !mutationBusy, modifier = Modifier.fillMaxWidth())
                HorizontalDivider()
                TamamSectionHeader("الشفت والتاريخ الوظيفي", iconRes = R.drawable.ic_tamam_history)
                TamamSelect("الشفت", request.options.map { it.id }, shiftId, { id -> request.options.first { it.id == id }.name }, !mutationBusy) { shiftId = it }
                if (emp != null) Text("يحدد تاريخ السريان متى يبدأ تطبيق التغيير في السجل التاريخي.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (emp != null) TamamDateButton(effectiveDate, onSelected = { effectiveDate = it }, enabled = !mutationBusy, modifier = Modifier.fillMaxWidth()) { Text("تاريخ سريان التغيير: $effectiveDate") }
                if (emp != null) TextButton(onClick = { model.closeEditor(); if (ownerValid(request.owner)) UiHelper.showEmployeeProfileDialog(this@PersonnelActivity, emp.id) }, enabled = !mutationBusy) { Text("الملف الشخصي") }
                error?.let { TamamBanner("تحقق من البيانات", it, TamamBannerTone.DANGER) }
                if (mutationBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
            } },
            confirmButton = { TextButton(enabled = !mutationBusy, onClick = {
                if (code.isBlank() || name.isBlank() || rank.isBlank()) error = "أكمل الرقم (ع) والاسم والرتبة"
                else if (!ownerValid(request.owner)) model.closeEditor()
                else reviewEmployee(request, code.trim(), rank.trim(), name.trim(), shiftId, effectiveDate)
            }) { Text(if (emp == null) "إضافة" else "حفظ التعديل") } },
            dismissButton = { TextButton(enabled = !mutationBusy, onClick = { model.closeEditor() }) { Text("إلغاء") } })
    }

    private fun reviewEmployee(request: Editor, code: String, rank: String, name: String, shiftId: String, effectiveDate: String) {
        val token = model.beginEditorReview(request, ownerNow()) ?: return
        val emp = request.emp
        runAuthorizedTask(task = { if (emp == null) repo.checkDuplicateFullName(name) else name != emp.fullName && repo.checkDuplicateFullName(name, emp.id) }, onResult = { result ->
            if (!model.isPending(token) || !ownerValid(request.owner)) return@runAuthorizedTask
            result.onSuccess { duplicate ->
                if (!model.acceptEditorReview(token, request)) return@onSuccess
                if (duplicate) showMessage("تحذير تطابق الاسم", "يوجد فرد آخر مسجل بالاسم نفسه ($name). هل أنت متأكد أنه شخص مختلف؟", positive = "نعم، احفظ", negative = "إلغاء", onCancel = { model.cancelOperation(token) }) {
                    saveEmployee(token, request, code, rank, name, shiftId, effectiveDate, true)
                } else saveEmployee(token, request, code, rank, name, shiftId, effectiveDate, false)
            }.onFailure { model.cancelOperation(token); UiHelper.showNotice(this, UserFacingErrors.message(it, "تعذر التحقق من الاسم")) }
        })
    }

    private fun saveEmployee(token: PersonnelOperation, request: Editor, code: String, rank: String, name: String, shiftId: String, effectiveDate: String, duplicateNameConfirmed: Boolean) {
        if (!model.beginCommit(token, ownerNow())) { model.cancelOperation(token); return }
        val emp = request.emp
        runAuthorizedTask(task = {
            if (emp == null) repo.addEmployee(code, rank, name, shiftId, duplicateNameConfirmed = duplicateNameConfirmed)
            else repo.updateEmployee(employeeId = emp.id, expectedVersion = emp.version, newEmployeeCode = code, newRank = rank, newFullName = name,
                newShiftId = shiftId, effectiveDate = effectiveDate, duplicateNameConfirmed = duplicateNameConfirmed)
        }, onResult = { result ->
            if (!model.finishCommit(token)) return@runAuthorizedTask
            result.onSuccess { refreshList(); UiHelper.showNotice(this, if (emp == null) "تمت إضافة الفرد إلى القوة بنجاح" else "تم حفظ التعديل وتوثيقه في السجل التاريخي", playSound = true) }
                .onFailure { UiHelper.showNotice(this, UserFacingErrors.message(it, "تعذر حفظ الفرد")) }
        })
    }

    private fun showRejoinDialog() = loadSelection(true)
    private fun showRemoveEmployeesDialog() = loadSelection(false)

    private fun loadSelection(rejoin: Boolean) {
        val token = model.beginSelectionLoad(ownerNow()) ?: return
        runAuthorizedTask(task = { if (rejoin) repo.listRemovedEmployees() else repo.listActiveEmployees() }, onResult = { result ->
            if (!model.finishSelectionLoad(token, result.getOrNull(), rejoin)) return@runAuthorizedTask
            result.onSuccess { people ->
                if (people.isEmpty()) UiHelper.showNotice(this, if (rejoin) "لا يوجد أفراد مزالون" else "لا يوجد أفراد نشطون للإزالة")
            }.onFailure { UiHelper.showNotice(this, UserFacingErrors.message(it, "تعذر تحميل الأفراد")) }
        })
    }

    @Composable
    private fun MemberSelection(request: Selection) {
        val selected = remember { mutableStateListOf<String>() }
        var query by remember { mutableStateOf("") }
        val filtered = remember(request, query) { request.people.filter { it.fullName.contains(query.trim(), true) || it.employeeCode.contains(query.trim(), true) } }
        val visibleSelected = filtered.count { it.id in selected }
        val hiddenSelected = selected.size - visibleSelected
        AlertDialog(onDismissRequest = { model.closeSelection() }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text(if (request.rejoin) "اختر الفرد المراد إعادته" else "إزالة من القوة (حذف منطقي مع حفظ التاريخ)") },
            text = { LazyColumn(Modifier.heightIn(max = TamamDesignTokens.dialogTextMaxHeight).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                        Text(if (request.rejoin) "يمكن اختيار فرد واحد؛ يبقى تاريخه محفوظا." else "يمكن اختيار عدة أفراد؛ تبقى السجلات السابقة محفوظة.", style = MaterialTheme.typography.bodySmall)
                        TamamSearchField(query, { query = it }, "بحث بالاسم أو الرقم (ع)")
                        Text("النتائج: ${filtered.size} من ${request.people.size}", style = MaterialTheme.typography.labelLarge)
                        TamamSectionHeader("المحددون: ${selected.size} | ظاهرون: $visibleSelected", iconRes = R.drawable.ic_tamam_check)
                        if (hiddenSelected > 0) Text("خارج نتائج البحث: $hiddenSelected (يشملهم التأكيد)", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        if (selected.isNotEmpty()) TextButton(onClick = { selected.clear() }) { Text("مسح التحديد") }
                        if (filtered.isEmpty()) Text("لا توجد أسماء مطابقة", style = MaterialTheme.typography.bodySmall)
                    }
                }
                itemsIndexed(filtered, key = { _, employee -> employee.id }) { _, employee ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(employee.id in selected, onCheckedChange = { checked -> if (request.rejoin) selected.clear(); if (checked) { if (employee.id !in selected) selected.add(employee.id) } else selected.remove(employee.id) })
                        Column(Modifier.weight(1f).padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(employee.fullName, style = MaterialTheme.typography.titleSmall)
                            Text("الرقم (ع): ${employee.employeeCode} | الرتبة: ${employee.rank}", style = MaterialTheme.typography.bodySmall)
                            Text(if (request.rejoin) "تاريخ الإزالة: ${employee.removedDate.orEmpty()}" else "الشفت: ${employee.shiftName}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    HorizontalDivider()
                }
            } }, confirmButton = { TextButton(enabled = selected.isNotEmpty(), onClick = {
                val people = request.people.filter { it.id in selected }
                if (ownerValid(request.owner)) confirmMembershipChange(request, people)
            }) { Text("مراجعة") } }, dismissButton = { TextButton(onClick = { model.closeSelection() }) { Text("إلغاء") } })
    }

    private fun confirmMembershipChange(request: Selection, people: List<Employee>) {
        val token = model.beginMembership(request, people, ownerNow()) ?: return
        if (request.rejoin) {
            val employee = people.singleOrNull() ?: run { model.cancelOperation(token); return }
            showMessage("تأكيد العودة للقوة", "سيعاد ${employee.fullName} إلى القوة بتاريخ اليوم، دون حالة حضور ابتدائية أو تفعيل حساب المشرف السابق.", positive = "تأكيد", negative = "إلغاء", onCancel = { model.cancelOperation(token) }) {
                if (!model.beginCommit(token, ownerNow())) { model.cancelOperation(token); return@showMessage }
                runAuthorizedTask(task = { repo.rejoinEmployee(employee.id, employee.version) }, onResult = { outcome ->
                    if (!model.finishCommit(token)) return@runAuthorizedTask
                    outcome.onSuccess { refreshList(); UiHelper.showNotice(this, "تمت إعادة الفرد للقوة مع حفظ التاريخ") }
                        .onFailure { UiHelper.showNotice(this, UserFacingErrors.message(it, "تعذرت إعادة الفرد")) }
                })
            }
        } else {
            val toRemove = people.map { it.id }
            val versions = people.associate { it.id to it.version }
            showMessage("تأكيد إزالة ${toRemove.size} فرد من القوة", "سيتم حفظ التاريخ الوظيفي والحضور السابق، وتعطيل أي مشرف مرتبط فوراً.\n\n" + people.joinToString("\n") { "• ${it.employeeCode} — ${it.fullName}" }, positive = "نعم، أزل الأفراد المحددين", negative = "إلغاء", onCancel = { model.cancelOperation(token) }) {
                if (!model.beginCommit(token, ownerNow())) { model.cancelOperation(token); return@showMessage }
                runAuthorizedTask(task = { repo.removeEmployeesFromForce(toRemove, versions) }, onResult = { result ->
                    if (!model.finishCommit(token)) return@runAuthorizedTask
                    result.onSuccess { (removed, disabledSups) ->
                        refreshList()
                        showMessage("نتيجة الإزالة", "تمت إزالة $removed فرداً من القوة النشطة مع حفظ السجلات التاريخية." + if (disabledSups > 0) "\nتم تعطيل $disabledSups حساب مشرف مرتبط بهم فوراً." else "")
                    }.onFailure { UiHelper.showNotice(this, UserFacingErrors.message(it, "تعذرت الإزالة")) }
                })
            }
        }
    }
    override fun onDestroy() {
        if (::model.isInitialized) model.clearView()
        super.onDestroy()
    }
}
