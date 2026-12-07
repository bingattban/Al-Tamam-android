package com.altamam.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import com.altamam.app.ui.compose.*
import com.altamam.app.R
import androidx.lifecycle.ViewModelProvider
import com.altamam.app.ui.state.*

import com.altamam.app.model.UserFacingErrors
import android.os.Bundle
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.altamam.app.model.Employee
import com.altamam.app.model.UserAccount
import com.altamam.app.model.UserRole
import com.altamam.app.model.DomainException
import com.altamam.app.util.UiHelper

/**
 * Sections 2.3, 2.4 & 6.5: User Management — Add, Edit, Enable/Disable, Reset Password, Delete
 * Strictly restricted to Admin & Super Admin.
 */
class UsersActivity : BaseAuthActivity() {

    private lateinit var model: UsersViewModel
    private fun ownerNow(): Pair<String, Long>? = if (verifySessionOrRedirect()) activeUser?.let { it.sessionOwnerId to it.authVersion } else null
    private fun ownerValid(owner: Pair<String, Long>) = ownerNow() == owner
    private fun openEditor(target: UserAccount?, reset: Boolean = false) {
        val request = model.beginEditor(target, reset, ownerNow()) ?: return
        runAuthorizedTask(task = { if (reset) emptyList() else repo.listActiveEmployees() }, onResult = { result ->
            if (model.finishEditor(request, result)) result.onFailure {
                UiHelper.showNotice(this, UserFacingErrors.message(it, "تعذر فتح نموذج الحساب"))
            }
        })
    }

    override fun screenAccessError(user: UserAccount): String? =
        if (user.role == UserRole.SUPER_ADMIN || user.role == UserRole.ADMIN) null
        else "ليس لديك صلاحية الوصول إلى إدارة المستخدمين"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        val user = activeUser ?: return
        model = ViewModelProvider(this)[UsersViewModel::class.java]
        model.openView(user)

        setContentView(ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { AlTamamTheme { UsersScreen() } }
        })
        renderUsers()
    }

    private fun renderUsers() {
        val request = model.beginLoad() ?: return
        runAuthorizedTask(task = { repo.listUsers() to repo.listActiveEmployees().associateBy { it.id } }, onResult = { result ->
            if (model.finishLoad(request, result)) result.onFailure {
                UiHelper.showNotice(this, UserFacingErrors.message(it, "تعذر تحميل المستخدمين")); finish()
            }
        })
    }

    @Composable
    private fun UsersScreen() {
        val state by model.state.collectAsState()
        val users = state.users
        val activeEmps = state.activeEmps
        val loading = state.loading || state.busy || state.deletion != null || state.editor != null
        TamamScreen("إدارة المستخدمين", "الحسابات والأدوار والصلاحيات") {
            Button(onClick = { showAddUserDialog() }, enabled = !loading, modifier = Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("إضافة حساب جديد (إدارة / مشرف)") }
            if (state.loading || state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (!state.loading) TamamSectionHeader("الحسابات: ${users.size}", iconRes = R.drawable.ic_tamam_people)
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(users, key = { it.id }) { u ->
                    TamamCard {
                        Text(u.fullName, style = MaterialTheme.typography.titleMedium)
                        Text("اسم المستخدم: ${u.username}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("الدور: ${u.role.arabicLabel}", style = MaterialTheme.typography.bodyMedium)
                        val ext = LocalAlTamamColors.current
                        TamamStatusPill(
                            text = "الحالة: ${if (u.isActive) "نشط" else "معطّل"}",
                            containerColor = if (u.isActive) ext.successContainer else ext.dangerContainer,
                            contentColor = if (u.isActive) ext.success else ext.danger
                        )
                        u.linkedEmployeeId?.let { Text("مرتبط بالموظف: ${activeEmps[it]?.fullName ?: "غير نشط / مُزال"}") }
                        if (u.role == UserRole.ADMIN && u.linkedEmployeeId == null) Text("يجب ربط حساب الإدارة بفرد لتطبيق منع الدخول أثناء الإجازة", color = MaterialTheme.colorScheme.error)
                        val canManage = model.canManage(u)
                        if (canManage) {
                            HorizontalDivider()
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { showEditUserDialog(u) }, enabled = !loading, modifier = Modifier.weight(1f)) { Text("تعديل") }
                                OutlinedButton(onClick = { toggleUser(u) }, enabled = !loading, modifier = Modifier.weight(1f)) { Text(if (u.isActive) "تعطيل" else "تفعيل") }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = { showResetPasswordDialog(u) }, enabled = !loading, modifier = Modifier.weight(1f)) { Text("كلمة المرور") }
                                TextButton(onClick = { confirmDeleteUser(u) }, enabled = !loading, modifier = Modifier.weight(1f)) { Text("حذف", color = MaterialTheme.colorScheme.error) }
                            }
                        } else if (u.isProtectedRoot) Text("حساب محمي من الحذف داخل التطبيق", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        state.editor?.let { request -> key(request) { UserEditor(request) } }
        MessageDialogs()
    }

    private fun toggleUser(u: UserAccount) {
        val token = model.beginToggle(u, ownerNow()) ?: return
        runAuthorizedTask(task = { repo.setUserActive(u.id, !u.isActive, u) }, onResult = { result ->
            if (!model.finishMutation(token, result.isSuccess)) return@runAuthorizedTask
            result.onSuccess { renderUsers(); UiHelper.showNotice(this, "تم تحديث حالة الحساب", playSound = true) }
                .onFailure { UiHelper.showNotice(this, UserFacingErrors.message(it, "تعذرت العملية")) }
        })
    }

    private fun showEditUserDialog(target: UserAccount) = openEditor(target)
    private fun showAddUserDialog() = openEditor(null)
    private fun showResetPasswordDialog(target: UserAccount) = openEditor(target, reset = true)

    @Composable
    private fun UserEditor(request: UserEditor) {
        val state by model.state.collectAsState()
        val loading = state.busy
        val target = request.target
        val people = request.people
        var role by remember { mutableStateOf(target?.role ?: UserRole.SUPERVISOR) }
        var linkedEmp by remember { mutableStateOf(people.firstOrNull { it.id == target?.linkedEmployeeId } ?: people.firstOrNull().takeIf { target == null }) }
        var username by remember { mutableStateOf(target?.username.orEmpty()) }
        var fullName by remember { mutableStateOf(target?.fullName ?: linkedEmp?.fullName.orEmpty()) }
        var autoName by remember { mutableStateOf(linkedEmp?.fullName.takeIf { target == null }) }
        var password by remember { mutableStateOf("") }
        var confirm by remember { mutableStateOf("") }
        var error by remember { mutableStateOf("") }
        fun close() { password = ""; confirm = ""; model.closeEditor(request) }
        val needsPassword = request.reset || target == null
        val needsEmployee = !request.reset && role != UserRole.SUPER_ADMIN
        val title = when { request.reset -> "تعيين كلمة مرور جديدة لـ ${target?.username}"; target == null -> "إضافة مستخدم جديد"; else -> "تعديل حساب: ${target.username}" }
        AlertDialog(onDismissRequest = { if (!loading) close() },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, dismissOnBackPress = !loading, dismissOnClickOutside = !loading),
            title = { Text(title) }, text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (!request.reset) TamamSectionHeader("بيانات الحساب", iconRes = R.drawable.ic_tamam_person)
                    if (target == null) {
                        OutlinedTextField(username, { username = it }, label = { Text("اسم المستخدم (إنجليزي، 3 أحرف على الأقل)") }, singleLine = true, enabled = !loading, modifier = Modifier.fillMaxWidth())
                        TamamSelect("نوع الحساب", listOf(UserRole.SUPERVISOR, UserRole.ADMIN), role, { it.arabicLabel }, enabled = !loading) { role = it }
                    }
                    if (needsEmployee) {
                        TamamSelect<Employee?>("الفرد المرتبط بالحساب", people, linkedEmp, { it?.let { e -> "${e.employeeCode} | ${e.rank} ${e.fullName}" } ?: "اختر فردا" }, enabled = !loading) { person ->
                            linkedEmp = person
                            if (target == null && (fullName.isBlank() || fullName == autoName)) { fullName = person?.fullName.orEmpty(); autoName = person?.fullName }
                        }
                        if (people.isEmpty()) Text("لا يمكن ربط الحساب دون فرد نشط", color = MaterialTheme.colorScheme.error)
                    }
                    if (!request.reset) OutlinedTextField(fullName, { fullName = it }, label = { Text("الاسم الكامل") }, singleLine = true, enabled = !loading, modifier = Modifier.fillMaxWidth())
                    if (needsPassword) {
                        TamamSectionHeader("أمان الحساب", iconRes = R.drawable.ic_tamam_lock)
                        OutlinedTextField(password, { password = it }, label = { Text("كلمة المرور (6 خانات + حرف إنجليزي)") }, singleLine = true, enabled = !loading, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(confirm, { confirm = it }, label = { Text("تأكيد كلمة المرور") }, singleLine = true, enabled = !loading, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
                    }
                    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }, confirmButton = { Button(enabled = !loading && (!needsEmployee || linkedEmp != null), onClick = {
                if (!ownerValid(request.owner)) { close(); return@Button }
                val chosen = if (needsEmployee) linkedEmp else null
                val name = fullName; val login = username; val selectedRole = role; val pass = password; val confirmation = confirm
                val token = model.beginSave(request, selectedRole, ownerNow()) ?: return@Button
                error = ""
                runAuthorizedTask(task = {
                    val current = repo.requireActiveSession()
                    if ((current.sessionOwnerId to current.authVersion) != request.owner) throw DomainException("تغيرت جلسة المستخدم")
                    when {
                        request.reset && target != null -> { repo.resetUserPassword(target.id, pass, confirmation, target); Unit }
                        target == null -> { repo.createUser(username = login, role = selectedRole, fullNameInput = name, linkedEmployeeId = chosen?.id, password = pass, confirmPassword = confirmation); Unit }
                        else -> { repo.updateUser(target.id, name, chosen?.id, target); Unit }
                    }
                }, onResult = { result ->
                    if (!model.finishMutation(token, result.isSuccess)) return@runAuthorizedTask
                    result.onSuccess { close(); renderUsers(); UiHelper.showNotice(this, "تم حفظ الحساب بنجاح", playSound = true) }
                        .onFailure { error = UserFacingErrors.message(it, "تعذر حفظ الحساب") }
                })
            }) { Text("حفظ") } }, dismissButton = { TextButton(onClick = { close() }, enabled = !loading) { Text("إلغاء") } })
    }

    private fun confirmDeleteUser(target: UserAccount) {
        val request = model.beginDeleteConfirmation(target, ownerNow()) ?: return
        showMessage("تأكيد حذف المستخدم", "هل تريد حذف حساب (${target.username} - ${target.fullName})؟", positive = "حذف", negative = "إلغاء",
            onCancel = { model.cancelDeletion(request) }) {
            val token = model.beginDelete(request, ownerNow()) ?: run { model.cancelDeletion(request); return@showMessage }
            runAuthorizedTask(task = { repo.deleteUser(target.id, target) }, onResult = { result ->
                if (!model.finishMutation(token, result.isSuccess)) return@runAuthorizedTask
                result.onSuccess { renderUsers(); UiHelper.showNotice(this, "تم حذف الحساب") }
                    .onFailure { UiHelper.showNotice(this, UserFacingErrors.message(it, "تعذر حذف الحساب")) }
            })
        }
    }

    override fun onDestroy() {
        if (::model.isInitialized) model.clearView()
        super.onDestroy()
    }
}
