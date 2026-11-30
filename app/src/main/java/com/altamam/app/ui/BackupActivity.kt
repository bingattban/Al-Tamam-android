package com.altamam.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import com.altamam.app.ui.compose.*
import com.altamam.app.ui.state.*
import androidx.lifecycle.ViewModelProvider

import com.altamam.app.R
import com.altamam.app.AlTamamApp
import com.altamam.app.model.DomainException
import com.altamam.app.model.UserFacingErrors
import android.os.Bundle
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.activity.result.contract.ActivityResultContracts
import com.altamam.app.model.UserRole
import com.altamam.app.model.UserAccount
import com.altamam.app.util.DateUtils
import com.altamam.app.util.UiHelper
import com.altamam.app.util.LifecycleTaskQueue
import com.altamam.app.util.GuardedFileTransfer
import java.io.ByteArrayInputStream

/**
 * Section 16: AES-256-GCM Encrypted Backup, Integrity Verification & Role-Restricted Restore.
 */
class BackupActivity : BaseAuthActivity() {

    private lateinit var model: BackupViewModel
    private val fileTasks = LifecycleTaskQueue()
    @Volatile private var fileScreenClosed = false
    // Activity-result handles remain in the Activity, never in saved state.
    private var createPicker: BackupRequest? = null
    private var openPicker: BackupRequest? = null

    override fun screenAccessError(user: UserAccount): String? =
        if (user.role != UserRole.SUPER_ADMIN && user.role != UserRole.ADMIN) "الفحص والاستعادة محصوران بالإدارة العامة والإدارة" else null

    private fun captureOwner(): Pair<String, Long> {
        val user = repo.requireActiveSession()
        screenAccessError(user)?.let { throw DomainException(it) }
        return user.sessionOwnerId to user.authVersion
    }
    private fun ownerNow(): Pair<String, Long>? =
        if (verifySessionOrRedirect()) activeUser?.let { it.sessionOwnerId to it.authVersion } else null
    private fun requireOwner(owner: Pair<String, Long>) {
        if (captureOwner() != owner) throw DomainException("تغيرت الجلسة؛ أعد فتح النسخ الاحتياطي")
    }
    private fun requireFileAccess(owner: Pair<String, Long>) {
        if (fileScreenClosed) throw DomainException("أغلقت شاشة النسخ الاحتياطي")
        requireOwner(owner)
    }
    private fun <T> ownedResult(owner: Pair<String, Long>, block: () -> T): Result<T> =
        runCatching { AlTamamApp.instance.sessionManager.withOwner(owner, block) }
    private fun alive(): Boolean = !isFinishing && !isDestroyed
    private fun finishWork(request: BackupRequest): Boolean = alive() && model.finish(request, ownerNow())

    private val createBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val request = createPicker ?: return@registerForActivityResult
        createPicker = null
        if (uri == null) { model.cancel(request); return@registerForActivityResult }
        val work = model.takeWork(request, ownerNow()) ?: return@registerForActivityResult
        val owner = request.owner
        val safetyIndex = request.index
        fileTasks.submit {
            val result = ownedResult(owner) {
                requireOwner(owner)
                val bytes = when (request.action) {
                    BackupAction.SAFETY_EXPORT -> repo.readPreRestoreSafetyBackup(safetyIndex)
                    BackupAction.DAILY_EXPORT -> repo.readDailyBackup(safetyIndex)
                    BackupAction.CREATE -> repo.createEncryptedBackup(work.pass)
                    else -> throw DomainException("طلب تصدير غير صالح")
                }
                try {
                    requireFileAccess(owner)
                    val stream = contentResolver.openOutputStream(uri, "wt")
                        ?: throw DomainException("تعذر فتح الملف المختار للحفظ")
                    stream.use { out -> ByteArrayInputStream(bytes).use { GuardedFileTransfer.copy(it, out) { requireFileAccess(owner) } } }
                } finally { bytes.fill(0) }
            }
            runOnUiThread {
                if (finishWork(request)) UiHelper.showNotice(this, result.fold(
                    { "تم حفظ النسخة المشفرة بعد إتمام الكتابة" }, { UserFacingErrors.message(it, "فشلت عملية النسخ") }), playSound = result.isSuccess)
            }
        }
    }

    private val openBackupLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val request = openPicker ?: return@registerForActivityResult
        openPicker = null
        if (uri == null) { model.cancel(request); return@registerForActivityResult }
        val work = model.takeWork(request, ownerNow()) ?: return@registerForActivityResult
        val owner = request.owner
        fileTasks.submit {
            val result = ownedResult(owner) {
                requireOwner(owner)
                requireFileAccess(owner)
                val bytes = contentResolver.openInputStream(uri)?.use { input ->
                    GuardedFileTransfer.readBounded(input, 64 * 1024 * 1024,
                        limitError = { DomainException("ملف النسخة أكبر من الحجم المسموح") }) { requireFileAccess(owner) }
                } ?: throw DomainException("تعذر قراءة الملف المختار")
                try {
                    requireFileAccess(owner)
                    bytes to repo.verifyBackup(bytes, work.pass)
                } catch (failure: Throwable) {
                    bytes.fill(0)
                    throw failure
                }
            }
            runOnUiThread {
                result.fold({ (bytes, summary) ->
                    var retained = false
                    try {
                        if (!alive()) return@runOnUiThread
                        if (request.action == BackupAction.RESTORE) retained = model.previewRestore(work, bytes, summary, ownerNow())
                        else if (finishWork(request)) showMessage("نتيجة فحص النسخة الاحتياطية", summary, positive = "إغلاق")
                    } finally { if (!retained) bytes.fill(0) }
                }, { error ->
                    if (finishWork(request)) showMessage("تعذر فحص النسخة", UserFacingErrors.message(error, "كلمة مرور غير صحيحة أو ملف تالف"), positive = "إغلاق")
                })
            }
        }
    }

    private fun passTitle(action: BackupAction): String = when (action) {
        BackupAction.CREATE -> "كلمة مرور تشفير النسخة الجديدة"
        BackupAction.DAILY_CONFIGURE -> "عبارة مرور النسخ اليومية الجديدة"
        BackupAction.VERIFY -> "كلمة مرور النسخة للفحص"
        else -> "كلمة مرور النسخة للاستعادة"
    }

    @Composable
    private fun BackupDialogs() {
        val state by model.state.collectAsState()
        val request = state.request ?: return
        when (state.phase) {
            BackupPhase.PASSPHRASE -> key(request) { PassphraseDialog(request) }
            BackupPhase.CONFIRM_RESTORE -> key(request) { RestoreDialog(request, state) }
            else -> Unit
        }
    }

    @Composable
    private fun PassphraseDialog(request: BackupRequest) {
        var pass by remember { mutableStateOf("") }
        var error by remember { mutableStateOf<String?>(null) }
        val title = passTitle(request.action)
        val minimum = request.action.minimumPassLength()
        fun close() { pass = ""; model.cancel(request) }
        AlertDialog(onDismissRequest = { close() }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            shape = MaterialTheme.shapes.large,
            title = { Text(title) },
            text = { Column(Modifier.heightIn(max = TamamDesignTokens.dialogTextMaxHeight).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.sectionGap)) {
                OutlinedTextField(pass, { pass = it; error = null }, label = { Text(if (minimum == 12) "عبارة مرور من 12 خانة على الأقل" else "كلمة مرور النسخة") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            } },
            confirmButton = { TextButton(onClick = {
                if (pass.length < minimum) error = if (minimum == 1) "أدخل كلمة مرور النسخة" else "كلمة المرور يجب ألا تقل عن $minimum خانات"
                else if (runCatching { requireOwner(request.owner) }.isFailure) { close(); UiHelper.showNotice(this, "تغيرت الجلسة؛ أعد فتح النسخ الاحتياطي") }
                else if (model.acceptPass(request, pass, ownerNow())) { pass = ""; continueRequest(request) }
            }) { Text("متابعة") } }, dismissButton = { TextButton(onClick = { close() }) { Text("إلغاء") } })
    }

    @Composable
    private fun RestoreDialog(request: BackupRequest, state: BackupUiState) {
        var phrase by remember { mutableStateOf("") }
        var password by remember { mutableStateOf("") }
        var safetyPass by remember { mutableStateOf("") }
        val needsSeparatePass = state.needsSeparatePass
        val canExportFullBackup = state.canExportFullBackup
        var error by remember { mutableStateOf<String?>(null) }
        fun close() { phrase = ""; password = ""; model.cancel(request); safetyPass = "" }
        AlertDialog(onDismissRequest = { close() }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text("تأكيد نهائي للاستعادة") },
            text = { Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(state.summary)
                Text("تحذير: يستبدل الإجراء البيانات الحالية ويُخرجك من التطبيق. ${if (canExportFullBackup) "قد يستبدل الحسابات أيضا." else "تبقى الحسابات الحالية وصلاحياتها محفوظة."} سيحفظ التطبيق نسخة أمان مشفرة بأحدث حالة قبل الاستبدال باستخدام كلمة مرور النسخة المختارة إن كانت 6 خانات أو أكثر، وإلا استخدم عبارة جديدة؛ ${if (canExportFullBackup) "يمكنك تصديرها لاحقا؛ احتفظ بنسخة خارجية مستقلة." else "يمكن للإدارة العامة تصديرها لاحقا."} يحتفظ التطبيق بآخر ثلاث نسخ أمان فقط. يفضل اختيار عبارة مرور طويلة وفريدة.", color = MaterialTheme.colorScheme.error)
                OutlinedTextField(phrase, { phrase = it; error = null }, label = { Text("اكتب: استعادة") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(password, { password = it; error = null }, label = { Text("كلمة مرور حسابك الحالي") }, singleLine = true, modifier = Modifier.fillMaxWidth(), visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                if (needsSeparatePass) OutlinedTextField(safetyPass, { safetyPass = it; error = null }, label = { Text("عبارة نسخة الأمان الجديدة (6 خانات على الأقل)") }, singleLine = true, modifier = Modifier.fillMaxWidth(), visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            } },
            confirmButton = { TextButton(onClick = {
                when {
                    phrase.trim() != "استعادة" -> error = "اكتب كلمة استعادة للتأكيد"
                    password.isBlank() -> error = "أدخل كلمة مرور حسابك"
                    needsSeparatePass && safetyPass.length < 6 -> error = "أدخل عبارة أمان من 6 خانات على الأقل"
                    runCatching { requireOwner(request.owner) }.isFailure -> { close(); UiHelper.showNotice(this, "تغيرت الجلسة؛ أعد فتح النسخ الاحتياطي") }
                    else -> {
                        val work = model.beginRestore(request, ownerNow(), phrase, password.isNotBlank(), safetyPass)
                        if (work != null) { val ownerPassword = password; close(); executeRestore(work, ownerPassword) }
                    }
                }
            }) { Text("استبدال البيانات", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { close() }) { Text("إلغاء") } })
    }

    private fun executeRestore(work: RestoreWork, ownerPassword: String) {
        val owner = work.request.owner
        val bytes = work.bytes
        val backupPass = work.backupPass
        val safetyPass = work.safetyPass
        fileTasks.submit {
            val result = try {
                ownedResult(owner) {
                    requireOwner(owner)
                    if (safetyPass == backupPass) repo.restoreEncryptedBackup(bytes, backupPass, ownerPassword)
                    else repo.restoreEncryptedBackup(bytes, backupPass, ownerPassword, safetyPass)
                }
            } finally { bytes.fill(0) }
            runOnUiThread {
                if (!alive() || !model.finishRestore(work.request)) return@runOnUiThread
                if (result.isSuccess) {
                    UiHelper.showNotice(this, "تمت الاستعادة والتحقق من العلاقات مع حفظ سجل العمليات ونسخة الأمان؛ يجب تسجيل الدخول مجددا")
                    redirectAfterPasswordChange()
                } else if (ownerNow() == owner) UiHelper.showNotice(this, UserFacingErrors.message(result.exceptionOrNull()!!, "فشلت الاستعادة؛ لم تعتمد التغييرات"))
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        val user = activeUser ?: return
        model = ViewModelProvider(this)[BackupViewModel::class.java]
        model.openView(user)

        setContentView(ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { AlTamamTheme { BackupScreen(); MessageDialogs(); BackupDialogs() } }
        })
    }

    @Composable
    private fun BackupScreen() {
        val state by model.state.collectAsState()
        val canExportFullBackup = state.canExportFullBackup
        val operationBusy = state.operationBusy
        val restoring = state.restoring
        TamamScreen("النسخ الاحتياطي والاستعادة", "حماية البيانات المحلية") {
            if (operationBusy || restoring) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(if (restoring) "جار استعادة البيانات..." else "جار تنفيذ العملية...", style = MaterialTheme.typography.bodySmall)
            }
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (canExportFullBackup) item { TamamCard {
                    TamamSectionHeader("نسخة مشفرة", iconRes = R.drawable.ic_tamam_lock)
                    Text("AES-256-GCM (PBKDF2). تشمل الأفراد والسجلات وبصمات كلمات مرور الحسابات المحمية. احتفظ بكلمة النسخة في مكان آمن؛ لا ترسل النسخ إلى Supabase.")
                    Button(onClick = { startBackupAction("create") }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("إنشاء نسخة احتياطية مشفرة") }
                } }
                if (canExportFullBackup) item { TamamCard {
                    TamamSectionHeader("النسخ الاحتياطي اليومي", iconRes = R.drawable.ic_tamam_calendar)
                    Text("فعّل النسخ مرة واحدة بعبارة مرور خاصة لا تقل عن 12 خانة. تحفظ العبارة مشفرة بمفتاح الجهاز. احتفظ بها خارج الهاتف. يحفظ التطبيق آخر 7 نسخ يومية مستقلة عن نسخ الأمان الثلاث. عند تغيير العبارة تبقى النسخ القديمة مشفرة بعبارتها السابقة.")
                    OutlinedButton(onClick = { configureDailyBackup() }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("تهيئة أو تغيير عبارة النسخ اليومي") }
                    OutlinedButton(onClick = { dailyStatus() }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("حالة النسخ اليومي") }
                } }
                if (canExportFullBackup) item { TamamCard {
                    TamamSectionHeader("تصدير النسخ اليومية (حتى 7 نسخ)", iconRes = R.drawable.ic_tamam_export)
                    Text("ترتيب النسخ من الأحدث إلى الأقدم؛ تحقق من توفر النسخة المطلوبة.", style = MaterialTheme.typography.bodySmall)
                    for (index in 0..6) {
                        OutlinedButton(onClick = { exportDailyBackup(index) }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("تصدير النسخة اليومية ${index + 1} (الأحدث أولا)") }
                    }
                } }
                item { TamamCard {
                    TamamSectionHeader("فحص السلامة", iconRes = R.drawable.ic_tamam_shield)
                    Text("تحقق من محتويات النسخة قبل الاستعادة.")
                    OutlinedButton(onClick = { startBackupAction("verify") }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("التحقق من سلامة نسخة احتياطية") }
                } }
                item { TamamCard {
                    TamamSectionHeader("استعادة البيانات", iconRes = R.drawable.ic_tamam_history)
                    TamamBanner("تنبيه قبل الاستعادة", "تستبدل الاستعادة البيانات المحلية بعد الفحص وإعادة التحقق من الهوية والتأكيد الصريح. ${if (canExportFullBackup) "" else "لا تستبدل الحسابات؛ تصدير نسخ الأمان محصور بالإدارة العامة."}", tone = TamamBannerTone.WARNING)
                    OutlinedButton(onClick = { startBackupAction("restore") }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("استعادة نسخة احتياطية", color = MaterialTheme.colorScheme.error) }
                } }
                if (canExportFullBackup) item { TamamCard {
                    TamamSectionHeader("نسخ الأمان الاحترازية (حتى 3 نسخ)", iconRes = R.drawable.ic_tamam_shield)
                    for (index in 0..2) {
                        OutlinedButton(onClick = { exportSafetyBackup(index) }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("تصدير نسخة الأمان ${index + 1} (الأحدث أولا)") }
                    }
                } }
            }
        }
    }

    private fun configureDailyBackup() { start(BackupAction.DAILY_CONFIGURE) }
    private fun dailyStatus() { start(BackupAction.DAILY_STATUS) }
    private fun exportDailyBackup(index: Int) { start(BackupAction.DAILY_EXPORT, index) }
    private fun exportSafetyBackup(index: Int) { start(BackupAction.SAFETY_EXPORT, index) }
    private fun startBackupAction(action: String) { start(when (action) {
        "create" -> BackupAction.CREATE; "verify" -> BackupAction.VERIFY; else -> BackupAction.RESTORE
    }) }

    private fun start(action: BackupAction, index: Int = 0) {
        val request = model.begin(action, ownerNow(), index) ?: return
        when (action) {
            BackupAction.DAILY_STATUS -> {
                val owner = request.owner
                fileTasks.submit {
                    val result = ownedResult(owner) { requireOwner(owner); repo.dailyBackupStatus() }
                    runOnUiThread {
                        if (finishWork(request)) showMessage("حالة النسخ اليومية", result.getOrElse { UserFacingErrors.message(it, "تعذر قراءة الحالة") }, positive = "إغلاق")
                    }
                }
            }
            BackupAction.DAILY_EXPORT, BackupAction.SAFETY_EXPORT -> continueRequest(request)
            else -> Unit
        }
    }

    private fun continueRequest(request: BackupRequest) {
        if (request.action == BackupAction.DAILY_CONFIGURE) {
            val work = model.takeWork(request, ownerNow()) ?: return
            val owner = request.owner
            fileTasks.submit {
                val result = ownedResult(owner) { requireOwner(owner); repo.configureDailyBackup(work.pass) }
                runOnUiThread {
                    if (finishWork(request)) UiHelper.showNotice(this, result.fold(
                        { "تمت تهيئة النسخ اليومية؛ راجع حالة النسخ للتحقق من اكتمالها" }, { UserFacingErrors.message(it, "تعذر تهيئة النسخ اليومي") }))
                }
            }
            return
        }
        try {
            when (request.action) {
                BackupAction.CREATE, BackupAction.DAILY_EXPORT, BackupAction.SAFETY_EXPORT -> {
                    createPicker = request
                    val filename = when (request.action) {
                        BackupAction.DAILY_EXPORT -> "AlTamam_Daily_${request.index + 1}_Export_${DateUtils.todayStr()}.altamam"
                        BackupAction.SAFETY_EXPORT -> "AlTamam_PreRestore_${request.index + 1}_${DateUtils.todayStr()}.altamam"
                        else -> "AlTamam_Backup_${DateUtils.todayStr()}.altamam"
                    }
                    createBackupLauncher.launch(filename)
                }
                BackupAction.VERIFY, BackupAction.RESTORE -> { openPicker = request; openBackupLauncher.launch(arrayOf("*/*")) }
                else -> Unit
            }
        } catch (e: Exception) {
            createPicker = null; openPicker = null; model.cancel(request)
            UiHelper.showNotice(this, UserFacingErrors.message(e, "تعذر فتح منتقي الملفات"))
        }
    }

    override fun onDestroy() {
        fileScreenClosed = true
        fileTasks.close()
        createPicker = null; openPicker = null
        if (::model.isInitialized) model.clearView()
        super.onDestroy()
    }
}
