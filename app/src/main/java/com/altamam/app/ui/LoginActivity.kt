package com.altamam.app.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.altamam.app.AlTamamApp
import com.altamam.app.util.FieldDiagnostics
import androidx.activity.result.contract.ActivityResultContracts
import com.altamam.app.R
import androidx.activity.OnBackPressedCallback
import com.altamam.app.ui.state.LoginUiState
import com.altamam.app.ui.compose.*

class LoginActivity : AppCompatActivity() {
    private val fieldLogExport = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null && FieldDiagnostics.enabled(this)) FieldDiagnostics.export(this, uri)
    }
    private val coordinator get() = AlTamamApp.instance.loginCoordinator
    private var resumed by mutableStateOf(false)
    private var username by mutableStateOf("")
    // Deliberately not rememberSaveable: credentials never enter saved instance state.
    private var password by mutableStateOf("")
    private var setup by mutableStateOf(false)
    private var passwordRevealed by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        coordinator.refresh()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!coordinator.state.value.busy && !coordinator.state.value.authenticated) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
        setContentView(ComposeView(this).apply {
            isSaveEnabled = false
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { AlTamamTheme { LoginScreen() } }
        })
    }

    override fun onResume() {
        super.onResume()
        // A result completed while backgrounded must be revalidated before navigation.
        if (coordinator.state.value.authenticated) coordinator.refresh()
        resumed = true
    }

    override fun onPause() {
        resumed = false
        passwordRevealed = false
        super.onPause()
    }

    private fun enterMain(freshLogin: Boolean) {
        password = ""
        if (freshLogin) AlTamamApp.instance.tabStateStore.clear()
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    private fun login() {
        if (coordinator.login(username, password)) password = ""
    }

    @Composable
    private fun LoginScreen() {
        val ui by coordinator.state.collectAsState()
        val busy = ui.busy
        val pending = ui.pending
        val legacy = ui.legacy
        val error = ui.error.ifEmpty { if (setup) "" else ui.setupError }
        LaunchedEffect(ui, resumed) {
            if (resumed && !isFinishing && !isDestroyed) {
                if (coordinator.consumeSetupCompleted()) {
                    setup = false; username = "superadmin"; password = ""
                }
                coordinator.consumeAuthentication()?.let { enterMain(it) }
            }
        }
        val focusManager = LocalFocusManager.current
        val ext = LocalAlTamamColors.current
        Box(
            Modifier.fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .systemBarsPadding()
                .imePadding(),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                Modifier.widthIn(max = 480.dp).fillMaxWidth().fillMaxHeight()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = TamamDesignTokens.pageHorizontal, vertical = TamamDesignTokens.pageVertical),
                verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.pageGap, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Surface(
                    color = ext.headerBg,
                    shape = MaterialTheme.shapes.extraLarge,
                    shadowElevation = 2.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = TamamDesignTokens.cardPadding, vertical = 22.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(TamamDesignTokens.headingGap)
                    ) {
                        TamamIconBadge(
                            iconRes = R.drawable.ic_tamam_shield,
                            tint = ext.headerContent,
                            containerColor = ext.headerContent.copy(alpha = 0.14f),
                            underlay = ext.headerBg
                        )
                        Spacer(Modifier.height(4.dp))
                        Text("التمام", style = MaterialTheme.typography.headlineLarge, color = ext.headerContent,
                            textAlign = TextAlign.Center)
                        Text("إدارة القوة والتمام اليومي", style = MaterialTheme.typography.titleSmall,
                            color = ext.headerSubtle, textAlign = TextAlign.Center)
                        Text("نسخة اختبار محلية • باللغة العربية", color = ext.headerContent,
                            style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                    }
                }
                TamamCard {
                    TamamHeading("تسجيل الدخول", "أدخل بيانات حسابك للمتابعة")
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("اسم المستخدم") },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_tamam_person), contentDescription = null, modifier = Modifier.size(18.dp)) },
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next),
                        keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Next) })
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("كلمة المرور") },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_tamam_lock), contentDescription = null, modifier = Modifier.size(18.dp)) },
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        singleLine = true,
                        visualTransformation = if (passwordRevealed) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = {
                            if (!busy && !setup) { passwordRevealed = false; focusManager.clearFocus(); login() }
                        }),
                        trailingIcon = { TextButton(onClick = { passwordRevealed = !passwordRevealed }, enabled = !busy) { Text(if (passwordRevealed) "إخفاء" else "إظهار") } }
                    )
                    if (error.isNotEmpty()) {
                        TamamBanner(title = "تعذر تسجيل الدخول", message = error, tone = TamamBannerTone.DANGER)
                    }
                    Button(
                        onClick = { passwordRevealed = false; login() },
                        enabled = !busy,
                        shape = MaterialTheme.shapes.large,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                    ) {
                        Text(if (busy) "جار التحقق..." else "دخول", style = MaterialTheme.typography.labelLarge)
                    }
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (pending) {
                        OutlinedButton(
                            onClick = { setup = true },
                            enabled = !busy,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("تهيئة حساب الاختبار المحلي") }
                    }
                }
                if (FieldDiagnostics.enabled(this@LoginActivity)) {
                    TamamCard {
                        TamamSectionHeader("النسخة الميدانية التجريبية", iconRes = R.drawable.ic_tamam_shield)
                        Text("سجل تشخيص التشغيل الفعلي دون كلمات المرور أو بيانات الأفراد.")
                        OutlinedButton(onClick = { fieldLogExport.launch("Al-Tamam-field-log.txt") },
                            enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("تصدير سجل التشغيل") }
                    }
                }
                TamamCard {
                    TamamSectionHeader("التشغيل المحلي", iconRes = R.drawable.ic_tamam_lock)
                    Text(
                        when {
                            pending -> "نسخة Debug للاختبار المحلي فقط: أنشئ كلمة مرور لحساب superadmin. ليس حساب الإدارة العامة الإنتاجي، ولا ترسل بيانات إلى Supabase."
                            legacy -> "تم الحفاظ على حسابات النسخة السابقة. غيّر كلمات مرور الحسابات التجريبية القديمة بعد الدخول."
                            else -> "الاختبار محلي باستخدام SQLite. استخدم بيانات حسابك على هذا الجهاز؛ لا توجد كلمات مرور افتراضية في النسخ الجديدة."
                        },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
        if (setup) RootSetupDialog(ui)
    }

    @Composable
    private fun RootSetupDialog(ui: LoginUiState) {
        val busy = ui.busy
        var first by remember { mutableStateOf("") }
        var confirmation by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { if (!busy) setup = false },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            shape = MaterialTheme.shapes.large,
            title = { Text("تهيئة الحساب المحلي الأساسي", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(Modifier.heightIn(max = TamamDesignTokens.dialogTextMaxHeight).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("superadmin — تهيئة محلية في Debug فقط، وليست إنشاء لحساب Supabase الإنتاجي.", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        first, { first = it }, enabled = !busy,
                        label = { Text("كلمة المرور (6 خانات وحرف إنجليزي)") },
                        shape = MaterialTheme.shapes.small, singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next)
                    )
                    OutlinedTextField(
                        confirmation, { confirmation = it }, enabled = !busy,
                        label = { Text("تأكيد كلمة المرور") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.small, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                    )
                    if (ui.setupError.isNotEmpty()) Text(ui.setupError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                Button(enabled = !busy, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight), onClick = {
                    val secret = first; val repeated = confirmation
                    if (coordinator.completeSetup(secret, repeated)) { first = ""; confirmation = "" }
                }) { Text(if (busy) "جار الإعداد..." else "إعداد الحساب") }
            },
            dismissButton = { TextButton(enabled = !busy, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight), onClick = { setup = false }) { Text("إلغاء") } }
        )
    }

    override fun onDestroy() {
        password = ""
        super.onDestroy()
    }
}
