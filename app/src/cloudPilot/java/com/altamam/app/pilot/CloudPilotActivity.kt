package com.altamam.app.pilot

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.AdapterView
import android.widget.Spinner
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.altamam.app.R
import com.altamam.app.security.CloudAuthAdapter
import com.altamam.app.security.CloudAuthTransport
import com.altamam.app.security.CloudProvisioningPolicy
import com.altamam.app.security.CloudServerConfig
import com.altamam.app.security.CloudSessionPreflight
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

/** Manual synthetic-account acceptance only. No local repository or production entry point. */
class CloudPilotActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private var adapter: CloudAuthAdapter? = null
    private var expectedRole: CloudSessionPreflight.MembershipRole? = null
    private var generation = 0
    private var busy = false
    private var foreground = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var observedNetwork: Network? = null
    private var networkReady = false
    private val sessionHandler = Handler(android.os.Looper.getMainLooper())
    private val sessionExpiryCheck = Runnable { scheduleSessionExpiry() }
    private lateinit var keyInput: EditText
    private var embeddedKey = false
    private lateinit var username: EditText
    private lateinit var password: EditText
    private lateinit var roleChoice: Spinner
    private lateinit var status: TextView
    private lateinit var checklist: TextView
    private lateinit var rosterRows: TextView
    private var editBoard: CloudAuthAdapter.Result.DailyBoardObserved? = null
    private lateinit var editEmployee: Spinner
    private lateinit var editStatus: Spinner
    private lateinit var editPreview: TextView
    private lateinit var editSave: Button
    private enum class Step(val label: String) {
        LOGIN("الدخول والعضوية"), REFRESH("تجديد الجلسة"), REVALIDATE("إعادة التحقق بعد التجديد"),
        SCOPE("القراءة وعزل المؤسسات بعد التجديد"), ROSTER("قائمة الأفراد من السيرفر"), DAILY("التمام والحالات اليومية"), LOGOUT("الخروج المقبول من السيرفر")
    }
    private val passed = mutableSetOf<Step>()
    private var checklistRole: CloudSessionPreflight.MembershipRole? = null
    private var dailyAcceptedDay: java.time.LocalDate? = null

    private fun resetChecklist(role: CloudSessionPreflight.MembershipRole? = null) {
        passed.clear()
        dailyAcceptedDay = null
        if (::rosterRows.isInitialized) rosterRows.text = ""
        clearEditReview()
        checklistRole = role
        renderChecklist()
    }

    private fun markStep(step: Step) {
        when (step) {
            Step.LOGIN -> { passed.clear(); passed.add(step) }
            Step.REFRESH -> if (Step.LOGIN in passed) {
                passed.remove(Step.REVALIDATE)
                passed.remove(Step.SCOPE)
                passed.remove(Step.ROSTER)
                passed.remove(Step.DAILY)
                passed.add(step)
            }
            Step.REVALIDATE -> if (Step.REFRESH in passed) {
                passed.remove(Step.SCOPE)
                passed.remove(Step.ROSTER)
                passed.remove(Step.DAILY)
                passed.add(step)
            }
            Step.SCOPE -> if (Step.REVALIDATE in passed) { passed.remove(Step.ROSTER); passed.remove(Step.DAILY); passed.add(step) }
            Step.ROSTER -> if (Step.SCOPE in passed) { passed.remove(Step.DAILY); passed.add(step) }
            Step.DAILY -> if (Step.ROSTER in passed) passed.add(step)
            Step.LOGOUT -> if (Step.LOGIN in passed) passed.add(step)
        }
        if (Step.DAILY !in passed) dailyAcceptedDay = null
        renderChecklist()
    }

    private fun renderChecklist() {
        val role = when (checklistRole) {
            CloudSessionPreflight.MembershipRole.SUPER_ADMIN -> "الإدارة العامة"
            CloudSessionPreflight.MembershipRole.ADMIN -> "الإدارة"
            CloudSessionPreflight.MembershipRole.SUPERVISOR -> "المشرف"
            null -> "لم يبدأ اختبار الدور"
        }
        val items = Step.entries.joinToString("\n") {
            (if (it in passed) "✓ " else "○ ") + it.label
        }
        val result = if (passed.size == Step.entries.size)
            "اكتمل اختبار القراءة والمصادقة لهذا الدور في هذه الشاشة فقط."
        else "لم يكتمل اختبار هذا الدور. لا يعد هذا قبولاً للكتابة أو المزامنة."
        checklist.text = "$role — ${passed.size}/${Step.entries.size}\n$items\n$result"
    }
    private lateinit var login: Button
    private lateinit var refresh: Button
    private lateinit var revalidate: Button
    private lateinit var logout: Button
    private lateinit var cancelRequest: Button
    private lateinit var scope: Button
    private lateinit var roster: Button
    private lateinit var daily: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (packageName != "com.altamam.app.cloudpilot" ||
            checkSelfPermission(Manifest.permission.INTERNET) != PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE) != PackageManager.PERMISSION_GRANTED) {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(24, 24, 24, 24)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            isSaveEnabled = false
        }
        fun label(value: String) = TextView(this).apply {
            text = value
            textSize = 16f
            layout.addView(this)
        }
        fun input(hintText: String, secret: Boolean = false) = EditText(this).apply {
            hint = hintText
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or
                if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            layout.addView(this)
        }
        fun action(caption: String, handler: () -> Unit) = Button(this).apply {
            text = caption
            setOnClickListener { handler() }
            layout.addView(this)
        }
        label("اختبار اتصال التمام - Al-Tamamtest")
        label("للحسابات المصطنعة فقط. لا توجد مزامنة أو كتابة بيانات.")
        label("يتطلب الدخول اتصال إنترنت متحققًا منه. انقطاع الاتصال أو تبدّل الشبكة يتطلب الدخول من جديد.")
        val bundled = getString(R.string.pilot_embedded_publishable_key)
        embeddedKey = bundled != "manual"
        if (embeddedKey && CloudServerConfig.validate(PROJECT_REF, bundled) == null) {
            finish()
            return
        }
        keyInput = input("Publishable Key").apply {
            if (embeddedKey) {
                setText(bundled)
                visibility = View.GONE
            }
        }
        if (embeddedKey) label("إعدادات الاتصال بالمشروع التجريبي مدمجة في النسخة.")
        else label("نسخة اختبار بإعداد مفتاح الاتصال يدويًا.")
        username = input("اسم المستخدم التجريبي")
        label("الدور المتوقع للاختبار (لا يمنح صلاحية)")
        roleChoice = Spinner(this).apply {
            adapter = ArrayAdapter(this@CloudPilotActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("اختر الدور المتوقع", "الإدارة العامة", "الإدارة", "مشرف"))
            isSaveEnabled = false
            layout.addView(this)
        }
        password = input("كلمة المرور", true)
        login = action("تسجيل الدخول والتحقق من العضوية", ::signIn)
        refresh = action("تجديد الجلسة") { operate(Step.REFRESH) { it.refresh() } }
        revalidate = action("إعادة التحقق") { operate(Step.REVALIDATE) { it.revalidate() } }
        scope = action("اختبار نطاق القراءة وعزل المؤسسات") {
            val role = expectedRole
            if (role != null) operate(Step.SCOPE) { it.verifyEmployeeScope(CloudAuthAdapter.EmployeeScopeFixture(
                ORGANIZATION_ID, ALLOWED_EMPLOYEE_ID, RESTRICTED_EMPLOYEE_ID,
                FOREIGN_ORGANIZATION_ID, FOREIGN_EMPLOYEE_ID, role)) }
        }
        roster = action("عرض قائمة الأفراد من السيرفر") {
            val role = expectedRole
            if (role != null) operate(Step.ROSTER) { it.readActiveRoster(ORGANIZATION_ID, role) }
        }
        daily = action("عرض التمام اليومي من السيرفر") {
            val role = expectedRole
            val day = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Aden"))
            if (role != null) operate(Step.DAILY) { it.readDailyBoard(ORGANIZATION_ID, role, day) }
        }
        rosterRows = label("").apply { isSaveEnabled = false }
        label("مراجعة تعديل التمام — تجريبية")
        editEmployee = Spinner(this).apply { isSaveEnabled = false; layout.addView(this) }
        editStatus = Spinner(this).apply { isSaveEnabled = false; layout.addView(this) }
        editPreview = label("").apply { isSaveEnabled = false }
        editSave = action("حفظ التمام — غير متاح حاليًا") { /* No approved gateway or durable recovery. */ }
        val selection = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                renderEditReview()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) { renderEditReview() }
        }
        editEmployee.onItemSelectedListener = selection
        editStatus.onItemSelectedListener = selection
        logout = action("تسجيل الخروج") { operate(Step.LOGOUT) { it.logout() } }
        cancelRequest = action("إلغاء العملية ومسح الجلسة محليًا", ::cancelInFlight)
        status = label("لم يتم الاتصال بعد")
        label("ترتيب القبول: الدخول ← التجديد ← إعادة التحقق ← اختبار النطاق ← قائمة الأفراد ← التمام اليومي ← الخروج")
        checklist = label("").apply { isSaveEnabled = false }
        resetChecklist()
        setContentView(ScrollView(this).apply { addView(layout) })
        updateButtons()
    }

    override fun onStart() {
        super.onStart()
        foreground = true
        if (::login.isInitialized) startNetworkMonitor()
    }

    /** The pilot never uses network availability as authentication. It is only
     * a prerequisite; every operation still requires its HTTPS response. */
    private fun validated(capabilities: NetworkCapabilities?): Boolean =
        capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

    private fun invalidateNetworkSession() {
        cancelSessionExpiry()
        generation++
        adapter?.clear()
        adapter = null
        expectedRole = null
        password.text.clear()
        resetChecklist()
        status.text = "تغيّر الاتصال أو انقطع الإنترنت؛ أزيلت الجلسة المحلية. يلزم تسجيل الدخول من جديد بعد عودة الاتصال. لا يعني ذلك إلغاء الجلسة على السيرفر."
    }

    private fun applyNetwork(network: Network?, ready: Boolean) {
        val wasReady = networkReady
        val next = network.takeIf { ready }
        if ((adapter != null || busy) && (next == null || next != observedNetwork)) {
            invalidateNetworkSession()
        }
        observedNetwork = next
        networkReady = next != null
        if (!networkReady && adapter == null && !busy) {
            status.text = "لا يوجد اتصال إنترنت متحقق منه؛ تسجيل الدخول غير متاح."
        } else if (networkReady && !wasReady && adapter == null && !busy) {
            status.text = "الاتصال متاح؛ سجّل الدخول للتحقق من الحساب والعضوية على السيرفر."
        }
        updateButtons()
    }

    private fun inspectNetwork() {
        if (!foreground || networkCallback == null) return
        val manager = getSystemService(ConnectivityManager::class.java)
        try {
            val active = manager?.activeNetwork
            applyNetwork(active, active != null && validated(manager?.getNetworkCapabilities(active)))
        } catch (_: Exception) {
            applyNetwork(null, false)
        }
    }

    private fun startNetworkMonitor() {
        networkReady = false
        observedNetwork = null
        val manager = getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (foreground && networkCallback === this) {
                    // A new default network invalidates the old session even before capabilities arrive.
                    if (observedNetwork != null && network != observedNetwork) applyNetwork(null, false)
                    inspectNetwork()
                }
            }
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (foreground && networkCallback === this) {
                    if (network == observedNetwork && !validated(capabilities)) applyNetwork(null, false)
                    inspectNetwork()
                }
            }
            override fun onLost(network: Network) {
                if (foreground && networkCallback === this) {
                    if (network == observedNetwork) applyNetwork(null, false)
                    // Wait for the new default network's availability/capabilities event.
                }
            }
        }
        networkCallback = callback
        try {
            requireNotNull(manager).registerDefaultNetworkCallback(callback, Handler(mainLooper))
            inspectNetwork()
        } catch (_: Exception) {
            networkCallback = null
            try { manager?.unregisterNetworkCallback(callback) } catch (_: Exception) { }
            applyNetwork(null, false)
        }
    }

    private fun stopNetworkMonitor() {
        val callback = networkCallback
        networkCallback = null
        networkReady = false
        observedNetwork = null
        if (callback != null) {
            try { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback) }
            catch (_: Exception) { }
        }
    }

    override fun onStop() {
        cancelSessionExpiry()
        foreground = false
        stopNetworkMonitor()
        generation++
        adapter?.clear()
        adapter = null
        expectedRole = null
        if (::password.isInitialized) {
            password.text.clear()
            resetChecklist()
            status.text = "أزيلت الجلسة المحلية عند مغادرة الشاشة؛ لا يعني ذلك إلغاء الجلسة على السيرفر."
            updateButtons()
        }
        super.onStop()
    }

    override fun onDestroy() {
        cancelSessionExpiry()
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun cancelSessionExpiry() {
        sessionHandler.removeCallbacks(sessionExpiryCheck)
    }

    /** Invalidate the local ticket immediately; the single worker must drain
     * before a new sign-in. This is not a remote logout or transport abort. */
    private fun cancelInFlight() {
        if (!foreground || !busy || adapter == null) return
        cancelSessionExpiry()
        generation++
        adapter?.clear()
        adapter = null
        expectedRole = null
        password.text.clear()
        resetChecklist()
        status.text = "أُلغيت العملية محليًا وأزيلت الجلسة؛ لن يُعرض الرد المتأخر. يلزم تسجيل الدخول من جديد بعد انتهاء الطلب السابق. لم يُؤكد إلغاء الجلسة على السيرفر."
        updateButtons()
    }

    private fun expireSession() {
        cancelSessionExpiry()
        generation++
        adapter?.clear()
        adapter = null
        expectedRole = null
        password.text.clear()
        resetChecklist()
        status.text = "انتهت صلاحية الجلسة المحلية؛ سجّل الدخول من جديد. لم يتم تأكيد إلغاء الجلسة على السيرفر."
        updateButtons()
    }

    private fun ensureSessionCurrent(): Boolean {
        val current = adapter ?: return false
        if (busy || !foreground || !networkReady) return false
        if (current.confirmedSessionRemainingMs() == null) {
            expireSession()
            return false
        }
        return true
    }

    /** A prior day's read is not acceptance for the new official day.
     * Keep the current authenticated role and prerequisites; require a fresh read. */
    private fun invalidateDailyEvidenceIfNeeded() {
        val accepted = dailyAcceptedDay ?: return
        if (accepted == java.time.LocalDate.now(java.time.ZoneId.of("Asia/Aden"))) return
        dailyAcceptedDay = null
        passed.remove(Step.DAILY)
        passed.remove(Step.LOGOUT)
        clearEditReview()
        rosterRows.text = ""
        renderChecklist()
        status.text = "تغيّر اليوم الرسمي؛ أُزيلت قراءة التمام السابقة. اقرأ التمام لليوم الجديد."
    }

    private fun scheduleSessionExpiry() {
        cancelSessionExpiry()
        if (!foreground || busy || !networkReady) return
        val current = adapter ?: return
        val remaining = current.confirmedSessionRemainingMs()
        if (remaining == null) {
            expireSession()
            return
        }
        invalidateDailyEvidenceIfNeeded()
        // Handler delays use uptime; recheck elapsedRealtime after a delayed callback.
        sessionHandler.postDelayed(sessionExpiryCheck, minOf(remaining, 1_000L))
    }

    private fun canOperate(step: Step): Boolean = when (step) {
        Step.LOGIN -> false
        Step.REFRESH -> Step.LOGIN in passed
        Step.REVALIDATE -> Step.REFRESH in passed
        Step.SCOPE -> Step.REVALIDATE in passed
        Step.ROSTER -> Step.SCOPE in passed
        Step.DAILY -> Step.ROSTER in passed
        Step.LOGOUT -> true // A tester may always end an active session early.
    }

    private fun clearEditReview() {
        editBoard = null
        if (!::editEmployee.isInitialized || !::editStatus.isInitialized || !::editPreview.isInitialized) return
        editEmployee.adapter = null
        editStatus.adapter = null
        editPreview.text = "اقرأ التمام اليومي أولًا. الحفظ معطل حتى اعتماد البوابة واسترداد العمليات."
        if (::editSave.isInitialized) editSave.isEnabled = false
    }

    private fun showEditReview(board: CloudAuthAdapter.Result.DailyBoardObserved) {
        editBoard = null
        editEmployee.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            listOf("اختر الفرد") + board.employees.map { it.employeeCode + " — " + it.fullName })
        editStatus.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            listOf("اختر الحالة الجديدة") + board.statuses.filter { !it.archived }.map { it.symbol + " " + it.name })
        editEmployee.setSelection(0)
        editStatus.setSelection(0)
        editBoard = board
        renderEditReview()
    }

    private fun renderEditReview() {
        if (!::editPreview.isInitialized) return
        invalidateDailyEvidenceIfNeeded()
        val board = editBoard ?: return
        if (!ensureSessionCurrent()) return
        val employee = board.employees.getOrNull(editEmployee.selectedItemPosition - 1)
        val desired = board.statuses.filter { !it.archived }.getOrNull(editStatus.selectedItemPosition - 1)
        val review = if (foreground && !busy && employee != null && desired != null)
            adapter?.reviewDailyEdit(board, employee.id, desired.id,
                java.time.LocalDate.now(java.time.ZoneId.of("Asia/Aden"))) else null
        editPreview.text = if (review == null)
            "اختر فردًا وحالة نشطة مختلفة من قراءة اليوم. الحفظ غير مفعل."
        else "اليوم: " + review.day + "\nالفرد: " + review.employee.fullName +
            "\nالحالة السابقة: " + (review.previous?.name ?: "لا يوجد سجل تمام") +
            "\nالحالة المطلوبة: " + review.desired.name + "\nالمراجعة: " + review.revision +
            "\nمراجعة فقط؛ لم يتم إرسال أو حفظ أي تعديل."
        editSave.isEnabled = false
    }

    private fun updateButtons() {
        login.isEnabled = foreground && networkReady && !busy && adapter == null
        val active = foreground && networkReady && !busy && adapter != null
        refresh.isEnabled = active && canOperate(Step.REFRESH)
        revalidate.isEnabled = active && canOperate(Step.REVALIDATE)
        logout.isEnabled = active && canOperate(Step.LOGOUT)
        cancelRequest.isEnabled = foreground && busy && adapter != null
        scope.isEnabled = active && canOperate(Step.SCOPE)
        roster.isEnabled = active && canOperate(Step.ROSTER)
        daily.isEnabled = active && canOperate(Step.DAILY)
        keyInput.isEnabled = login.isEnabled && !embeddedKey
        username.isEnabled = login.isEnabled
        password.isEnabled = login.isEnabled
        roleChoice.isEnabled = login.isEnabled
        editEmployee.isEnabled = active && editBoard != null
        editStatus.isEnabled = active && editBoard != null
        editSave.isEnabled = false
    }

    private fun signIn() {
        inspectNetwork()
        if (!foreground || !networkReady || busy || adapter != null) return
        val name = username.text.toString().trim()
        val role = when (roleChoice.selectedItemPosition) {
            1 -> CloudSessionPreflight.MembershipRole.SUPER_ADMIN
            2 -> CloudSessionPreflight.MembershipRole.ADMIN
            3 -> CloudSessionPreflight.MembershipRole.SUPERVISOR
            else -> null
        }
        val config = CloudServerConfig.validate(PROJECT_REF, keyInput.text.toString().trim())
        val secret = password.text.toString()
        password.text.clear()
        resetChecklist()
        if (role == null || CloudProvisioningPolicy.candidateEmail(name) == null ||
            config == null || secret.isEmpty() || secret.length > 1024) {
            status.text = "تحقق من الحساب التجريبي والدور المتوقع والمفتاح وكلمة المرور."
            return
        }
        val transport = CloudAuthTransport { url ->
            require(url.protocol == "https" && url.host == HOST && url.port == -1 &&
                url.userInfo == null && url.ref == null)
            url.openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        }
        val candidate = CloudAuthAdapter(config, SystemClock::elapsedRealtime, transport::execute)
        adapter = candidate
        expectedRole = role
        resetChecklist(role)
        submit(candidate, Step.LOGIN) { it.loginForOrganization(name, secret, ORGANIZATION_ID) }
    }

    private fun operate(step: Step, action: (CloudAuthAdapter) -> CloudAuthAdapter.Result) {
        inspectNetwork()
        if (!foreground || busy || !canOperate(step)) return
        if (!networkReady || !ensureSessionCurrent()) return
        invalidateDailyEvidenceIfNeeded()
        val current = adapter ?: return
        submit(current, step, action)
    }

    private fun submit(current: CloudAuthAdapter, step: Step, action: (CloudAuthAdapter) -> CloudAuthAdapter.Result) {
        cancelSessionExpiry()
        busy = true
        clearEditReview()
        rosterRows.text = ""
        status.text = "جارٍ التحقق عبر HTTPS..."
        updateButtons()
        val ticket = generation
        worker.execute {
            val result = try { action(current) }
                catch (_: Exception) { CloudAuthAdapter.Result.Rejected(CloudAuthAdapter.Failure.INVALID_RESPONSE) }
            runOnUiThread {
                busy = false
                if (foreground && !isDestroyed) inspectNetwork()
                if (ticket != generation || !foreground || !networkReady || isDestroyed || adapter !== current) {
                    current.clear()
                    if (!isDestroyed && ::login.isInitialized) updateButtons()
                    return@runOnUiThread
                }
                // A successful server response may arrive at the UI after its lifetime ended.
                if (result !is CloudAuthAdapter.Result.Rejected &&
                    result != CloudAuthAdapter.Result.RemoteLogoutAccepted && !ensureSessionCurrent()) {
                    return@runOnUiThread
                }
                invalidateDailyEvidenceIfNeeded()
                when (result) {
                    is CloudAuthAdapter.Result.MembershipObserved -> {
                        if (result.organizationId == ORGANIZATION_ID && result.role == expectedRole &&
                            step in listOf(Step.LOGIN, Step.REFRESH, Step.REVALIDATE)) {
                            markStep(step)
                            status.text = "نجح: " + step.label
                        } else {
                            discard(current)
                            resetChecklist()
                            status.text = "رفض: الدور أو المؤسسة لا يطابق الاختبار."
                        }
                    }
                    is CloudAuthAdapter.Result.EmployeeScopeObserved -> {
                        if (result.organizationId == ORGANIZATION_ID && result.role == expectedRole && step == Step.SCOPE) {
                            markStep(step)
                            status.text = "نجح اختبار القراءة ونطاق الدور وعزل المؤسسة الأخرى: " + result.role.name
                        } else {
                            discard(current)
                            resetChecklist()
                            status.text = "رفض: نتيجة اختبار النطاق غير مطابقة."
                        }
                    }
                    is CloudAuthAdapter.Result.RosterObserved -> {
                        val expected = if (expectedRole == CloudSessionPreflight.MembershipRole.SUPERVISOR)
                            setOf(ALLOWED_EMPLOYEE_ID) else setOf(ALLOWED_EMPLOYEE_ID, RESTRICTED_EMPLOYEE_ID, SUPERVISOR_EMPLOYEE_ID)
                        if (result.organizationId == ORGANIZATION_ID && result.role == expectedRole &&
                            step == Step.ROSTER && result.employees.map { it.id }.toSet() == expected &&
                            result.employees.size == expected.size) {
                            markStep(step)
                            rosterRows.text = result.employees.sortedBy { it.employeeCode }.joinToString("\n") {
                                it.employeeCode + " — " + it.fullName + " — " + it.rank
                            }
                            status.text = "نجح: قائمة الأفراد (" + result.employees.size + ")"
                        } else {
                            discard(current)
                            resetChecklist()
                            status.text = "رفض: قائمة الأفراد غير مطابقة للنطاق التجريبي."
                        }
                    }
                    is CloudAuthAdapter.Result.DailyBoardObserved -> {
                        val expected = if (expectedRole == CloudSessionPreflight.MembershipRole.SUPERVISOR)
                            setOf(ALLOWED_EMPLOYEE_ID) else setOf(ALLOWED_EMPLOYEE_ID, RESTRICTED_EMPLOYEE_ID, SUPERVISOR_EMPLOYEE_ID)
                        val matchesScope = result.organizationId == ORGANIZATION_ID && result.role == expectedRole &&
                            step == Step.DAILY && result.employees.map { it.id }.toSet() == expected &&
                            result.employees.size == expected.size
                        if (matchesScope && result.day != java.time.LocalDate.now(java.time.ZoneId.of("Asia/Aden"))) {
                            // A valid scoped response for an old day must not be published.
                            // Retain the verified session, but require an explicit fresh read.
                            dailyAcceptedDay = null
                            passed.remove(Step.DAILY)
                            passed.remove(Step.LOGOUT)
                            clearEditReview()
                            rosterRows.text = ""
                            renderChecklist()
                            status.text = "تغيّر اليوم أثناء القراءة؛ لم تُعرض البيانات القديمة. اقرأ تمام اليوم الجديد."
                        } else if (matchesScope && result.day == java.time.LocalDate.now(java.time.ZoneId.of("Asia/Aden"))) {
                            val statuses = result.statuses.associateBy { it.id }
                            val recorded = result.attendance.associateBy { it.employeeId }
                            val lines = result.employees.sortedBy { it.employeeCode }.map { employee ->
                                val entry = recorded[employee.id]
                                val description = if (entry == null) "لا يوجد سجل تمام"
                                    else statuses.getValue(entry.statusId).let { it.symbol + " " + it.name }
                                employee.employeeCode + " — " + employee.fullName + " — " + description
                            }
                            rosterRows.text = (listOf("التمام: " + result.day,
                                if (result.statuses.isEmpty()) "لا توجد حالات معرفة على السيرفر." else "الحالات المعرفة: " + result.statuses.size) + lines).joinToString("\n")
                            // Read success alone is not evidence of the synthetic attendance fixture.
                            // Compare the reviewed fixture's exact active states and role-visible rows.
                            val present = result.statuses.singleOrNull {
                                !it.archived && it.name == "حاضر - تجريبي" && it.symbol == "ح" &&
                                    it.colorHex.equals("#15803D", ignoreCase = true)
                            }
                            val absent = result.statuses.singleOrNull {
                                !it.archived && it.name == "غائب - تجريبي" && it.symbol == "غ" &&
                                    it.colorHex.equals("#B91C1C", ignoreCase = true)
                            }
                            val expectedRows = if (expectedRole == CloudSessionPreflight.MembershipRole.SUPERVISOR)
                                setOf(ALLOWED_EMPLOYEE_ID) else setOf(ALLOWED_EMPLOYEE_ID, RESTRICTED_EMPLOYEE_ID)
                            val fixtureMatches = present != null && absent != null &&
                                result.statuses.size == 2 &&
                                result.attendance.size == expectedRows.size &&
                                recorded.keys == expectedRows &&
                                result.attendance.all { it.revision == 1L } &&
                                recorded[ALLOWED_EMPLOYEE_ID]?.statusId == present.id &&
                                (RESTRICTED_EMPLOYEE_ID !in expectedRows ||
                                    recorded[RESTRICTED_EMPLOYEE_ID]?.statusId == absent.id)
                            if (fixtureMatches) {
                                dailyAcceptedDay = result.day
                                markStep(step)
                                status.text = "نجحت القراءة اليومية وطابقت بيانات الاختبار؛ السجلات المسجلة: " + result.attendance.size
                                showEditReview(result)
                            } else {
                                dailyAcceptedDay = null
                                passed.remove(Step.DAILY)
                                passed.remove(Step.LOGOUT)
                                clearEditReview()
                                renderChecklist()
                                status.text = "نجح الاتصال والقراءة، لكن بيانات الحضور والغياب التجريبية لليوم غير مكتملة أو غير مطابقة. لم تُعتمد خطوة التمام. أعد القراءة بعد تجهيز البيانات المعتمدة."
                            }
                        } else {
                            discard(current)
                            resetChecklist()
                            status.text = "رفض: بيانات التمام أو اليوم أو النطاق غير مطابقة."
                        }
                    }
                    CloudAuthAdapter.Result.RemoteLogoutAccepted -> {
                        discard(current)
                        if (step == Step.LOGOUT) {
                            markStep(Step.LOGOUT)
                            status.text = "قبل السيرفر الخروج من الجلسة الحالية؛ لا يعني إلغاء كل رموز الوصول."
                        } else {
                            resetChecklist()
                            status.text = "رفض: نتيجة غير مطابقة للعملية."
                        }
                    }
                    is CloudAuthAdapter.Result.Rejected -> {
                        discard(current)
                        resetChecklist()
                        status.text = if (result.reason == CloudAuthAdapter.Failure.MEMBERSHIP_REJECTED)
                            "رُفضت العضوية أو تغيّر الدور على السيرفر؛ يلزم تسجيل الدخول من جديد. لم تُمنح صلاحيات جديدة تلقائيًا."
                        else "رفض الاتصال أو الجلسة: " + result.reason.name + "؛ تحقق من إلغاء الجلسة على السيرفر."
                    }
                    is CloudAuthAdapter.Result.Confirmed -> {
                        discard(current)
                        resetChecklist()
                        status.text = "رفض: لم يتم التحقق من العضوية."
                    }
                }
                scheduleSessionExpiry()
                updateButtons()
            }
        }
    }

    private fun discard(current: CloudAuthAdapter) {
        cancelSessionExpiry()
        current.clear()
        adapter = null
        expectedRole = null
    }

    private companion object {
        const val PROJECT_REF = "mdsgceocupnlqawyfael"
        const val HOST = "$PROJECT_REF.supabase.co"
        val ORGANIZATION_ID: UUID = UUID.fromString("b6b6027f-2dcf-4d22-a148-3580042c2594")
        // Synthetic staging identifiers independently read from the verified fixture.
        val ALLOWED_EMPLOYEE_ID: UUID = UUID.fromString("1d716dd8-65d1-4f1d-a1a3-c0d2e5fc1d19")
        val RESTRICTED_EMPLOYEE_ID: UUID = UUID.fromString("3f8203fc-d892-4898-88a9-d4cb829323fc")
        val SUPERVISOR_EMPLOYEE_ID: UUID = UUID.fromString("c819ef6c-3d26-4ceb-9a40-5d1c3cb1611f")
        val FOREIGN_ORGANIZATION_ID: UUID = UUID.fromString("e429d37c-7fa6-4eef-9ef7-4ce7c62b01e8")
        val FOREIGN_EMPLOYEE_ID: UUID = UUID.fromString("c95134c9-07b1-4f9b-a263-554b7f95c763")
    }
}
