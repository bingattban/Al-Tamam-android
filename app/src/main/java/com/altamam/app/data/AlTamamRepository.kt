package com.altamam.app.data

import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.database.sqlite.SQLiteDatabase
import com.altamam.app.AlTamamApp
import com.altamam.app.data.local.AlTamamDbHelper
import com.altamam.app.data.local.membershipPeriods
import com.altamam.app.data.local.readEmployeeAttendanceRange
import com.altamam.app.data.local.loadHistoricalStatusPairs
import com.altamam.app.data.local.getEmployeeSnapshotAsOf
import com.altamam.app.data.local.findGrantCovering
import com.altamam.app.data.local.getDailyRecordInternal
import com.altamam.app.data.local.isEmployeeActive
import com.altamam.app.data.local.getUserByIdInternal
import com.altamam.app.data.local.readActiveShiftEmployees
import com.altamam.app.data.local.hasApprovalExistingLeave
import com.altamam.app.data.local.getEmployeeByIdInternal
import com.altamam.app.data.local.getAllStatusesInternal
import com.altamam.app.data.local.getStatusByIdInternal
import com.altamam.app.data.local.getAllShiftsInternal
import com.altamam.app.data.local.getShiftByIdInternal
import com.altamam.app.data.local.cursorToUser
import com.altamam.app.data.local.cursorToEmployee
import com.altamam.app.data.local.findApprovedGrantEndingOn
import com.altamam.app.data.local.readApprovalEmployees
import com.altamam.app.data.local.readApprovalEligibleIds
import com.altamam.app.data.local.readApprovalHistoricalDates
import com.altamam.app.data.local.readApprovalGrantConflictDates
import com.altamam.app.data.local.readHomeRows
import com.altamam.app.data.local.buildSmartNotifications
import com.altamam.app.data.local.ReminderStorageV8
import com.altamam.app.data.local.reminderModel
import com.altamam.app.data.local.readReminderNotes
import com.altamam.app.data.local.readNextReminderPopup
import com.altamam.app.data.local.loadMonthlyAttendance
import com.altamam.app.data.local.loadMonthlyAttendancePage
import com.altamam.app.data.local.MonthlyIdentityHistory
import com.altamam.app.data.local.preparedCorrection
import com.altamam.app.data.local.correctionImpactPlan
import com.altamam.app.data.local.insertDailyAttendanceRow
import com.altamam.app.data.local.upsertDailyAttendanceRow
import com.altamam.app.data.local.buildEmployeeReports
import com.altamam.app.data.local.buildAttendanceAnalytics
import com.altamam.app.data.local.readEmployeesForReporting
import com.altamam.app.data.local.isTransactionActorAuthorized
import com.altamam.app.data.local.isSupervisorOnLeave
import com.altamam.app.data.local.readAccountsInRoleOrder
import com.altamam.app.data.local.filterActiveEmployees
import com.altamam.app.data.local.readDuplicateFullName
import com.altamam.app.data.local.readRemovedEmployees
import com.altamam.app.data.local.readEmployeeProfile
import com.altamam.app.data.local.readImportLookupSnapshot
import com.altamam.app.util.isFourPartName
import com.altamam.app.util.planEmployeeImport
import com.altamam.app.data.local.readAuditLogs
import com.altamam.app.data.local.AUDIT_EVENT_COLUMNS
import com.altamam.app.data.local.auditDeletionKey
import com.altamam.app.data.local.auditDeletionMarkers
import com.altamam.app.data.local.writeAuditDeletionMarker
import com.altamam.app.data.local.mergeBackupAudit
import com.altamam.app.data.local.AuditMergeSummary
import com.altamam.app.data.local.dailyPendingPublications
import com.altamam.app.data.local.markDailyPublication
import com.altamam.app.data.local.checkDailyPublication
import com.altamam.app.data.local.clearDailyPublication
import com.altamam.app.data.local.MAX_BACKUP_BYTES
import com.altamam.app.security.BackupByteLimits
import com.altamam.app.data.local.BACKUP_TABLES
import com.altamam.app.data.local.captureBackupPayload
import com.altamam.app.data.local.preserveLiveAccountsForAdminRestore
import com.altamam.app.data.local.encodeBackup
import com.altamam.app.data.local.inspectEncryptedBackup
import com.altamam.app.model.*
import com.altamam.app.security.SecurityUtils
import com.altamam.app.security.CredentialAttemptGuard
import com.altamam.app.security.DailyBackupStore
import com.altamam.app.security.syncBackupDirectory
import com.altamam.app.security.LocalBootstrapPolicy
import com.altamam.app.security.SessionManager
import com.altamam.app.util.DateUtils
import com.altamam.app.util.MonthlyShiftPolicy
import com.altamam.app.util.DailyRolloverRules
import com.altamam.app.util.RolloverGrant
import com.altamam.app.util.RolloverPrevious
import com.altamam.app.util.RolloverStatusIds
import org.json.JSONObject
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import java.security.MessageDigest
import java.util.UUID

class AlTamamRepository(
    private val context: Context,
    private val dbHelper: AlTamamDbHelper,
    private val sessionManager: SessionManager
) : AlTamamRepositoryContract {

    // Each transaction gets one identifier; independent threads/operations never share it.
    private val auditTransactionId = ThreadLocal<String>()
    private val credentialAttempts = CredentialAttemptGuard(context)

    private fun beginAuditedTransaction(db: SQLiteDatabase, id: String = UUID.randomUUID().toString()) {
        check(auditTransactionId.get() == null) { "Nested repository transaction" }
        db.beginTransaction()
        auditTransactionId.set(id)
    }

    private fun endAuditedTransaction(db: SQLiteDatabase) {
        try { db.endTransaction() } finally { auditTransactionId.remove() }
    }

    // =========================================================================
    // 1. AUTHENTICATION & STRICT RBAC ENFORCEMENT (Section 2)
    // =========================================================================

    override fun login(usernameInput: String, passwordInput: String): UserAccount {
        val loginEpoch = sessionManager.captureLoginEpoch()
        if (!localBootstrapPermitted()) throw DomainException("التشغيل المحلي التجريبي متاح في نسخة Debug فقط؛ لم يعتمد التشغيل الإنتاجي بعد")
        val uErr = SecurityUtils.validateUsername(usernameInput)
        if (uErr != null) throw DomainException(uErr)
        if (hasUnconfiguredLocalRoot()) {
            throw DomainException(if (localBootstrapPermitted())
                "يجب تهيئة حساب الإدارة العامة المحلي قبل تسجيل الدخول"
                else "حساب الاختبار المحلي غير مهيأ. التهيئة مسموحة في نسخة Debug المحلية فقط")
        }
        val pErr = SecurityUtils.validatePassword(passwordInput)
        if (pErr != null) throw DomainException(pErr)

        val db = dbHelper.readableDatabase
        val candidate = db.rawQuery(
            "SELECT * FROM users WHERE LOWER(username) = LOWER(?) LIMIT 1",
            arrayOf(usernameInput.trim())
        ).use { c ->
            if (c.moveToFirst()) {
                try { cursorToUser(c) to c.getString(c.getColumnIndexOrThrow("password_hash")) }
                catch (_: DomainException) { null }
            } else null
        }
        val eligible = candidate?.first?.let { user ->
            user.isActive && user.hasValidRoleShape() && ((user.role != UserRole.SUPERVISOR && user.linkedEmployeeId == null) ||
                (!user.linkedEmployeeId.isNullOrBlank() && isEmployeeActive(db, user.linkedEmployeeId)))
        } ?: false
        if (!credentialAttempts.verify(passwordInput, candidate?.second, eligible) || candidate == null) {
            throw DomainException("اسم المستخدم أو كلمة المرور غير صحيحة")
        }
        val (user, passwordHash) = candidate
        val upgradedHash = if (SecurityUtils.needsPasswordUpgrade(passwordHash)) SecurityUtils.hashPassword(passwordInput) else null
        var sessionUser = user
        run {
            val writableDb = dbHelper.writableDatabase
            beginAuditedTransaction(writableDb)
            try {
                val current = getUserByIdInternal(writableDb, user.id)
                val currentHash = writableDb.rawQuery("SELECT password_hash FROM users WHERE id=?", arrayOf(user.id)).use { fresh ->
                    if (fresh.moveToFirst()) fresh.getString(0) else null
                }
                if (current != user || currentHash != passwordHash || !user.isActive || !user.hasValidRoleShape() ||
                    ((user.role == UserRole.SUPERVISOR || user.linkedEmployeeId != null) && !isEmployeeActive(writableDb, user.linkedEmployeeId.orEmpty()))) {
                    throw DomainException("تغير الحساب أثناء تسجيل الدخول؛ أعد المحاولة")
                }
                if (user.role != UserRole.SUPER_ADMIN && isSupervisorOnLeave(writableDb, user.linkedEmployeeId.orEmpty(), DateUtils.todayStr())) {
                    throw DomainException("لا يمكن تسجيل الدخول خلال الإجازة المعتمدة")
                }
                if (upgradedHash != null) {
                    // The existing trigger increments auth_version. Establish the session with the new version.
                    if (writableDb.update("users", ContentValues().apply {
                            put("password_hash", upgradedHash)
                            put("updated_at", DateUtils.nowEventTimestamp())
                        }, "id=?", arrayOf(user.id)) != 1) throw DomainException("تعذر تحديث حماية الحساب")
                    sessionUser = getUserByIdInternal(writableDb, user.id)
                        ?: throw DomainException("تعذر إعادة قراءة الحساب")
                }
                insertAuditLog(
                    writableDb,
                    actionName = "تسجيل دخول",
                    actor = sessionUser,
                    targetDisplay = user.username,
                    beforeDetails = "-",
                    afterDetails = "دخول ناجح (${user.role.arabicLabel})"
                )
                writableDb.setTransactionSuccessful()
            } finally {
                endAuditedTransaction(writableDb)
            }
            // Only establish a session once the audit transaction has committed.
            sessionUser = sessionManager.startSession(sessionUser, loginEpoch)
            // Catch up off the login UI thread. The transaction can be retried on resume.
            (context as? AlTamamApp)?.requestRolloverCatchUp()
            return sessionUser
        }
    }

    /** Preferences are only modifiable during a currently authorized local session. */
    override fun saveAuthorizedSettings(settings: AppSettings) {
        val actor = requireActiveSession()
        if (settings.notificationLeadMinutes !in 0..1440) throw DomainException("مهلة التنبيه يجب أن تكون من 0 إلى 1440 دقيقة")
        sessionManager.saveSettingsFor(actor, settings)
    }

    override fun logout() {
        // Revoke before database I/O: a blocked audit write must not keep the session alive.
        val current = synchronized(sessionManager) {
            val binding = sessionManager.authorizedBinding()
            val current = sessionManager.currentUser
            if (binding != null) {
                val revoked = sessionManager.clearIfBinding(binding)
                current?.takeIf { revoked && binding.owner == (it.sessionOwnerId to it.authVersion) }
            } else {
                sessionManager.cancelPendingLoginIfNoSession()
                null
            }
        }
        if (current != null) {
            try {
                insertAuditLog(
                    dbHelper.writableDatabase,
                    actionName = "تسجيل خروج",
                    actor = current,
                    targetDisplay = current.username,
                    beforeDetails = "-",
                    afterDetails = "إنهاء الجلسة"
                )
            } catch (_: Exception) {
                // Session is already revoked even if the best-effort audit fails.
            }
        }
    }

    /**
     * Re-validates the active session directly against DB on every privileged call & screen resume.
     * Immediately invalidates session if account was disabled or linked employee was removed.
     */
    override fun requireActiveSession(): UserAccount {
        val binding = sessionManager.authorizedBinding()
            ?: throw DomainException("يجب تسجيل الدخول أولاً")
        fun reject(message: String): Nothing {
            sessionManager.clearIfBinding(binding)
            throw DomainException(message)
        }
        if (!localBootstrapPermitted()) reject("الجلسات المحلية التجريبية متاحة في نسخة Debug فقط")
        if (sessionManager.isTimedOut()) reject("انتهت مهلة الجلسة بسبب عدم النشاط، يرجى تسجيل الدخول مجدداً")
        val db = dbHelper.readableDatabase
        val user = try { getUserByIdInternal(db, binding.userId) }
            catch (_: DomainException) { reject("دور الحساب غير صالح؛ تم إلغاء الجلسة") }
            ?: reject("الحساب غير موجود، يرجى تسجيل الدخول مجدداً")
        if (!user.hasValidRoleShape()) reject("بيانات صلاحيات الحساب غير صالحة؛ تم إلغاء الجلسة")
        if (!user.isActive) reject("تم تعطيل حسابك وإلغاء الجلسة")
        if (binding.authVersion != user.authVersion) reject("انتهت صلاحية الجلسة بعد تعديل بيانات الحساب، يرجى تسجيل الدخول مجدداً")
        if (user.role == UserRole.SUPERVISOR || (user.role == UserRole.ADMIN && user.linkedEmployeeId != null)) {
            val empId = user.linkedEmployeeId
            if (empId.isNullOrBlank() || !isEmployeeActive(db, empId)) {
                reject("تم إلغاء الجلسة لأن الفرد المرتبط ليس ضمن القوة النشطة")
            }
            if (isSupervisorOnLeave(db, empId, DateUtils.todayStr())) reject("تم إلغاء الجلسة بسبب الإجازة المعتمدة")
        }
        return sessionManager.updateCachedUser(user, binding)
            ?: throw DomainException("تغيرت الجلسة؛ أعد تسجيل الدخول")
    }

    private fun localBootstrapPermitted(): Boolean = LocalBootstrapPolicy.isAllowed(
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0,
        com.altamam.app.security.CloudServerConfig.DATA_SOURCE_MODE
    )

    private fun hasUnconfiguredLocalRoot(): Boolean = dbHelper.readableDatabase.rawQuery(
        "SELECT 1 FROM system_meta WHERE meta_key='local_root_setup_pending' AND meta_value='1'", null
    ).use { it.moveToFirst() }

    /** Only shown for a brand-new local development database, never for Supabase. */
    override fun isLocalRootSetupPending(): Boolean = localBootstrapPermitted() && hasUnconfiguredLocalRoot()

    /** Legacy local test databases may still contain older credentials; never silently reset them. */
    override fun needsLegacyCredentialReview(): Boolean = dbHelper.readableDatabase.rawQuery(
        "SELECT 1 FROM system_meta WHERE meta_key='legacy_credentials_review' AND meta_value='1'", null
    ).use { it.moveToFirst() }

    /** One-time offline setup of the already seeded, non-deletable root account. */
    override fun completeLocalRootSetup(newPassword: String, confirmPassword: String) {
        if (!localBootstrapPermitted()) {
            throw DomainException("تهيئة حسابات الاختبار متاحة لنسخة Debug المحلية فقط")
        }
        if (newPassword != confirmPassword) throw DomainException("كلمة المرور وتأكيدها غير متطابقتين")
        SecurityUtils.validatePassword(newPassword)?.let { throw DomainException(it) }
        val db = dbHelper.writableDatabase
        beginAuditedTransaction(db)
        try {
            if (!db.rawQuery(
                    "SELECT 1 FROM system_meta WHERE meta_key='local_root_setup_pending' AND meta_value='1'", null
                ).use { it.moveToFirst() }) throw DomainException("تمت تهيئة الإدارة العامة مسبقاً")
            val root = getUserByIdInternal(db, "user-super-admin-root")
                ?: throw DomainException("حساب الإدارة العامة المحلي غير موجود")
            if (root.role != UserRole.SUPER_ADMIN || !root.isProtectedRoot)
                throw DomainException("حساب الإدارة العامة المحلي غير صالح")
            db.update("users", ContentValues().apply {
                put("password_hash", SecurityUtils.hashPassword(newPassword))
                put("updated_at", DateUtils.nowEventTimestamp())
            }, "id = ?", arrayOf(root.id))
            db.execSQL("UPDATE system_meta SET meta_value='0' WHERE meta_key='local_root_setup_pending'")
            insertAuditLog(db, "تهيئة حساب الاختبار المحلي", null, root.username, "حساب غير مهيأ", "تم تعيين كلمة مرور محلية مشفرة")
            db.setTransactionSuccessful()
        } finally {
            endAuditedTransaction(db)
        }
    }

    /** Recheck the exact live session inside the same transaction as protected operations. */
    private fun verifyTransactionActor(db: SQLiteDatabase, actor: UserAccount) {
        if (!sessionManager.matches(actor)) {
            throw DomainException("انتهت الجلسة أو تغير الحساب؛ يرجى تسجيل الدخول مجدداً")
        }
        val stillAuthorized = isTransactionActorAuthorized(db, actor)
        if (!stillAuthorized) {
            sessionManager.clearIfOwner(actor.sessionOwnerId to actor.authVersion)
            throw DomainException("تم إلغاء الجلسة أو تعطيل الحساب؛ يرجى تسجيل الدخول مجدداً")
        }
    }

    /** All changes to user credentials/roles must commit together with their audit events. */
    private inline fun <T> authenticatedWrite(db: SQLiteDatabase, actor: UserAccount, block: () -> T): T {
        beginAuditedTransaction(db)
        try {
            verifyTransactionActor(db, actor)
            val result = block()
            db.setTransactionSuccessful()
            return result
        } finally {
            endAuditedTransaction(db)
        }
    }

    private fun requireRole(vararg allowed: UserRole): UserAccount {
        val user = requireActiveSession()
        if (user.role !in allowed) {
            throw DomainException("لا تملك الصلاحية لتنفيذ هذه العملية")
        }
        return user
    }

    override fun changeOwnPassword(oldPassword: String, newPassword: String, confirmPassword: String) {
        val actor = requireActiveSession()
        if (newPassword != confirmPassword) {
            throw DomainException("كلمة المرور وتأكيدها غير متطابقتين")
        }
        SecurityUtils.validatePassword(newPassword)?.let { throw DomainException(it) }

        val db = dbHelper.writableDatabase
        authenticatedWrite(db, actor) {
            val currentHash = db.rawQuery("SELECT password_hash FROM users WHERE id = ?", arrayOf(actor.id)).use { c ->
                if (!c.moveToFirst()) throw DomainException("الحساب غير موجود")
                c.getString(0)
            }
            if (!credentialAttempts.verify(oldPassword, currentHash)) {
                throw DomainException("كلمة المرور الحالية غير صحيحة")
            }
            val now = DateUtils.nowEventTimestamp()
            if (db.update(
                "users",
                ContentValues().apply {
                    put("password_hash", SecurityUtils.hashPassword(newPassword))
                    put("updated_at", now)
                },
                "id = ?",
                arrayOf(actor.id)
            ) != 1) throw DomainException("تعذر تحديث الحساب؛ ألغيت المعاملة")
            insertAuditLog(db, "تغيير كلمة المرور", actor, actor.username, "كلمة مرور مشفرة", "تم تحديث كلمة المرور بنجاح")
            // The password trigger intentionally changes the actor's auth_version.
            if (!sessionManager.matches(actor)) throw DomainException("انتهت الجلسة أثناء تغيير كلمة المرور؛ ألغيت المعاملة")
        }
        // Prevent a stale, already-open screen from using a pre-change session.
        sessionManager.clearIfOwner(actor.sessionOwnerId to actor.authVersion)
    }

    // =========================================================================
    // 2. USER MANAGEMENT (Section 2.3, 2.4, 6.5 — Admin & SuperAdmin ONLY)
    // =========================================================================

    override fun listUsers(): List<UserAccount> {
        val actor = requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)
        val db = dbHelper.readableDatabase
        db.beginTransaction()
        try {
            verifyTransactionActor(db, actor)
            val list = readAccountsInRoleOrder(db)
            verifyTransactionActor(db, actor)
            db.setTransactionSuccessful()
            return list
        } finally { db.endTransaction() }
    }

    override fun createUser(
        username: String,
        role: UserRole,
        fullNameInput: String,
        linkedEmployeeId: String?,
        password: String,
        confirmPassword: String
    ): UserAccount {
        val actor = requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)
        if (role == UserRole.SUPER_ADMIN) {
            throw DomainException("حساب الإدارة العامة الأساسي لا يُنشأ من داخل التطبيق")
        }
        SecurityUtils.validateUsername(username)?.let { throw DomainException(it) }
        SecurityUtils.validatePassword(password)?.let { throw DomainException(it) }
        if (password != confirmPassword) {
            throw DomainException("كلمة المرور وتأكيدها غير متطابقتين")
        }

        val db = dbHelper.writableDatabase
        return authenticatedWrite(db, actor) {
            // Check username uniqueness
            val exists = db.rawQuery("SELECT 1 FROM users WHERE LOWER(username) = LOWER(?)", arrayOf(username.trim())).use { it.moveToFirst() }
            if (exists) throw DomainException("اسم المستخدم مستخدم مسبقاً")

            val resolvedFullName = fullNameInput.trim()
            if (resolvedFullName.isBlank()) throw DomainException("يرجى إدخال الاسم الكامل")
            var resolvedEmpId: String? = null
            if (role == UserRole.SUPERVISOR || (role == UserRole.ADMIN && linkedEmployeeId != null)) {
                if (linkedEmployeeId.isNullOrBlank()) {
                    throw DomainException("يجب ربط الحساب بموظف نشط من كشف القوة")
                }
                val emp = getEmployeeByIdInternal(db, linkedEmployeeId)
                    ?: throw DomainException("الموظف المحدد غير موجود")
                if (!emp.isActive) {
                    throw DomainException("لا يمكن ربط حساب بموظف مُزال من القوة")
                }
                resolvedEmpId = emp.id
            }

            val id = UUID.randomUUID().toString()
            val now = DateUtils.nowEventTimestamp()
            val cleanUser = username.trim()
            val internalEmail = SecurityUtils.toSupabaseInternalEmail(cleanUser)

            db.insertOrThrow("users", null, ContentValues().apply {
                put("id", id)
                put("username", cleanUser)
                put("internal_email", internalEmail)
                put("password_hash", SecurityUtils.hashPassword(password))
                put("full_name", resolvedFullName)
                put("role", role.dbValue)
                if (resolvedEmpId != null) put("linked_employee_id", resolvedEmpId)
                put("is_active", 1)
                put("is_protected_root", 0)
                put("created_at", now)
                put("updated_at", now)
            })

            insertAuditLog(
                db, "إضافة مستخدم", actor, "$cleanUser ($resolvedFullName)",
                "-", "الدور: ${role.arabicLabel}"
            )
            val saved = getUserByIdInternal(db, id) ?: throw DomainException("تعذر إعادة قراءة الحساب؛ ألغيت المعاملة")
            verifyTransactionActor(db, actor)
            saved
        }
    }

    override fun updateUser(targetUserId: String, newFullName: String, newLinkedEmployeeId: String?, expected: UserAccount): UserAccount {
        val actor = requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)
        val db = dbHelper.writableDatabase
        return authenticatedWrite(db, actor) {
            val target = getUserByIdInternal(db, targetUserId) ?: throw DomainException("المستخدم غير موجود")
            if (target != expected) throw DomainException("تغيرت بيانات الحساب؛ أعد فتح المعاينة")

            if (target.isProtectedRoot || target.role == UserRole.SUPER_ADMIN) {
                throw DomainException("لا يمكن تعديل حساب الإدارة العامة الأساسي من هنا")
            }
            if (actor.role == UserRole.ADMIN && target.role != UserRole.SUPERVISOR) {
                throw DomainException("الإدارة العادية لا تملك صلاحية تعديل حساب إدارة آخر")
            }

            val cleanName = newFullName.trim()
            if (cleanName.isEmpty()) throw DomainException("يرجى إدخال الاسم الكامل")

            var resolvedEmpId = target.linkedEmployeeId
            if (target.role == UserRole.SUPERVISOR || (target.role == UserRole.ADMIN && (newLinkedEmployeeId != null || target.linkedEmployeeId != null))) {
                val empId = newLinkedEmployeeId ?: target.linkedEmployeeId
                    ?: throw DomainException("يجب ربط الحساب بموظف نشط")
                val emp = getEmployeeByIdInternal(db, empId) ?: throw DomainException("الموظف غير موجود")
                if (!emp.isActive) throw DomainException("لا يمكن ربط حساب بموظف مُزال من القوة")
                resolvedEmpId = emp.id
            }

            val now = DateUtils.nowEventTimestamp()
            if (db.update(
                "users",
                ContentValues().apply {
                    put("full_name", cleanName)
                    if (resolvedEmpId != null) put("linked_employee_id", resolvedEmpId)
                    put("updated_at", now)
                },
                "id = ?",
                arrayOf(targetUserId)
            ) != 1) throw DomainException("تعذر تحديث الحساب؛ ألغيت المعاملة")
            insertAuditLog(
                db, "تعديل مستخدم", actor, target.username,
                "الاسم: ${target.fullName}، الفرد: ${target.linkedEmployeeId.orEmpty()}", "الاسم: $cleanName، الفرد: ${resolvedEmpId.orEmpty()}"
            )
            val saved = getUserByIdInternal(db, targetUserId) ?: throw DomainException("تعذر إعادة قراءة الحساب؛ ألغيت المعاملة")
            verifyTransactionActor(db, actor)
            saved
        }
    }

    override fun setUserActive(targetUserId: String, active: Boolean, expected: UserAccount) {
        val actor = requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)
        val db = dbHelper.writableDatabase
        return authenticatedWrite(db, actor) {
            val target = getUserByIdInternal(db, targetUserId) ?: throw DomainException("المستخدم غير موجود")
            if (target != expected) throw DomainException("تغيرت بيانات الحساب؛ أعد فتح المعاينة")

            if (target.id == actor.id) throw DomainException("لا يمكنك تعطيل حسابك النشط")
            if (target.isProtectedRoot || target.role == UserRole.SUPER_ADMIN) {
                throw DomainException("لا يمكن تعطيل حساب الإدارة العامة الأساسي")
            }
            if (actor.role == UserRole.ADMIN && target.role != UserRole.SUPERVISOR) {
                throw DomainException("الإدارة العادية لا تملك صلاحية تعطيل أو تفعيل حساب إدارة آخر")
            }
            if (active && (target.role == UserRole.SUPERVISOR || target.linkedEmployeeId != null)) {
                if (target.linkedEmployeeId.isNullOrBlank() || !isEmployeeActive(db, target.linkedEmployeeId)) {
                    throw DomainException("لا يمكن تفعيل حساب مرتبط بموظف غير نشط")
                }
            }

            val now = DateUtils.nowEventTimestamp()
            if (db.update(
                "users",
                ContentValues().apply {
                    put("is_active", if (active) 1 else 0)
                    put("updated_at", now)
                },
                "id = ?",
                arrayOf(targetUserId)
            ) != 1) throw DomainException("تعذر تحديث الحساب؛ ألغيت المعاملة")
            insertAuditLog(
                db,
                if (active) "تفعيل مستخدم" else "تعطيل مستخدم",
                actor,
                target.username,
                if (target.isActive) "نشط" else "معطل",
                if (active) "نشط" else "معطل"
            )
            verifyTransactionActor(db, actor)
        }
    }

    override fun resetUserPassword(targetUserId: String, newPassword: String, confirmPassword: String, expected: UserAccount) {
        val actor = requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)
        if (newPassword != confirmPassword) throw DomainException("كلمة المرور وتأكيدها غير متطابقتين")
        SecurityUtils.validatePassword(newPassword)?.let { throw DomainException(it) }

        val db = dbHelper.writableDatabase
        return authenticatedWrite(db, actor) {
            val target = getUserByIdInternal(db, targetUserId) ?: throw DomainException("المستخدم غير موجود")
            if (target != expected) throw DomainException("تغيرت بيانات الحساب؛ أعد فتح المعاينة")
            if (target.id == actor.id) {
                throw DomainException("لتغيير كلمة مرور حسابك استخدم تغيير كلمة المرور الخاصة مع إدخال الكلمة الحالية")
            }

            if (target.isProtectedRoot || target.role == UserRole.SUPER_ADMIN) {
                throw DomainException("لا يمكن تجاوز حماية الإدارة العامة")
            }
            if (actor.role == UserRole.ADMIN && target.role == UserRole.ADMIN) {
                throw DomainException("لا تملك الإدارة العادية صلاحية تغيير كلمة مرور مدير آخر")
            }

            val now = DateUtils.nowEventTimestamp()
            if (db.update(
                "users",
                ContentValues().apply {
                    put("password_hash", SecurityUtils.hashPassword(newPassword))
                    put("updated_at", now)
                },
                "id = ?",
                arrayOf(targetUserId)
            ) != 1) throw DomainException("تعذر تحديث الحساب؛ ألغيت المعاملة")
            insertAuditLog(db, "إعادة تعيين كلمة مرور", actor, target.username, "كلمة مرور مشفرة", "تم تعيين كلمة مرور جديدة")
            verifyTransactionActor(db, actor)
        }
    }

    override fun deleteUser(targetUserId: String, expected: UserAccount) {
        val actor = requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)
        val db = dbHelper.writableDatabase
        return authenticatedWrite(db, actor) {
            val target = getUserByIdInternal(db, targetUserId) ?: throw DomainException("المستخدم غير موجود")
            if (target != expected) throw DomainException("تغيرت بيانات الحساب؛ أعد فتح المعاينة")

            if (target.isProtectedRoot || target.role == UserRole.SUPER_ADMIN) {
                throw DomainException("لا يُسمح بحذف حساب الإدارة العامة نهائياً من داخل التطبيق")
            }
            if (target.id == actor.id) {
                throw DomainException("لا يمكنك حذف حسابك النشط حالياً")
            }
            if (actor.role == UserRole.ADMIN && target.role != UserRole.SUPERVISOR) {
                throw DomainException("الإدارة العادية تستطيع حذف حسابات المشرفين فقط ولا يمكنها حذف مدير آخر")
            }

            if (db.delete("users", "id = ?", arrayOf(targetUserId)) != 1)
                throw DomainException("تعذر حذف الحساب؛ ألغيت المعاملة")
            insertAuditLog(db, "حذف مستخدم", actor, target.username, "الدور: ${target.role.arabicLabel}", "محذوف")
            verifyTransactionActor(db, actor)
        }
    }

    // =========================================================================
    // 3. AUTO-ROLLOVER ENGINE & SMART PENDING (?) (Sections 8 & 9)
    // =========================================================================

    /**
     * Idempotent day-by-day auto-rollover up to today.
     * - Carries over normal & custom statuses automatically without requiring supervisor approval.
     * - Respects leave/permission grants during their [start_date, end_date].
     * - On the first day after a leave/permission ends, creates Smart Pending (؟).
     * - Keeps Smart Pending (؟) pending on subsequent days until explicitly resolved.
     * - Never creates duplicate rows (UNIQUE(employee_id, attendance_date)).
     */
    /** UI/domain entry: attendance rollover is never an unauthenticated repository operation. */
    override fun runAutoRolloverIfNeeded(targetEndDate: LocalDate): Int {
        requireActiveSession()
        return executeAutoRolloverIfNeeded(targetEndDate)
    }

    /**
     * System-only maintenance entry. Called exclusively by the application's non-exported
     * MidnightRolloverReceiver for its internally scheduled alarm, not by activities or
     * user-facing services. The scheduled job does not grant access to any application data.
     * No caller-provided date/employee/status/credentials can enter through this route.
     */
    internal fun runTrustedScheduledRollover(): Int = executeAutoRolloverIfNeeded(DateUtils.today())

    @Synchronized
    private fun executeAutoRolloverIfNeeded(targetEndDate: LocalDate): Int {
        // Never create future attendance when a caller asks for a future report.
        // The official Yemen calendar, not the device time zone, defines this boundary.
        val officialToday = DateUtils.today()
        val endDate = minOf(targetEndDate, officialToday)
        val db = dbHelper.writableDatabase
        var createdCount = 0
        val now = DateUtils.nowEventTimestamp()

        // The watermark, all inserted days, and the audit entry commit together.
        // An interruption rolls back the entire batch and it can safely be retried.
        beginAuditedTransaction(db)
        try {
            val lastRolloverStr = db.rawQuery(
                "SELECT meta_value FROM system_meta WHERE meta_key = 'last_rollover_date'", null
            ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
            val lastRollover = lastRolloverStr?.takeIf(DateUtils::isValidIsoDate)?.let(DateUtils::parseDate)

            // Queries of previous months must not move the committed watermark backwards.
            if (lastRollover != null && endDate.isBefore(lastRollover)) {
                db.setTransactionSuccessful()
                return 0
            }

            val firstDate = if (lastRollover != null && lastRollover.isBefore(endDate)) {
                lastRollover.plusDays(1)
            } else {
                endDate // inspect today's missing records even when today's watermark exists
            }

            val roster = mutableListOf<Employee>()
            db.rawQuery(
                "SELECT e.*, s.name AS shift_name FROM employees e JOIN shifts s ON s.id = e.shift_id", null
            ).use { c -> while (c.moveToNext()) roster.add(cursorToEmployee(c)) }

            val periods = roster.associate { it.id to membershipPeriods(db, it.id) }
            val statusIds = RolloverStatusIds(
                leave = AlTamamDbHelper.STATUS_LEAVE_ID,
                permission = AlTamamDbHelper.STATUS_PERMISSION_ID,
                pending = AlTamamDbHelper.STATUS_PENDING_ID
            )
            var day = firstDate
            while (!day.isAfter(endDate)) {
                val dayStr = DateUtils.formatDate(day)
                val prevDayStr = DateUtils.formatDate(day.minusDays(1))
                for (emp in roster) {
                    // Removed members still need catch-up for dates within their service,
                    // but never receive records before joining or after removal.
                    val period = periods[emp.id].orEmpty().firstOrNull { it.contains(dayStr) } ?: continue

                    if (getDailyRecordInternal(db, emp.id, dayStr) != null) continue
                    val covering = findGrantCovering(db, emp.id, dayStr)
                    val ended = if (covering == null && period.contains(prevDayStr)) findApprovedGrantEndingOn(db, emp.id, prevDayStr) else null
                    val previous = if (covering == null && ended == null && period.contains(prevDayStr)) {
                        getDailyRecordInternal(db, emp.id, prevDayStr)
                    } else null
                    val plan = DailyRolloverRules.decide(
                        statusIds = statusIds,
                        covering = covering?.let { RolloverGrant(it.id, it.grantType, it.reason) },
                        endedYesterday = ended,
                        previous = previous?.let { RolloverPrevious(it.statusId, it.pendingOriginType, it.reason, it.sourceType, it.grantId) }
                    ) ?: continue // no approved previous status: report as an integrity gap, never invent presence

                    // Historical custom status IDs are carried forward even when the
                    // definition was archived; archiving forbids *new approval*, not
                    // continuity of an already approved state.
                    if (insertDailyAttendanceRow(
                            db, emp.id, dayStr, plan.statusId, plan.sourceType,
                            plan.grantId, plan.pendingOriginType, plan.reason,
                            null,
                            if (plan.sourceType == "smart_pending") "النظام (الحالة الذكية)" else "النظام (ترحيل تلقائي)",
                            now
                        )) {
                        createdCount++
                    } else {
                        // The transaction already checked that this day is absent. An ignored
                        // insert here is an error, not a successful/idempotent rollover.
                        throw DomainException("تعذر حفظ سجل الترحيل بتاريخ $dayStr؛ تم التراجع عن العملية")
                    }
                }
                day = day.plusDays(1)
            }

            // Idempotent metadata update; never allow a historical request to rewind it.
            val watermarkResult = db.insertWithOnConflict(
                "system_meta", null,
                ContentValues().apply {
                    put("meta_key", "last_rollover_date")
                    put("meta_value", DateUtils.formatDate(endDate))
                }, SQLiteDatabase.CONFLICT_REPLACE
            )
            if (watermarkResult == -1L) throw DomainException("تعذر حفظ مؤشر الترحيل؛ تم التراجع عن العملية")
            if (createdCount > 0) {
                insertAuditLog(
                    db, "ترحيل يومي تلقائي", null, "حتى ${DateUtils.formatDate(endDate)}",
                    "-", "تم إنشاء $createdCount سجل يومي تلقائياً"
                )
            }
            db.setTransactionSuccessful()
        } finally {
            endAuditedTransaction(db)
        }
        return createdCount
    }

    // =========================================================================
    // 4. HOME SCREEN DATA (Section 4 — Read-Only)
    // =========================================================================

    override fun getHomeData(dateStr: String): Pair<List<HomeSummaryCard>, List<HomeEmployeeRow>> {
        val actor = requireActiveSession()
        if (!DateUtils.isValidIsoDate(dateStr) || dateStr > DateUtils.todayStr()) throw DomainException("تاريخ الرئيسية غير صالح")
        runAutoRolloverIfNeeded()

        val db = dbHelper.readableDatabase
        db.beginTransaction()
        try {
        verifyTransactionActor(db, actor)
        val statuses = getAllStatusesInternal(db, includeArchived = true).associateBy { it.id }
        val rows = readHomeRows(db, dateStr, statuses)

        val countsByStatus = mutableMapOf<String, Int>()
        for (row in rows) {
            val id = row.status?.id ?: continue
            countsByStatus[id] = (countsByStatus[id] ?: 0) + 1
        }
        val cards = mutableListOf<HomeSummaryCard>()

        // 1. Total active force (includes employees awaiting reconciliation).
        cards.add(
            HomeSummaryCard(
                key = "total",
                title = "عدد القوة",
                symbol = "القوة",
                count = rows.size,
                bgColorHex = "#0F2D4A",
                textColorHex = "#FFFFFF"
            )
        )

        // 2. Core + active custom statuses (excluding pending which is shown conditionally)
        val orderedStatuses = statuses.values
            .filter { !it.isSmartPending && (!it.isArchived || (countsByStatus[it.id] ?: 0) > 0) }
            .sortedBy { it.sortOrder }

        for (st in orderedStatuses) {
            cards.add(
                HomeSummaryCard(
                    key = st.id,
                    title = st.name,
                    symbol = st.symbol,
                    count = countsByStatus[st.id] ?: 0,
                    bgColorHex = st.colorHex,
                    textColorHex = st.textColorHex
                )
            )
        }

        // 3. Smart Pending (?) card — shown when any employee is pending confirmation
        val pendingCount = countsByStatus[AlTamamDbHelper.STATUS_PENDING_ID] ?: 0
        if (pendingCount > 0) {
            cards.add(
                HomeSummaryCard(
                    key = AlTamamDbHelper.STATUS_PENDING_ID,
                    title = "بانتظار التأكيد (؟)",
                    symbol = "؟",
                    count = pendingCount,
                    bgColorHex = "#000000",
                    textColorHex = "#FFFFFF",
                    isSmartPending = true
                )
            )
        }

        // Missing/unknown daily rows are NOT attendance statuses and must not be counted as cards.
        // The home screen displays an explicit integrity warning instead of faking reconciliation.
        verifyTransactionActor(db, actor)
        db.setTransactionSuccessful()
        return cards to rows
        } finally { db.endTransaction() }
    }

    /**
     * All active employees whose eligible date lacks an actual approved daily record.
     * The gap is not a status and is never counted as absence or presence.
     */
    override fun getAttendanceGapsForDate(dateStr: String): List<Employee> {
        val actor = requireActiveSession()
        if (!DateUtils.isValidIsoDate(dateStr)) throw DomainException("تاريخ غير صالح")
        val db = dbHelper.readableDatabase
        val result = mutableListOf<Employee>()
        db.rawQuery("""
            SELECT e.*, s.name AS shift_name
            FROM employees e JOIN shifts s ON s.id = e.shift_id
            WHERE e.is_active = 1 AND EXISTS (SELECT 1 FROM employee_membership_periods p WHERE p.employee_id=e.id AND p.start_date<=? AND (p.end_date IS NULL OR p.end_date>=?))
              AND NOT EXISTS (SELECT 1 FROM daily_attendance d
                  WHERE d.employee_id = e.id AND d.attendance_date = ?)
            ORDER BY e.employee_code
        """.trimIndent(), arrayOf(dateStr, dateStr, dateStr)).use { c ->
            while (c.moveToNext()) result.add(cursorToEmployee(c))
        }
        verifyTransactionActor(db, actor)
        return result
    }

    // =========================================================================
    // 5. MONTHLY ROSTER (Section 5 — Read-Only with Historical Snapshots)
    // =========================================================================

    override fun getMonthlyRoster(
        yearMonth: YearMonth,
        shiftIdFilter: String?,
        searchQuery: String,
        employeeIdFilter: String?
    ): List<MonthlyEmployeeRow> = readMonthlyRoster(yearMonth, shiftIdFilter, searchQuery, employeeIdFilter, null, 0).rows

    override fun getMonthlyRosterPage(yearMonth: YearMonth, shiftIdFilter: String?, searchQuery: String, page: Int, pageSize: Int): MonthlyRosterPage {
        require(pageSize in 1..50)
        return readMonthlyRoster(yearMonth, shiftIdFilter, searchQuery, null, page, pageSize)
    }

    private fun readMonthlyRoster(yearMonth: YearMonth, shiftIdFilter: String?, searchQuery: String,
                                  employeeIdFilter: String?, requestedPage: Int?, pageSize: Int): MonthlyRosterPage {
        val actor = requireActiveSession()
        if (yearMonth == YearMonth.from(DateUtils.today())) {
            runAutoRolloverIfNeeded()
        }

        val db = dbHelper.readableDatabase
        db.beginTransaction()
        try {
        verifyTransactionActor(db, actor)
        val startDate = DateUtils.formatDate(yearMonth.atDay(1))
        val endDate = DateUtils.formatDate(yearMonth.atEndOfMonth())
        val todayStr = DateUtils.todayStr()
        val snapshotDate = if (endDate > todayStr) todayStr else endDate

        val statusMap = getAllStatusesInternal(db, includeArchived = true).associateBy { it.id }
        val shiftMap = getAllShiftsInternal(db, includeEmptyUnassigned = true).associateBy { it.id }

        // Include employees who were active at any point during this month (even if removed later!)
        val employees = mutableListOf<Employee>()
        db.rawQuery(
            """
            SELECT e.*, s.name AS shift_name
            FROM employees e
            JOIN shifts s ON s.id = e.shift_id
            WHERE EXISTS (SELECT 1 FROM employee_membership_periods p WHERE p.employee_id=e.id AND p.start_date<=? AND (p.end_date IS NULL OR p.end_date>=?))
              ${employeeIdFilter?.let { "AND e.id = ?" }.orEmpty()}
            ORDER BY CAST(e.employee_code AS INTEGER) ASC, e.employee_code ASC
            """.trimIndent(),
            arrayOf(endDate, startDate) + listOfNotNull(employeeIdFilter)
        ).use { c ->
            while (c.moveToNext()) employees.add(cursorToEmployee(c))
        }

        val queryClean = searchQuery.trim().lowercase()
        val result = mutableListOf<MonthlyEmployeeRow>()
        // Resolve historical eligibility and order before selecting the page.
        data class Candidate(val employee: Employee, val snapshot: Employee, val projection: com.altamam.app.util.MonthlyShiftProjection)
        val candidates = mutableListOf<Candidate>()

        val history = MonthlyIdentityHistory.load(db, employees.map { it.id }, startDate, endDate,
            historyStart = minOf(startDate, snapshotDate))
        for (emp in employees) {
            val shiftProjection = MonthlyShiftPolicy.project(
                yearMonth, emp.joinedDate, emp.removedDate, history.shiftsFor(emp.id, shiftMap), shiftIdFilter, history.periodsFor(emp.id)
            )
            // A transferred employee belongs in each shift's filtered month only when
            // at least one eligible day was actually spent in that shift.
            if (shiftProjection.includedDays.isEmpty()) continue
            // For a filtered shift, display name/rank/administrative number as of the
            // last included day in that shift, not a later day worked in another shift.
            val identityDate = if (shiftIdFilter != null) {
                minOf(snapshotDate, DateUtils.formatDate(yearMonth.atDay(shiftProjection.includedDays.last())))
            } else snapshotDate
            val snap = history.snapshot(emp, identityDate, shiftMap)
            if (queryClean.isNotEmpty() &&
                !snap.fullName.lowercase().contains(queryClean) &&
                !snap.employeeCode.lowercase().contains(queryClean)
            ) {
                continue
            }

            candidates.add(Candidate(emp, snap, shiftProjection))
        }
        val ordered = candidates.sortedWith(compareBy<Candidate> { it.snapshot.employeeCode.toLongOrNull() ?: 0L }
            .thenBy { it.snapshot.employeeCode }.thenBy { it.employee.id })
        val total = ordered.size
        val page = if (requestedPage == null) 0 else requestedPage.coerceIn(0, (total - 1).coerceAtLeast(0) / pageSize)
        val selected = if (requestedPage == null) ordered else ordered.drop(page * pageSize).take(pageSize)
        val attendanceByEmployee = if (requestedPage == null) loadMonthlyAttendance(db, startDate, endDate, employeeIdFilter)
            else loadMonthlyAttendancePage(db, startDate, endDate, selected.map { it.employee.id })
        val statusKeys = mutableSetOf<Pair<String, String>>()
        for ((emp, _, projection) in selected) {
            for (rec in attendanceByEmployee[emp.id].orEmpty()) {
                if (DateUtils.parseDate(rec.attendanceDate).dayOfMonth in projection.includedDays && rec.statusId in statusMap) {
                    statusKeys.add(rec.statusId to rec.attendanceDate)
                }
            }
        }
        val statusByDate = loadHistoricalStatusPairs(db, statusMap, statusKeys)
        for ((emp, snap, shiftProjection) in selected) {
            val dayStatuses = mutableMapOf<Int, AttendanceStatus>()
            val dayRecords = mutableMapOf<Int, DailyAttendance>()
            for (rec in attendanceByEmployee[emp.id].orEmpty()) {
                val dayNum = DateUtils.parseDate(rec.attendanceDate).dayOfMonth
                if (dayNum !in shiftProjection.includedDays) continue
                val st = statusMap[rec.statusId]?.let { current ->
                    statusByDate[rec.statusId to rec.attendanceDate] ?: current
                }
                if (st != null) {
                    dayStatuses[dayNum] = st
                    dayRecords[dayNum] = rec
                }
            }

            result.add(
                MonthlyEmployeeRow(
                    employeeId = emp.id,
                    employeeCode = snap.employeeCode,
                    rank = snap.rank,
                    fullName = snap.fullName,
                    shiftId = shiftIdFilter ?: snap.shiftId,
                    shiftName = shiftProjection.displayShiftName,
                    joinedDate = emp.joinedDate,
                    removedDate = emp.removedDate,
                    dayStatuses = dayStatuses,
                    dayRecords = dayRecords,
                    missingEligibleDays = shiftProjection.includedDays.filter { dayNum ->
                        val date = DateUtils.formatDate(yearMonth.atDay(dayNum))
                        date <= todayStr && !dayRecords.containsKey(dayNum)
                    }.toSet(),
                    outsideSelectedShiftDays = shiftProjection.outsideSelectedShiftDays,
                    futureUnrecordedDays = shiftProjection.includedDays.filter { dayNum ->
                        DateUtils.formatDate(yearMonth.atDay(dayNum)) > todayStr && !dayRecords.containsKey(dayNum)
                    }.toSet()
                )
            )
        }
        verifyTransactionActor(db, actor)
        db.setTransactionSuccessful()
        return MonthlyRosterPage(page, total, result)
        } finally { db.endTransaction() }
    }

    // =========================================================================
    // 6. DAILY ATTENDANCE & GROUP LEAVE APPROVAL (Sections 6.1 & 18)
    // =========================================================================

    /** Preview approved-grant conflicts before confirmation. This is only a preview;
     * the approval transaction MUST validate the same conflicts once again.
     */
    override fun previewDailyApprovalConflicts(
        employeeIds: List<String>, statusId: String,
        startDateStr: String, endDateStr: String,
        leaveScopeShiftId: String?
    ): List<String> {
        requireActiveSession()
        if (!DateUtils.isValidIsoDate(startDateStr) || !DateUtils.isValidIsoDate(endDateStr)) {
            throw DomainException("صيغة التاريخ غير صحيحة")
        }
        val db = dbHelper.readableDatabase
        val status = getStatusByIdInternal(db, statusId)
            ?: throw DomainException("الحالة المحددة غير موجودة")
        if (status.isArchived || status.isSmartPending) throw DomainException("الحالة غير قابلة للاعتماد")
        val interval = statusId == AlTamamDbHelper.STATUS_LEAVE_ID ||
            statusId == AlTamamDbHelper.STATUS_PERMISSION_ID
        val start = DateUtils.parseDate(startDateStr)
        val end = if (interval) DateUtils.parseDate(endDateStr) else start
        if (end.isBefore(start)) throw DomainException("تاريخ النهاية يسبق البداية")
        val ids = if (statusId == AlTamamDbHelper.STATUS_LEAVE_ID && !leaveScopeShiftId.isNullOrBlank()) {
            readActiveShiftEmployees(db, leaveScopeShiftId).map { it.id }
        } else employeeIds.distinct()
        if (ids.isEmpty()) throw DomainException("لم يتم تحديد أفراد للاعتماد")
        if (interval) validateGrantPilotLimits(start, end, ids.size)
        val result = mutableListOf<String>()
        for (chunk in ids.chunked(400)) {
            val bind = chunk.joinToString(",") { "?" }
            val args = chunk.toTypedArray() + arrayOf(DateUtils.formatDate(end), DateUtils.formatDate(start))
            db.rawQuery(
                """SELECT e.full_name, g.grant_type, g.start_date, g.end_date
                   FROM effective_grant_members m
                   JOIN leave_permission_grants g ON g.id = m.grant_id
                   JOIN employees e ON e.id = m.employee_id
                   WHERE m.employee_id IN ($bind) AND m.period_end IS NULL AND g.start_date <= ? AND g.end_date >= ?
                   ORDER BY e.full_name, g.start_date""".trimIndent(), args
            ).use { c ->
                while (c.moveToNext()) {
                    val type = if (c.getString(1) == "leave") "إجازة" else "إذن"
                    result.add("${c.getString(0)}: $type معتمدة مسبقا من ${c.getString(2)} إلى ${c.getString(3)}")
                }
            }
        }
        return result
    }

    /** A preview of existing approved statuses that would be changed by this approval.
     * No data is modified during this query. A correction workflow remains necessary for
     * historical dates; the caller must explicitly show the replacement warning.
     */
    override fun previewDailyStatusReplacements(
        employeeIds: List<String>, statusId: String, startDateStr: String, endDateStr: String
    ): List<String> {
        requireActiveSession()
        val status = getStatusByIdInternal(dbHelper.readableDatabase, statusId)
            ?: throw DomainException("الحالة المحددة غير موجودة")
        val start = DateUtils.parseDate(startDateStr)
        val end = if (status.id == AlTamamDbHelper.STATUS_LEAVE_ID ||
            status.id == AlTamamDbHelper.STATUS_PERMISSION_ID) DateUtils.parseDate(endDateStr) else start
        if (end.isBefore(start)) throw DomainException("الفترة غير صحيحة")
        if (status.id == AlTamamDbHelper.STATUS_LEAVE_ID || status.id == AlTamamDbHelper.STATUS_PERMISSION_ID) {
            validateGrantPilotLimits(start, end, employeeIds.distinct().size)
        }
        val results = mutableListOf<String>()
        val db = dbHelper.readableDatabase
        for (batch in employeeIds.distinct().chunked(400)) {
            if (batch.isEmpty()) continue
            val marks = batch.joinToString(",") { "?" }
            val args = batch.toTypedArray() + arrayOf(DateUtils.formatDate(start), DateUtils.formatDate(end), status.id)
            db.rawQuery(
                """SELECT e.full_name, COUNT(*), MIN(d.attendance_date), MAX(d.attendance_date)
                   FROM daily_attendance d JOIN employees e ON e.id = d.employee_id
                   WHERE d.employee_id IN ($marks) AND d.attendance_date BETWEEN ? AND ?
                     AND d.status_id <> ?
                   GROUP BY d.employee_id, e.full_name ORDER BY e.full_name""".trimIndent(), args
            ).use { c ->
                while (c.moveToNext()) {
                    results.add("${c.getString(0)}: سيتغير ${c.getInt(1)} سجل من ${c.getString(2)} إلى ${c.getString(3)}")
                }
            }
        }
        return results
    }

    override fun previewDailyApproval(employeeIds: List<String>, statusId: String, startDateStr: String,
        endDateStr: String, reason: String, leaveScopeShiftId: String?, fullShiftId: String?): DailyApprovalPreview {
        val actor = requireActiveSession()
        val db = dbHelper.readableDatabase
        db.beginTransaction()
        try {
            verifyTransactionActor(db, actor)
            val previewToday = DateUtils.today()
            if (statusId == AlTamamDbHelper.STATUS_LEAVE_ID || statusId == AlTamamDbHelper.STATUS_PERMISSION_ID) {
                if (!DateUtils.isValidIsoDate(startDateStr) || !DateUtils.isValidIsoDate(endDateStr))
                    throw DomainException("فترة الاعتماد غير صحيحة")
                validateGrantPilotLimits(DateUtils.parseDate(startDateStr), DateUtils.parseDate(endDateStr), employeeIds.distinct().size)
            }
            val employeesById = readApprovalEmployees(db, employeeIds)
            val members = employeeIds.distinct().map {
                employeesById[it] ?: throw DomainException("الفرد غير موجود")
            }
            validateApprovalMembership(db, members, startDateStr, endDateStr)
            val conflicts = previewDailyApprovalConflicts(employeeIds, statusId, startDateStr, endDateStr, leaveScopeShiftId)
            val replacements = previewDailyStatusReplacements(employeeIds, statusId, startDateStr, endDateStr)
            val signature = dailyApprovalSignature(db, actor, employeeIds, statusId, startDateStr, endDateStr, reason, leaveScopeShiftId, previewToday, fullShiftId)
            val result = DailyApprovalPreview(conflicts, replacements, signature, members,
                getStatusByIdInternal(db, statusId) ?: throw DomainException("الحالة غير موجودة"))
            verifyTransactionActor(db, actor)
            if (DateUtils.today() != previewToday) throw DomainException("تغير التاريخ الرسمي؛ أعد المعاينة")
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }

    private fun validateGrantPilotLimits(start: LocalDate, end: LocalDate, memberCount: Int) {
        if (!DateUtils.isWithinGrantPilotLimits(start, end, memberCount))
            throw DomainException("تجاوزت العملية حدود الإجازة أو الإذن: 366 يوما و500 فرد و20000 سجل لكل عملية؛ راجع الفترة والأفراد")
    }

    private fun validateApprovalMembership(db: SQLiteDatabase, members: List<Employee>, start: String, end: String) {
        if (!DateUtils.isValidIsoDate(start) || !DateUtils.isValidIsoDate(end) || start > end)
            throw DomainException("فترة الاعتماد غير صحيحة")
        if (members.isEmpty()) throw DomainException("لم يتم تحديد أفراد للاعتماد")
        val eligibleIds = readApprovalEligibleIds(db, members.map { it.id }, start, end)
        for (employee in members) {
            if (!employee.isActive || employee.id !in eligibleIds) {
                throw DomainException("الفترة خارج خدمة الفرد ${employee.fullName}؛ عدّل الفترة أو الأفراد قبل الاعتماد")
            }
        }
    }

    private fun dailyApprovalSignature(db: SQLiteDatabase, actor: UserAccount, employeeIds: List<String>,
        statusId: String, start: String, end: String, reason: String, scope: String?, officialDate: LocalDate, fullShiftId: String?): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(value: String?) {
            val bytes = value?.toByteArray(Charsets.UTF_8)
            digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes?.size ?: -1).array())
            if (bytes != null) digest.update(bytes)
        }
        listOf("daily-approval-v3", officialDate.toString(), actor.id, actor.sessionId, actor.authVersion.toString(), statusId, start, end, reason.trim(), scope, fullShiftId).forEach(::add)
        add(getStatusByIdInternal(db, statusId)?.toString() ?: throw DomainException("الحالة غير موجودة"))
        if (scope != null && fullShiftId != null) throw DomainException("لا يمكن الجمع بين نطاقين للاعتماد")
        val selectedShift = fullShiftId ?: scope
        if (selectedShift != null) {
            add(getShiftByIdInternal(db, selectedShift)?.name ?: throw DomainException("الشفت غير موجود؛ أعد التحديد"))
            val actual = readActiveShiftEmployees(db, selectedShift).map { it.id }.toSet()
            if (actual != employeeIds.toSet()) throw DomainException("تغير أفراد الشفت؛ أعد المعاينة")
        }
        for (ids in employeeIds.distinct().sorted().chunked(400)) {
            val employeesById = readApprovalEmployees(db, ids)
            for (id in ids) {
                val employee = employeesById[id] ?: throw DomainException("الفرد غير موجود؛ أعد المعاينة")
                if (!employee.isActive) throw DomainException("أزيل أحد الأفراد؛ أعد المعاينة")
                add(employee.toString())
            }
            val marks = ids.joinToString(",") { "?" }
            val rangeEnd = if (statusId == AlTamamDbHelper.STATUS_LEAVE_ID || statusId == AlTamamDbHelper.STATUS_PERMISSION_ID) end else start
            db.rawQuery("""SELECT id, employee_id, attendance_date, version, status_id, source_type, grant_id,
                pending_origin_type, reason, approved_by_user_id, approved_at FROM daily_attendance
                WHERE employee_id IN ($marks) AND attendance_date BETWEEN ? AND ? ORDER BY employee_id, attendance_date""",
                ids.toTypedArray() + arrayOf(start, rangeEnd)).use { cursor ->
                while (cursor.moveToNext()) for (i in 0 until 11) add(if (cursor.isNull(i)) null else cursor.getString(i))
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    override fun approveDailyStatus(
        employeeIds: List<String>,
        statusId: String,
        startDateStr: String,
        endDateStr: String,
        reason: String,
        leaveScopeShiftId: String?, // null = individual; non-null = group shift leave
        expectedGroupEmployeeIds: List<String>?,
        expectedPreviewSignature: String,
        fullShiftId: String?
    ): Int {
        val actor = requireActiveSession()
        if (!DateUtils.isValidIsoDate(startDateStr) || !DateUtils.isValidIsoDate(endDateStr)) {
            throw DomainException("صيغة التاريخ غير صحيحة (المطلوب YYYY-MM-DD)")
        }
        val start = DateUtils.parseDate(startDateStr)
        val end = DateUtils.parseDate(endDateStr)
        if (end.isBefore(start)) {
            throw DomainException("تاريخ النهاية يجب أن يكون بعد أو يساوي تاريخ البداية")
        }

        val db = dbHelper.writableDatabase
        var affectedRecords = 0

        beginAuditedTransaction(db)
        try {
            verifyTransactionActor(db, actor)
            val commitToday = DateUtils.today()
            val status = getStatusByIdInternal(db, statusId)
                ?: throw DomainException("الحالة المحددة غير موجودة")
            if (status.isSmartPending) {
                throw DomainException("لا يمكن اعتماد الحالة الذكية (؟) يدوياً")
            }
            if (status.isArchived) throw DomainException("لا يمكن اعتماد حالة مؤرشفة")

            val isLeave = status.id == AlTamamDbHelper.STATUS_LEAVE_ID
            val isPermission = status.id == AlTamamDbHelper.STATUS_PERMISSION_ID
            // Bound even the date span before building a list of individual days.
            if (isLeave || isPermission) validateGrantPilotLimits(start, end, 1)
            val officialToday = commitToday
            // E07/E08: approval is not an alternative route for rewriting a closed month.
            // Ordinary daily statuses are for today; older recorded days require correction.
            if (!isLeave && !isPermission && start != officialToday) {
                throw DomainException("اعتماد الحضور اليومي لليوم الحالي فقط؛ استخدم الاستدراك للأيام السابقة")
            }
            val dates = if (isLeave || isPermission) DateUtils.datesBetweenInclusive(start, end) else listOf(start)
            for (day in dates) {
                if (day.isBefore(officialToday) && !DateUtils.isWithinStandardCorrectionWindow(day, officialToday)) {
                    throw DomainException("الفترة تشمل يوما أقدم من نافذة الاستدراك: $day؛ الشهر المغلق لا يعدل من التمام اليومي")
                }
            }

            // Resolve target employees: if group shift leave, freeze current active members of that shift! (Section 18)
            val targetEmployees: List<Employee> = if (isLeave && !leaveScopeShiftId.isNullOrBlank()) {
                readActiveShiftEmployees(db, leaveScopeShiftId)
            } else {
                val employeesById = readApprovalEmployees(db, employeeIds)
                employeeIds.distinct().mapNotNull { employeesById[it] }.filter { it.isActive }
            }

            if (targetEmployees.isEmpty()) {
                throw DomainException("لم يتم تحديد أي موظف نشط لتنفيذ العملية")
            }
            if (!isLeave || leaveScopeShiftId.isNullOrBlank()) {
                if (targetEmployees.size != employeeIds.distinct().size) {
                    throw DomainException("تغيرت قائمة الأفراد المحددين أو أزيل أحدهم من القوة؛ أعد التحديد")
                }
            }

            // Group leave must use the actual frozen roster, not the submitted count.
            if (isLeave || isPermission) validateGrantPilotLimits(start, end, targetEmployees.size)
            if (expectedPreviewSignature.isBlank() || dailyApprovalSignature(db, actor, employeeIds, statusId,
                    startDateStr, endDateStr, reason, leaveScopeShiftId, commitToday, fullShiftId) != expectedPreviewSignature) {
                throw DomainException("تغيرت بيانات التمام منذ المعاينة؛ أعد المعاينة قبل الاعتماد")
            }
            validateApprovalMembership(db, targetEmployees, startDateStr, if (isLeave || isPermission) endDateStr else startDateStr)
            // Recheck the official date and historical rows under the same transaction.
            // Future approved grants remain allowed; backdated replacements do not.
            if (!isLeave && !isPermission && start != commitToday) {
                throw DomainException("تغير التاريخ الرسمي؛ أعد فتح التمام اليومي ثم أكد العملية")
            }
            val latestEmployees = readApprovalEmployees(db, targetEmployees.map { it.id })
            for (emp in targetEmployees) {
                val latest = latestEmployees[emp.id]
                    ?: throw DomainException("الفرد غير موجود؛ أعد المعاينة")
                if (!latest.isActive || latest.version != emp.version) {
                    throw DomainException("تغيرت بيانات أحد الأفراد؛ أعد المعاينة قبل الاعتماد")
                }
            }
            val commitStatus = getStatusByIdInternal(db, status.id)
            if (commitStatus == null || commitStatus.isArchived || commitStatus.isSmartPending) {
                throw DomainException("تغيرت الحالة المختارة؛ أعد المعاينة قبل الاعتماد")
            }
            for (day in dates) {
                if (day.isBefore(commitToday) && !DateUtils.isWithinStandardCorrectionWindow(day, commitToday)) {
                    throw DomainException("انتهت نافذة اعتماد التاريخ $day؛ الأشهر المغلقة للقراءة والتصدير فقط")
                }
            }
            val effectiveEnd = DateUtils.formatDate(dates.last())
            val targetIds = targetEmployees.map { it.id }
            val historicalDates = readApprovalHistoricalDates(db, targetIds, startDateStr,
                minOf(effectiveEnd, DateUtils.formatDate(commitToday.minusDays(1))))
            for (emp in targetEmployees) {
                val day = historicalDates[emp.id] ?: continue
                throw DomainException("يوجد سجل مؤرخ للفرد ${emp.fullName} بتاريخ $day؛ تعديله يتم حصريا من شاشة الاستدراك")
            }
            if (isLeave && !leaveScopeShiftId.isNullOrBlank()) {
                // Re-resolve within the write transaction so the approved roster cannot diverge
                // from the exact names/count previously shown to the user.
                val latestIds = readActiveShiftEmployees(db, leaveScopeShiftId).map { it.id }.toSet()
                val previewIds = expectedGroupEmployeeIds?.toSet()
                    ?: throw DomainException("يلزم عرض أسماء الإجازة الجماعية والموافقة عليها قبل الاعتماد")
                if (previewIds.size != expectedGroupEmployeeIds.size || latestIds != previewIds || targetIds.toSet() != previewIds) {
                    throw DomainException("تغير أفراد الشفت منذ المعاينة. أعد فتح المعاينة واعتمد الأسماء الجديدة")
                }
            }
            if (actor.role == UserRole.SUPERVISOR && isLeave && actor.linkedEmployeeId?.let { it in targetIds } == true)
                throw DomainException("إجازة المشرف نفسه تعتمد من الإدارة أو الإدارة العامة")
            // A supervisor cannot replace an approved leave, even if a legacy row has lost its grant link.
            if (actor.role == UserRole.SUPERVISOR && hasApprovalExistingLeave(db, targetIds, startDateStr, effectiveEnd)) {
                throw DomainException("لا يحق للمشرف تعديل إجازة معتمدة")
            }
            // Recheck actual overlaps within this write transaction for every target.
            val conflictDates = readApprovalGrantConflictDates(db, targetIds, startDateStr, effectiveEnd)
            for (emp in targetEmployees) {
                val dStr = conflictDates[emp.id] ?: continue
                if (!isLeave && !isPermission) {
                    throw DomainException("تعارض مع إجازة أو إذن معتمد للفرد ${emp.fullName}؛ استخدم مسار الاستدراك المخوّل")
                }
                val existingGrant = findGrantCovering(db, emp.id, dStr)
                    ?: throw DomainException("تغيرت بيانات الإجازة أو الإذن؛ أعد المعاينة")
                throw DomainException(
                    "يوجد تعارض: الموظف (${emp.fullName}) لديه ${if (existingGrant.grantType == "leave") "إجازة" else "إذن"} معتمدة مسبقاً بتاريخ $dStr"
                )
            }
            val now = DateUtils.nowEventTimestamp()
            var grantId: String? = null
            if (isLeave || isPermission) {
                grantId = UUID.randomUUID().toString()
                val scopeType = if (isLeave && !leaveScopeShiftId.isNullOrBlank()) "shift_group" else "individual"
                val shiftSnapName = if (leaveScopeShiftId != null) {
                    getShiftByIdInternal(db, leaveScopeShiftId)?.name
                } else null

                db.insertOrThrow("leave_permission_grants", null, ContentValues().apply {
                    put("id", grantId)
                    put("grant_type", if (isLeave) "leave" else "permission")
                    put("scope_type", scopeType)
                    if (leaveScopeShiftId != null) put("source_shift_id", leaveScopeShiftId)
                    if (shiftSnapName != null) put("source_shift_name_snapshot", shiftSnapName)
                    put("start_date", startDateStr)
                    put("end_date", endDateStr)
                    put("reason", reason.trim())
                    put("created_by_user_id", actor.id)
                    put("created_at", now)
                })

                // Freeze exact member roster for Section 18 immutability
                for (emp in targetEmployees) {
                    db.insertOrThrow("leave_permission_members", null, ContentValues().apply {
                        put("grant_id", grantId)
                        put("employee_id", emp.id)
                    })
                }
            }

            for (emp in targetEmployees) {
                for (d in dates) {
                    val dStr = DateUtils.formatDate(d)
                    val prior = getDailyRecordInternal(db, emp.id, dStr)
                    upsertDailyAttendanceRow(
                        db = db,
                        employeeId = emp.id,
                        dateStr = dStr,
                        statusId = status.id,
                        sourceType = if (grantId != null) "grant_auto" else "manual",
                        grantId = grantId,
                        pendingOriginType = null,
                        reason = reason.trim().ifBlank { null },
                        approvedByUserId = actor.id,
                        approvedByName = actor.fullName,
                        approvedAt = now
                    )
                    insertAuditLog(db, "تغيير سجل التمام", actor, "${emp.fullName} (${emp.employeeCode}) | $dStr",
                        prior?.let { "الحالة: ${it.statusId} | المصدر: ${it.sourceType} | الإجازة/الإذن: ${it.grantId ?: "-"} | السبب: ${it.reason ?: "-"} | النسخة: ${it.version}" } ?: "لا يوجد سجل سابق",
                        "الحالة: ${status.id} | الإجازة/الإذن: ${grantId ?: "-"} | السبب: ${reason.trim().ifBlank { "-" }}")
                    affectedRecords++
                }
            }

            if (grantId != null) {
                // Seal grant + exact member snapshot atomically with approved daily records.
                val sealedCount = db.update("leave_permission_grants", ContentValues().apply { put("is_frozen", 1) },
                    "id = ? AND is_frozen = 0", arrayOf(grantId))
                if (sealedCount != 1) throw DomainException("تعذر تثبيت مستفيدي الإجازة أو الإذن؛ ألغيت العملية")
            }

            val scopeLabel = if (isLeave && !leaveScopeShiftId.isNullOrBlank()) {
                "إجازة جماعية للشفت (${targetEmployees.size} فرداً)"
            } else {
                "${status.name} لعدد ${targetEmployees.size} فرد"
            }

            insertAuditLog(
                db,
                actionName = "اعتماد التمام اليومي",
                actor = actor,
                targetDisplay = scopeLabel,
                beforeDetails = "الفترة: $startDateStr إلى $endDateStr",
                afterDetails = "الحالة: ${status.name} | السجلات: $affectedRecords | السبب: ${reason.ifBlank { "-" }}"
            )
            verifyTransactionActor(db, actor)
            if (DateUtils.today() != commitToday) throw DomainException("تغير التاريخ الرسمي؛ أعد المعاينة")
            db.setTransactionSuccessful()
        } finally {
            endAuditedTransaction(db)
        }
        return affectedRecords
    }

    // =========================================================================
    // 7. PAST STATUS CORRECTION (استدراك حالة سابقة — Sections 6.1.ج & 10)
    // =========================================================================

    override fun previewQuickAttendance(input: QuickAttendanceInput): QuickAttendancePreview {
        val actor = requireActiveSession()
        val db = dbHelper.readableDatabase
        db.beginTransaction()
        try {
            verifyTransactionActor(db, actor)
            val result = buildQuickPreview(db, actor, input)
            verifyTransactionActor(db, actor)
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }

    private fun buildQuickPreview(db: SQLiteDatabase, actor: UserAccount, input: QuickAttendanceInput): QuickAttendancePreview {
        val statuses = getAllStatusesInternal(db, includeArchived = false)
        val parsed = com.altamam.app.util.QuickAttendanceParser.parse(input.text, statuses)
        val today = DateUtils.today()
        val date = parsed.date
        val day = DateUtils.parseDate(date)
        val withinWindow = DateUtils.isWithinStandardCorrectionWindow(day, today)
        val shiftMap = getAllShiftsInternal(db, includeEmptyUnassigned = true).associateBy { it.id }
        val people = listEmployeesForReporting(date, date).map { getEmployeeSnapshotAsOf(db, it.id, date, it, shiftMap) }
        val rows = parsed.entries.map { entry ->
            val options = com.altamam.app.util.QuickAttendanceParser.matchingStatuses(entry.statusLabel, statuses)
            val status = options.singleOrNull()
            val candidates = people.filter { com.altamam.app.util.QuickAttendanceParser.matchesName(entry.name, it.fullName) }
            val chosenId = input.selectedIds[entry.line]
            val selected = if (chosenId == null) candidates.singleOrNull() else candidates.firstOrNull { it.id == chosenId }
            val excluded = entry.line in input.excludedLines
            val base = QuickAttendanceRow(entry, status, candidates, selected, excluded, null, "")
            if (excluded) return@map base.copy(note = "مستبعد باختيار المستخدم")
            if (!withinWindow) return@map base.copy(issue = "التاريخ خارج نافذة الاستدراك المسموحة (اليوم والتسعة السابقة)")
            if (status == null) return@map base.copy(issue = if (options.isEmpty()) "الحالة غير مسجلة أو غير قابلة للاعتماد" else "عنوان الحالة يطابق أكثر من حالة")
            if (selected == null) return@map base.copy(issue = if (candidates.isEmpty()) "لا يوجد اسم مطابق ضمن القوة في هذا التاريخ" else "اختر الفرد الصحيح من المطابقات")
            val isGrant = status.id == AlTamamDbHelper.STATUS_LEAVE_ID || status.id == AlTamamDbHelper.STATUS_PERMISSION_ID
            val existing = getDailyRecordInternal(db, selected.id, date)
            val existingName = statuses.firstOrNull { it.id == existing?.statusId }?.name ?: "لا يوجد سجل أو حالة مؤرشفة"
            val grant = findGrantCovering(db, selected.id, date)
            if (grant != null) {
                if (existing?.statusId == status.id && existing.grantId == grant.id) return@map base.copy(alreadyApproved = true, note = "معتمد مسبقا ضمن إجازة أو إذن؛ لن يتغير")
                return@map base.copy(issue = "تعارض مع إجازة أو إذن معتمد؛ لن يتم استبداله")
            }
            if (isGrant && input.grants[entry.line] == null) return@map base.copy(issue = "حدد نهاية الفترة والسبب صراحة", grantRequired = true)
            val details = input.grants[entry.line]
            val end = if (isGrant) details!!.endDate else date
            val reason = if (isGrant) details!!.reason.trim() else "تمام سريع من نص ملصق"
            if (isGrant && (!DateUtils.isValidIsoDate(end) || end < date || reason.isBlank())) return@map base.copy(issue = "حدد نهاية صحيحة للفترة وسبب الإجازة أو الإذن", grantRequired = true)
            if (isGrant && !DateUtils.isWithinGrantPilotLimits(day, DateUtils.parseDate(end), 1)) return@map base.copy(issue = "الفترة خارج حدود الإجازة أو الإذن (366 يوما كحد أقصى)", grantRequired = true)
            try {
                if (day < today && !isGrant) {
                    val p = previewPastCorrectionImpact(selected.id, date, date, status.id, reason, false)
                    base.copy(note = "السابق: $existingName؛ استدراك، الأيام التلقائية المتأثرة: ${p.changedDerivedDays + p.filledMissingDays}، آخر تاريخ: ${p.lastAffectedDate ?: date}", signature = p.signature, correction = true)
                } else {
                    if (isGrant && day < today && DateUtils.datesBetweenInclusive(day, minOf(today.minusDays(1), DateUtils.parseDate(end))).any { getDailyRecordInternal(db, selected.id, it.toString()) != null }) throw DomainException("الفترة تشمل سجلا تاريخيا؛ استخدم المسار المعتمد لمعالجته")
                    val p = previewDailyApproval(listOf(selected.id), status.id, date, end, reason)
                    if (p.conflicts.isNotEmpty()) throw DomainException(p.conflicts.joinToString("؛ "))
                    base.copy(note = "السابق: $existingName" + (if (isGrant) "؛ الفترة: $date إلى $end؛ السبب: $reason" else "") + (if (p.replacements.isEmpty()) "" else "؛ استبدال: ${p.replacements.joinToString("؛ ")}"), signature = p.signature, grantRequired = isGrant)
                }
            } catch (e: DomainException) { base.copy(issue = e.message ?: "تعذر اعتماد السطر", grantRequired = isGrant) }
        }
        val duplicates = rows.filter { !it.excluded && it.selected != null }.groupingBy { it.selected!!.id }.eachCount().filterValues { it > 1 }.keys
        val checked = rows.map { if (!it.excluded && it.selected?.id in duplicates) it.copy(issue = "الفرد مكرر؛ استبعد السطر الزائد أو اختر الفرد الصحيح", signature = null) else it }
        return QuickAttendancePreview(input, date, today.toString(), actor.id, actor.authVersion, parsed.warnings, checked, actor.sessionId)
    }

    override fun commitQuickAttendance(preview: QuickAttendancePreview): Int {
        val actor = requireActiveSession()
        val db = dbHelper.writableDatabase
        // Existing audited per-person operations keep all authorization and grant/correction checks.
        // The outer SQLite transaction rolls back all nested writes on any failure.
        db.beginTransaction()
        try {
            verifyTransactionActor(db, actor)
            val fresh = buildQuickPreview(db, actor, preview.input)
            if (fresh != preview || !fresh.canCommit) throw DomainException("تغيرت البيانات أو بقيت أسطر غير محسومة؛ أعد المعاينة")
            var count = 0
            for (row in fresh.ready) {
                verifyTransactionActor(db, actor)
                if (DateUtils.todayStr() != fresh.officialToday) throw DomainException("تغير التاريخ الرسمي؛ أعد المعاينة")
                val id = row.selected!!.id
                val status = row.status!!.id
                val details = fresh.input.grants[row.entry.line]
                val reason = if (row.grantRequired) details!!.reason.trim() else "تمام سريع من نص ملصق"
                count += if (row.correction) applyPastCorrection(id, fresh.date, fresh.date, status, reason, false, row.signature!!)
                    else approveDailyStatus(listOf(id), status, fresh.date, if (row.grantRequired) details!!.endDate else fresh.date, reason, null, null, row.signature!!)
            }
            verifyTransactionActor(db, actor)
            if (DateUtils.todayStr() != fresh.officialToday) throw DomainException("تغير التاريخ الرسمي؛ أعد المعاينة")
            db.setTransactionSuccessful()
            return count
        } finally { db.endTransaction() }
    }

    override fun getEmployeeAttendanceInRange(employeeId: String, startDate: String, endDate: String): List<Pair<DailyAttendance, AttendanceStatus>> {
        val actor = requireActiveSession()
        if (!DateUtils.isValidIsoDate(startDate) || !DateUtils.isValidIsoDate(endDate) || startDate > endDate) throw DomainException("فترة الحضور غير صالحة")
        val db = dbHelper.readableDatabase
        db.beginTransaction()
        try {
        verifyTransactionActor(db, actor)
        val result = readEmployeeAttendanceRange(db, employeeId, startDate, endDate)
        verifyTransactionActor(db, actor)
        db.setTransactionSuccessful()
        return result
        } finally { db.endTransaction() }
    }

    override fun previewPastCorrectionImpact(
        employeeId: String, startDateStr: String, endDateStr: String,
        newStatusId: String, reason: String,
        exceptionalClosedMonthOverride: Boolean
    ): CorrectionImpactPreview {
        val actor = requireActiveSession()
        val db = dbHelper.readableDatabase
        db.beginTransaction()
        try {
            verifyTransactionActor(db, actor)
            val today = DateUtils.today()
            val (emp, status, days) = preparedCorrection(employeeId, startDateStr,
                endDateStr, newStatusId, exceptionalClosedMonthOverride, db, today, actor, reason)
            val preview = correctionImpactPlan(db, actor, emp, status, days, today, reason, exceptionalClosedMonthOverride).preview
            verifyTransactionActor(db, actor)
            if (DateUtils.today() != today) throw DomainException("تغير التاريخ الرسمي؛ أعد معاينة الاستدراك")
            db.setTransactionSuccessful()
            return preview
        } finally { db.endTransaction() }
    }

    override fun applyPastCorrection(
        employeeId: String,
        startDateStr: String,
        endDateStr: String,
        newStatusId: String,
        reason: String,
        exceptionalClosedMonthOverride: Boolean,
        expectedPreviewSignature: String
    ): Int {
        val actor = requireActiveSession()
        val db = dbHelper.writableDatabase
        var updatedCount = 0
        beginAuditedTransaction(db)
        try {
            verifyTransactionActor(db, actor)
            val today = DateUtils.today()
            // Check role, month closure, grants and force membership inside the ACID boundary.
            val (emp, status, dates) = preparedCorrection(employeeId, startDateStr,
                endDateStr, newStatusId, exceptionalClosedMonthOverride, db, today, actor, reason)
            val impact = correctionImpactPlan(db, actor, emp, status, dates, today, reason, exceptionalClosedMonthOverride)
            if (expectedPreviewSignature.isBlank() || impact.preview.signature != expectedPreviewSignature) {
                throw DomainException("تغيرت السجلات منذ معاينة الاستدراك؛ راجعها ثم أكد العملية من جديد")
            }
            val statuses = getAllStatusesInternal(db, includeArchived = true).associateBy { it.id }
            val timestamp = DateUtils.nowEventTimestamp()
            val action = if (exceptionalClosedMonthOverride) "استدراك استثنائي لشهر مغلق" else "استدراك حالة سابقة"
            for (day in dates) {
                val d = DateUtils.formatDate(day)
                val old = getDailyRecordInternal(db, emp.id, d)
                upsertDailyAttendanceRow(db, emp.id, d, status.id,
                    if (exceptionalClosedMonthOverride) "exceptional_correction" else "correction",
                    null, null, reason.trim().ifEmpty { null }, actor.id, actor.fullName, timestamp)
                insertAuditLog(db, action, actor, "${emp.fullName} (${emp.employeeCode}) | $d",
                    "${statuses[old?.statusId]?.name ?: "بدون سجل"} | المصدر: ${old?.sourceType ?: "-"} | التاريخ: $d | السبب السابق: ${old?.reason ?: "-"} | المعتمد: ${old?.approvedByName ?: "-"}",
                    "${status.name} | التاريخ: $d | السبب: ${reason.trim().ifEmpty { "-" }}")
                updatedCount++
            }
            for (change in impact.derivedChanges) {
                val prior = change.original
                val inferred = change.replacement
                if (prior == null) {
                    val inserted = insertDailyAttendanceRow(db, emp.id, change.date,
                        inferred.statusId, inferred.sourceType, null, inferred.pendingOriginType,
                        inferred.reason, null, "النظام (إعادة احتساب)", timestamp)
                    if (!inserted) throw DomainException("تعذر استكمال اليوم ${change.date}؛ تم التراجع عن العملية")
                } else {
                    val values = ContentValues().apply {
                        put("status_id", inferred.statusId)
                        put("source_type", inferred.sourceType)
                        putNull("grant_id")
                        if (inferred.pendingOriginType != null) put("pending_origin_type", inferred.pendingOriginType) else putNull("pending_origin_type")
                        if (inferred.reason != null) put("reason", inferred.reason) else putNull("reason")
                        putNull("approved_by_user_id")
                        put("approved_by_name", "النظام (إعادة احتساب)")
                        put("approved_at", timestamp)
                        put("version", prior.version + 1)
                    }
                    if (db.update("daily_attendance", values,
                            "id = ? AND version = ?", arrayOf(prior.id, prior.version.toString())) != 1) {
                        throw DomainException("تغير سجل ${change.date} خلال إعادة الحساب؛ تم التراجع عن العملية")
                    }
                }
                insertAuditLog(db, "إعادة احتساب تلقائي بعد الاستدراك", actor,
                    "${emp.fullName} (${emp.employeeCode}) | ${change.date}",
                    "${statuses[prior?.statusId]?.name ?: "بدون سجل"} | المصدر: ${prior?.sourceType ?: "-"}",
                    "${statuses[inferred.statusId]?.name ?: inferred.statusId} | المصدر: ${inferred.sourceType} | السبب: استدراك $startDateStr إلى $endDateStr | توضيح: ${reason.trim().ifEmpty { "-" }}")
                updatedCount++
            }
            verifyTransactionActor(db, actor)
            if (DateUtils.today() != today) throw DomainException("تغير التاريخ الرسمي؛ أعد معاينة الاستدراك")
            db.setTransactionSuccessful()
        } finally {
            endAuditedTransaction(db)
        }
        return updatedCount
    }

    // =========================================================================
    // 8. PERSONNEL MANAGEMENT (Section 6.1.ب — History, Unique Code, Removal)
    // =========================================================================

    override fun listActiveEmployees(searchQuery: String, shiftId: String?): List<Employee> {
        requireActiveSession()
        val db = dbHelper.readableDatabase
        return filterActiveEmployees(db, searchQuery, shiftId)
    }

    override fun checkDuplicateFullName(fullName: String, excludeEmployeeId: String?): Boolean {
        requireActiveSession()
        val db = dbHelper.readableDatabase
        return readDuplicateFullName(db, fullName, excludeEmployeeId)
    }

    override fun addEmployee(
        employeeCode: String,
        rank: String,
        fullName: String,
        shiftId: String,
        joinedDate: String,
        duplicateNameConfirmed: Boolean
    ): Employee {
        val actor = requireActiveSession()
        val code = employeeCode.trim()
        val r = rank.trim()
        val name = fullName.trim()
        if (!DateUtils.isValidIsoDate(joinedDate)) throw DomainException("تاريخ الإدراج غير صالح")
        if (code.isEmpty() || r.isEmpty() || name.isEmpty() || shiftId.isBlank()) {
            throw DomainException("جميع الخانات إلزامية (الرقم ع، الرتبة، الاسم الرباعي، الشفت)")
        }
        if (!isFourPartName(name)) throw DomainException("يجب كتابة الاسم الرباعي (أربعة مقاطع اسم على الأقل)")

        val db = dbHelper.writableDatabase
        val id = UUID.randomUUID().toString()
        val now = DateUtils.nowEventTimestamp()

        beginAuditedTransaction(db)
        try {
            verifyTransactionActor(db, actor)
            // Strict uniqueness across both current and historical employee codes (Section 3.1)
            val codeExists = db.rawQuery(
                "SELECT 1 FROM employee_code_registry WHERE employee_code = ? UNION SELECT 1 FROM employees WHERE employee_code = ? LIMIT 1",
                arrayOf(code, code)
            ).use { it.moveToFirst() }
            if (codeExists) {
                throw DomainException("الرقم (ع) '$code' مستخدم مسبقاً في السجل الحالي أو التاريخي ولا يمكن تكراره")
            }

            val shift = getShiftByIdInternal(db, shiftId) ?: throw DomainException("الشفت المحدد غير موجود")
            if (!duplicateNameConfirmed && readDuplicateFullName(db, name, null)) {
                throw DomainException("يوجد فرد بالاسم نفسه؛ راجع التطابق وأكد الإضافة")
            }
            db.insertOrThrow("employees", null, ContentValues().apply {
                put("id", id)
                put("employee_code", code)
                put("rank", r)
                put("full_name", name)
                put("shift_id", shift.id)
                put("joined_date", joinedDate)
                put("is_active", 1)
                put("version", 1)
                put("created_at", now)
                put("updated_at", now)
            })
            db.insertOrThrow("employee_history", null, ContentValues().apply {
                put("id", UUID.randomUUID().toString())
                put("employee_id", id)
                put("effective_date", joinedDate)
                put("employee_code", code)
                put("full_name", name)
                put("rank", r)
                put("shift_id", shift.id)
                put("shift_name_snapshot", shift.name)
                put("changed_by_user_id", actor.id)
                put("changed_by_name", actor.fullName)
                put("created_at", now)
            })
            // Do NOT invent a present state on joining. Until approved it is an explicit coverage gap.
            insertAuditLog(
                db, "إضافة فرد للقوة", actor, "$name ($code)",
                "-", "الرتبة: $r | الشفت: ${shift.name} | تاريخ الإدراج: $joinedDate"
            )
            val result = getEmployeeByIdInternal(db, id) ?: throw DomainException("تعذر استرجاع بيانات الفرد")
            verifyTransactionActor(db, actor)
            db.setTransactionSuccessful()
            return result
        } finally {
            endAuditedTransaction(db)
        }
    }

    override fun updateEmployee(
        employeeId: String,
        expectedVersion: Int,
        newEmployeeCode: String,
        newRank: String,
        newFullName: String,
        newShiftId: String,
        effectiveDate: String,
        duplicateNameConfirmed: Boolean
    ): Employee {
        val actor = requireActiveSession()
        val code = newEmployeeCode.trim()
        val r = newRank.trim()
        val name = newFullName.trim()
        if (!DateUtils.isValidIsoDate(effectiveDate)) throw DomainException("تاريخ سريان التعديل غير صالح")
        if (code.isEmpty() || r.isEmpty() || name.isEmpty() || newShiftId.isBlank()) {
            throw DomainException("جميع الخانات إلزامية")
        }
        if (!isFourPartName(name)) throw DomainException("يجب كتابة الاسم الرباعي (أربعة مقاطع اسم على الأقل)")

        val db = dbHelper.writableDatabase
        val now = DateUtils.nowEventTimestamp()

        beginAuditedTransaction(db)
        try {
            verifyTransactionActor(db, actor)
            val newShift = getShiftByIdInternal(db, newShiftId) ?: throw DomainException("الشفت غير موجود")
            val live = getEmployeeByIdInternal(db, employeeId) ?: throw DomainException("الفرد غير موجود")
            if (!live.isActive || live.version != expectedVersion) throw DomainException("تغيرت بيانات الفرد؛ أعد المعاينة")
            if (code != live.employeeCode) {
                val codeConflict = db.rawQuery(
                    "SELECT 1 FROM employee_code_registry WHERE employee_code = ? AND employee_id != ? LIMIT 1",
                    arrayOf(code, employeeId)
                ).use { it.moveToFirst() }
                if (codeConflict) {
                    throw DomainException("الرقم (ع) '$code' مستخدم مسبقاً لموظف آخر")
                }
            }

            if (name != live.fullName && !duplicateNameConfirmed && readDuplicateFullName(db, name, employeeId)) {
                throw DomainException("يوجد فرد آخر بالاسم نفسه؛ راجع التطابق وأكد التعديل")
            }
            val latestHistoryDate = db.rawQuery(
                "SELECT MAX(effective_date) FROM employee_history WHERE employee_id=?", arrayOf(employeeId)
            ).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else live.joinedDate }
            if (membershipPeriods(db, employeeId).none { it.endDate == null && it.contains(effectiveDate) } || effectiveDate < latestHistoryDate || effectiveDate > DateUtils.todayStr()) {
                throw DomainException("تاريخ السريان يجب ألا يسبق آخر سجل تاريخي أو يتجاوز اليوم")
            }
            if (code != live.employeeCode) {
                // Reserve the target number for this same immutable employee before changing it.
                // The SQLite trigger then rejects bypasses that skip the lifetime registry.
                db.insertWithOnConflict(
                    "employee_code_registry", null, ContentValues().apply {
                        put("employee_code", code)
                        put("employee_id", employeeId)
                        put("registered_at", now)
                    }, SQLiteDatabase.CONFLICT_IGNORE
                )
            }
            val rowsUpdated = db.update(
                "employees",
                ContentValues().apply {
                    put("employee_code", code)
                    put("rank", r)
                    put("full_name", name)
                    put("shift_id", newShift.id)
                    if (newShift.id != AlTamamDbHelper.SHIFT_UNASSIGNED_ID) {
                        putNull("imported_unknown_shift_name")
                    }
                    put("version", live.version + 1)
                    put("updated_at", now)
                },
                "id = ? AND version = ? AND is_active = 1",
                arrayOf(employeeId, expectedVersion.toString())
            )
            if (rowsUpdated != 1) {
                throw DomainException("تعارض تعديل متزامن، يرجى إعادة المحاولة")
            }

            // Record immutable historical snapshot with effective date (Section 3.4 & 18)
            db.insertOrThrow("employee_history", null, ContentValues().apply {
                put("id", UUID.randomUUID().toString())
                put("employee_id", employeeId)
                put("effective_date", effectiveDate)
                put("employee_code", code)
                put("full_name", name)
                put("rank", r)
                put("shift_id", newShift.id)
                put("shift_name_snapshot", newShift.name)
                put("changed_by_user_id", actor.id)
                put("changed_by_name", actor.fullName)
                put("created_at", now)
            })

            insertAuditLog(
                db, "تعديل بيانات فرد", actor, "$name ($code)",
                "الرقم: ${live.employeeCode} | الرتبة: ${live.rank} | الاسم: ${live.fullName} | الشفت: ${live.shiftName}",
                "الرقم: $code | الرتبة: $r | الاسم: $name | الشفت: ${newShift.name} | سريان: $effectiveDate"
            )
            val result = getEmployeeByIdInternal(db, employeeId) ?: throw DomainException("تعذر استرجاع بيانات الفرد")
            verifyTransactionActor(db, actor)
            db.setTransactionSuccessful()
            return result
        } finally {
            endAuditedTransaction(db)
        }
    }

    /**
     * Logical removal from active force (Section 6.1.ب & 17.4):
     * - Preserves all historical attendance and closed months.
     * - Immediately disables any linked supervisor account!
     */
    override fun removeEmployeesFromForce(employeeIds: List<String>, expectedVersions: Map<String, Int>): Pair<Int, Int> {
        val actor = requireActiveSession()
        if (employeeIds.isEmpty()) throw DomainException("لم يتم تحديد أي موظف للإزالة")

        val db = dbHelper.writableDatabase
        val now = DateUtils.nowEventTimestamp()
        val todayStr = DateUtils.todayStr()
        var removedCount = 0
        var disabledSupervisors = 0

        beginAuditedTransaction(db)
        try {
            verifyTransactionActor(db, actor)
            if (expectedVersions.keys != employeeIds.toSet()) throw DomainException("قائمة الإزالة غير متسقة؛ أعد المعاينة")
            for (empId in employeeIds.distinct()) {
                val emp = getEmployeeByIdInternal(db, empId) ?: throw DomainException("الفرد غير موجود؛ أعد المعاينة")
                if (!emp.isActive || emp.version != expectedVersions[empId]) throw DomainException("تغيرت بيانات الفرد؛ ألغيت الإزالة بالكامل")

                val supCount = db.rawQuery(
                    "SELECT COUNT(*) FROM users WHERE linked_employee_id = ? AND role = 'supervisor' AND is_active = 1",
                    arrayOf(empId)
                ).use { c -> c.moveToFirst(); c.getInt(0) }

                val updated = db.update(
                    "employees",
                    ContentValues().apply {
                        put("is_active", 0)
                        put("removed_date", todayStr)
                        put("version", emp.version + 1)
                        put("updated_at", now)
                    },
                    "id = ? AND version = ? AND is_active = 1",
                    arrayOf(empId, emp.version.toString())
                )
                if (updated != 1) throw DomainException("تغيرت بيانات الفرد؛ ألغيت الإزالة بالكامل")
                removedCount++

                // DB trigger deactivates linked supervisors in this same transaction,
                // including writers that bypass the repository.
                disabledSupervisors += supCount

                insertAuditLog(
                    db, "إزالة من القوة", actor, "${emp.fullName} (${emp.employeeCode})",
                    "نشط ضمن القوة",
                    "مزال منطقياً بتاريخ $todayStr" + if (supCount > 0) " (تم تعطيل حساب المشرف المرتبط فوراً)" else ""
                )
            }
            // A linked employee removal can intentionally disable the actor.
            // Check session identity without undoing this intended database change.
            if (!sessionManager.matches(actor)) throw DomainException("تغيرت الجلسة؛ ألغيت الإزالة بالكامل")
            db.setTransactionSuccessful()
        } finally {
            endAuditedTransaction(db)
        }
        return removedCount to disabledSupervisors
    }

    override fun listRemovedEmployees(): List<Employee> {
        val actor = requireActiveSession()
        val db = dbHelper.readableDatabase
        db.beginTransaction()
        try {
            verifyTransactionActor(db, actor)
            val result = readRemovedEmployees(db)
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }

    override fun rejoinEmployee(employeeId: String, expectedVersion: Int): Employee {
        val actor = requireActiveSession()
        val db = dbHelper.writableDatabase
        beginAuditedTransaction(db)
        try {
            verifyTransactionActor(db,actor)
            val employee = getEmployeeByIdInternal(db,employeeId) ?: throw DomainException("الفرد غير موجود")
            val today = DateUtils.todayStr()
            val removed = employee.removedDate ?: throw DomainException("الفرد ليس موقوف العضوية")
            if (employee.isActive || employee.version != expectedVersion || today <= removed)
                throw DomainException("تغيرت البيانات أو لم يبدأ يوم جديد بعد الإزالة؛ أعد المحاولة")
            // Previously scheduled rows after removal remain evidence, but must never become valid on return.
            db.execSQL("INSERT INTO excluded_attendance SELECT * FROM daily_attendance WHERE employee_id=? AND attendance_date>?", arrayOf(employeeId,removed))
            val archived = db.delete("daily_attendance", "employee_id=? AND attendance_date>?", arrayOf(employeeId,removed))
            db.insertOrThrow("employee_membership_periods",null,ContentValues().apply {
                put("employee_id",employeeId); put("start_date",today)
            })
            val updated = db.update("employees",ContentValues().apply {
                put("is_active",1); putNull("removed_date"); put("version",employee.version+1); put("updated_at",DateUtils.nowEventTimestamp())
            },"id=? AND version=? AND is_active=0",arrayOf(employeeId,expectedVersion.toString()))
            if (updated!=1) throw DomainException("تغيرت بيانات الفرد؛ ألغيت العودة")
            // Snapshot the current shift label (it may have been renamed while the person was out).
            db.insertOrThrow("employee_history",null,ContentValues().apply {
                put("id",UUID.randomUUID().toString()); put("employee_id",employeeId); put("effective_date",today)
                put("employee_code",employee.employeeCode); put("rank",employee.rank); put("full_name",employee.fullName)
                put("shift_id",employee.shiftId); put("shift_name_snapshot",employee.shiftName)
                put("changed_by_user_id",actor.id); put("changed_by_name",actor.fullName); put("created_at",DateUtils.nowEventTimestamp())
            })
            insertAuditLog(db,"إعادة انضمام للقوة",actor,"${employee.fullName} (${employee.employeeCode})",
                "مزال منذ $removed", "عضوية جديدة من $today؛ حفظ $archived سجل سابق خارج العضوية؛ لا تفعيل تلقائي لحساب المشرف")
            val result = getEmployeeByIdInternal(db,employeeId) ?: throw DomainException("تعذر استرجاع بيانات الفرد")
            verifyTransactionActor(db, actor)
            db.setTransactionSuccessful()
            return result
        } finally { endAuditedTransaction(db) }
    }

    override fun getEmployeeProfile(employeeId: String): EmployeeProfileData {
        val actor = requireActiveSession()
        val db = dbHelper.readableDatabase
        db.beginTransaction()
        try {
        verifyTransactionActor(db, actor)
        val profile = readEmployeeProfile(db, employeeId)
        verifyTransactionActor(db, actor)
        db.setTransactionSuccessful()
        return profile
        } finally { db.endTransaction() }
    }

    // =========================================================================
    // 9. STATUSES & SHIFTS MANAGEMENT (Section 6.2)
    // =========================================================================

    override fun listStatuses(includeArchived: Boolean): List<AttendanceStatus> {
        requireActiveSession()
        return getAllStatusesInternal(dbHelper.readableDatabase, includeArchived)
    }

    override fun addCustomStatus(name: String, symbol: String, colorHex: String): AttendanceStatus {
        val actor = requireActiveSession()
        val n = name.trim()
        val sym = symbol.trim()
        val hex = colorHex.trim().uppercase()
        if (n.isEmpty() || sym.isEmpty()) throw DomainException("يرجى إدخال اسم الحالة ورمزها")
        if (!hex.matches(Regex("^#[0-9A-F]{6}$"))) throw DomainException("صيغة اللون يجب أن تكون مثل #6A1B9A")

        val db = dbHelper.writableDatabase
        val id = UUID.randomUUID().toString()
        beginAuditedTransaction(db)
        try {
            verifyTransactionActor(db, actor)
            val now = DateUtils.nowEventTimestamp()
            val effectiveDate = now.substring(0, 10)
            val dup = db.rawQuery(
                "SELECT 1 FROM statuses WHERE name = ? OR symbol = ? LIMIT 1",
                arrayOf(n, sym)
            ).use { it.moveToFirst() }
            if (dup) throw DomainException("اسم الحالة أو رمزها مستخدم مسبقاً")

            db.insertOrThrow("statuses", null, ContentValues().apply {
                put("id", id)
                put("code_key", "custom_${id.take(8)}")
                put("name", n)
                put("symbol", sym)
                put("color_hex", hex)
                put("text_color_hex", "#FFFFFF")
                put("is_system", 0)
                put("is_smart_pending", 0)
                put("is_archived", 0)
                put("sort_order", 50)
                put("created_at", now)
                put("updated_at", now)
            })
            db.insertOrThrow("status_definition_history", null, ContentValues().apply {
                put("id", UUID.randomUUID().toString())
                put("status_id", id)
                put("effective_date", effectiveDate)
                put("name", n)
                put("symbol", sym)
                put("color_hex", hex)
                put("text_color_hex", "#FFFFFF")
                put("created_at", now)
            })
            insertAuditLog(db, "إضافة حالة مخصصة", actor, "$n ($sym)", "-", "اللون: $hex")
            val created = getStatusByIdInternal(db, id)
                ?: throw DomainException("تعذر إعادة قراءة الحالة الجديدة؛ ألغيت العملية")
            verifyTransactionActor(db, actor)
            if (DateUtils.todayStr() != effectiveDate) throw DomainException("تغير التاريخ الرسمي أثناء حفظ الحالة؛ أعد المحاولة")
            db.setTransactionSuccessful()
            return created
        } finally { endAuditedTransaction(db) }
    }

    override fun updateCustomStatus(statusId: String, newName: String, newSymbol: String, newColorHex: String, expected: AttendanceStatus) {
        val actor = requireActiveSession()
        val db = dbHelper.writableDatabase
        val n = newName.trim()
        val sym = newSymbol.trim()
        val hex = newColorHex.trim().uppercase()
        if (n.isEmpty() || sym.isEmpty()) throw DomainException("الاسم والرمز إلزاميان")
        if (!hex.matches(Regex("^#[0-9A-F]{6}$"))) throw DomainException("صيغة اللون غير صالحة")

        beginAuditedTransaction(db)
        try {
            verifyTransactionActor(db, actor)
            val now = DateUtils.nowEventTimestamp()
            val effectiveDate = now.substring(0, 10)
            val st = getStatusByIdInternal(db, statusId) ?: throw DomainException("الحالة غير موجودة")
            if (st.isSystem || st.isSmartPending) {
                throw DomainException("الحالات الأساسية والذكية ثابتة ولا يمكن تعديلها")
            }
            if (st != expected) throw DomainException("تغيرت البيانات منذ فتح النموذج؛ أعد المعاينة")
            val dup = db.rawQuery(
                "SELECT 1 FROM statuses WHERE (name = ? OR symbol = ?) AND id != ? LIMIT 1",
                arrayOf(n, sym, statusId)
            ).use { it.moveToFirst() }
            if (dup) throw DomainException("اسم الحالة أو رمزها مستخدم لحالة أخرى")
            if (db.update(
                "statuses",
                ContentValues().apply {
                    put("name", n)
                    put("symbol", sym)
                    put("color_hex", hex)
                    put("updated_at", now)
                },
                "id = ?",
                arrayOf(statusId)
            ) != 1) throw DomainException("تعذر تعديل الحالة؛ ألغيت العملية")
            db.insertOrThrow("status_definition_history", null, ContentValues().apply {
                put("id", UUID.randomUUID().toString())
                put("status_id", statusId)
                put("effective_date", effectiveDate)
                put("name", n)
                put("symbol", sym)
                put("color_hex", hex)
                put("text_color_hex", st.textColorHex)
                put("created_at", now)
            })
            insertAuditLog(db, "تعديل حالة مخصصة", actor, n, "${st.name} (${st.symbol}) ${st.colorHex}", "$n ($sym) $hex")
            verifyTransactionActor(db, actor)
            if (DateUtils.todayStr() != effectiveDate) throw DomainException("تغير التاريخ الرسمي أثناء حفظ الحالة؛ أعد المحاولة")
            db.setTransactionSuccessful()
        } finally { endAuditedTransaction(db) }
    }

    override fun archiveOrDeleteCustomStatus(statusId: String, expected: AttendanceStatus): String {
        val actor = requireActiveSession()
        val db = dbHelper.writableDatabase
        beginAuditedTransaction(db)
        try {
            verifyTransactionActor(db, actor)
            val now = DateUtils.nowEventTimestamp()
            val st = getStatusByIdInternal(db, statusId) ?: throw DomainException("الحالة غير موجودة")
            if (st.isSystem || st.isSmartPending) {
                throw DomainException("لا يمكن حذف أو أرشفة الحالات الأساسية أو الحالة الذكية (؟)")
            }
            if (st != expected) throw DomainException("تغيرت البيانات منذ فتح النموذج؛ أعد المعاينة")
            val used = db.rawQuery("SELECT 1 FROM daily_attendance WHERE status_id = ? LIMIT 1", arrayOf(statusId)).use { it.moveToFirst() }
            if (db.update("statuses", ContentValues().apply {
                put("is_archived", 1)
                put("updated_at", now)
            }, "id = ?", arrayOf(statusId)) != 1) throw DomainException("تعذر أرشفة الحالة؛ ألغيت العملية")
            val result = if (used) {
                insertAuditLog(db, "أرشفة حالة مخصصة", actor, st.name, "نشطة", "مؤرشفة (مستخدمة في السجلات التاريخية)")
                "تمت أرشفة الحالة '${st.name}' حفاظاً على السجلات التاريخية"
            } else {
                insertAuditLog(db, "أرشفة حالة مخصصة", actor, st.name, "نشطة (غير مستخدمة)", "مؤرشفة مع تعريفها التاريخي")
                "تمت أرشفة الحالة '${st.name}' بنجاح"
            }
            verifyTransactionActor(db, actor)
            db.setTransactionSuccessful()
            return result
        } finally { endAuditedTransaction(db) }
    }

    override fun getStatusDefinitionHistory(statusId: String): List<StatusHistoryRecord> {
        requireActiveSession()
        val db = dbHelper.readableDatabase
        val list = mutableListOf<StatusHistoryRecord>()
        db.rawQuery(
            "SELECT * FROM status_definition_history WHERE status_id = ? ORDER BY effective_date DESC, created_at DESC",
            arrayOf(statusId)
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    StatusHistoryRecord(
                        id = c.getString(c.getColumnIndexOrThrow("id")),
                        statusId = c.getString(c.getColumnIndexOrThrow("status_id")),
                        effectiveDate = c.getString(c.getColumnIndexOrThrow("effective_date")),
                        name = c.getString(c.getColumnIndexOrThrow("name")),
                        symbol = c.getString(c.getColumnIndexOrThrow("symbol")),
                        colorHex = c.getString(c.getColumnIndexOrThrow("color_hex")),
                        createdAt = c.getString(c.getColumnIndexOrThrow("created_at"))
                    )
                )
            }
        }
        return list
    }

    override fun listShifts(includeEmptyUnassigned: Boolean): List<Shift> {
        requireActiveSession()
        return getAllShiftsInternal(dbHelper.readableDatabase, includeEmptyUnassigned)
    }

    override fun addShift(name: String): Shift {
        val actor = requireActiveSession()
        val n = name.trim()
        if (n.isEmpty()) throw DomainException("يرجى إدخال اسم الشفت")
        val db = dbHelper.writableDatabase
        return authenticatedWrite(db, actor) {
            // Keep the duplicate check and insertion in the same write transaction.
            val exists = db.rawQuery("SELECT 1 FROM shifts WHERE name = ? LIMIT 1", arrayOf(n)).use { it.moveToFirst() }
            if (exists) throw DomainException("يوجد شفت بهذا الاسم مسبقاً")
            val id = UUID.randomUUID().toString()
            val now = DateUtils.nowEventTimestamp()
            db.insertOrThrow("shifts", null, ContentValues().apply {
                put("id", id)
                put("name", n)
                put("is_default_unassigned", 0)
                put("created_at", now)
                put("updated_at", now)
            })
            insertAuditLog(db, "إضافة شفت", actor, n, "-", "شفت جديد")
            val created = getShiftByIdInternal(db, id)
                ?: throw DomainException("تعذر إعادة قراءة الشفت الجديد؛ ألغيت العملية")
            verifyTransactionActor(db, actor)
            created
        }
    }

    override fun renameShift(shiftId: String, newName: String, expectedName: String) {
        val actor = requireActiveSession()
        val n = newName.trim()
        if (n.isEmpty()) throw DomainException("يرجى إدخال اسم الشفت")
        val db = dbHelper.writableDatabase
        beginAuditedTransaction(db)
        try {
            verifyTransactionActor(db, actor)
            val now = DateUtils.nowEventTimestamp()
            val effectiveDate = now.substring(0, 10)
            val existing = getShiftByIdInternal(db, shiftId) ?: throw DomainException("الشفت غير موجود")
            if (existing.isDefaultUnassigned) throw DomainException("لا يمكن تعديل اسم الشفت الافتراضي 'غير محدد'")
            val dup = db.rawQuery("SELECT 1 FROM shifts WHERE name = ? AND id != ? LIMIT 1", arrayOf(n, shiftId)).use { it.moveToFirst() }
            if (dup) throw DomainException("اسم الشفت مستخدم مسبقاً")
            if (existing.name != expectedName) throw DomainException("تغيرت البيانات منذ فتح النموذج؛ أعد المعاينة")
            // Rename is effective today; previous employee snapshots retain the old shift name.
            val members = readActiveShiftEmployees(db, shiftId)
            for (emp in members) {
                // A rename changes the displayed employee snapshot; invalidate stale edit forms.
                if (db.update("employees", ContentValues().apply {
                    put("version", emp.version + 1)
                    put("updated_at", now)
                }, "id = ? AND version = ? AND is_active = 1", arrayOf(emp.id, emp.version.toString())) != 1)
                    throw DomainException("تغيرت بيانات فرد أثناء تعديل الشفت؛ ألغيت العملية")
                db.insertOrThrow("employee_history", null, ContentValues().apply {
                    put("id", UUID.randomUUID().toString())
                    put("employee_id", emp.id)
                    put("effective_date", maxOf(effectiveDate, emp.joinedDate))
                    put("employee_code", emp.employeeCode)
                    put("full_name", emp.fullName)
                    put("rank", emp.rank)
                    put("shift_id", shiftId)
                    put("shift_name_snapshot", n)
                    put("changed_by_user_id", actor.id)
                    put("changed_by_name", actor.fullName)
                    put("created_at", now)
                })
            }
            if (db.update(
                "shifts",
                ContentValues().apply {
                    put("name", n)
                    put("updated_at", now)
                },
                "id = ?",
                arrayOf(shiftId)
            ) != 1) throw DomainException("تعذر تعديل الشفت؛ ألغيت العملية")
            insertAuditLog(db, "تعديل اسم شفت", actor, n, existing.name, n)
            verifyTransactionActor(db, actor)
            if (DateUtils.todayStr() != effectiveDate) throw DomainException("تغير التاريخ الرسمي أثناء تعديل الشفت؛ أعد المحاولة")
            db.setTransactionSuccessful()
        } finally { endAuditedTransaction(db) }
    }

    // =========================================================================
    // 10. EXCEL IMPORT 2-STAGE PREVIEW & COMMIT (Section 6.3)
    // =========================================================================

    override fun previewExcelImport(rawRows: List<Pair<Int, List<String>>>): ImportPreviewResult {
        val actor = requireActiveSession()
        val db = dbHelper.readableDatabase
        db.beginTransaction()
        try {
        verifyTransactionActor(db, actor)

        val snapshot = readImportLookupSnapshot(db)
        val preview = planEmployeeImport(rawRows, snapshot.codes, snapshot.names, snapshot.shiftsByName,
            AlTamamDbHelper.SHIFT_UNASSIGNED_ID, ownerId = actor.id, authVersion = actor.authVersion, sessionId = actor.sessionId)
        verifyTransactionActor(db, actor)
        db.setTransactionSuccessful()
        return preview
        } finally { db.endTransaction() }
    }

    override fun commitExcelImport(preview: ImportPreviewResult): ImportCommitSummary {
        val actor = requireActiveSession()
        if (preview.validNewRows.isEmpty()) {
            throw DomainException("لا توجد سجلات صالحة للاستيراد")
        }

        val db = dbHelper.writableDatabase
        var imported = 0
        var unknownShiftCount = 0
        val details = mutableListOf<String>()
        val importRunId = UUID.randomUUID().toString()

        beginAuditedTransaction(db, importRunId)
        try {
            verifyTransactionActor(db, actor)
            val now = DateUtils.nowEventTimestamp()
            val todayStr = now.substring(0, 10)
            if (preview.previewOwnerId != actor.id || preview.previewAuthVersion != actor.authVersion || preview.previewSessionId != actor.sessionId)
                throw DomainException("تغير الحساب منذ معاينة الاستيراد؛ أعد المعاينة")
            val allRows = preview.validNewRows + preview.rejectedRows
            if (allRows.size != preview.totalRows || allRows.size > 20_000 ||
                allRows.any { it.excelRowNumber !in 1..1_048_576 } ||
                allRows.map { it.excelRowNumber }.distinct().size != allRows.size)
                throw DomainException("معاينة الاستيراد غير متسقة؛ أعد المعاينة")
            val codeCounts = allRows.filter { it.employeeCode.isNotBlank() }.groupingBy { it.employeeCode.trim() }.eachCount()
            if (preview.validNewRows.any { (codeCounts[it.employeeCode.trim()] ?: 0) > 1 })
                throw DomainException("تكرار رقم إداري داخل الدفعة؛ أعد المعاينة")
            db.insertOrThrow("import_runs", null, ContentValues().apply {
                put("id", importRunId)
                put("actor_user_id", actor.id)
                put("created_at", now)
                put("total_rows", preview.totalRows)
                put("imported_count", preview.validNewRows.size)
                put("rejected_count", preview.rejectedRows.size)
            })
            val lookup = readImportLookupSnapshot(db)
            val knownCodes = lookup.codes.toMutableSet()
            val knownNames = lookup.names.toMutableSet()
            val shiftsByName = lookup.shiftsByName
            val shiftsById = shiftsByName.values.associateBy { it.id }
            for (row in preview.validNewRows) {
                if (row.employeeCode.isBlank() || row.rank.isBlank() || !isFourPartName(row.fullName) || row.shiftName.isBlank() ||
                    listOf(row.employeeCode, row.rank, row.fullName, row.shiftName).any { it != it.trim() }) {
                    throw DomainException("بيانات غير صالحة في صف Excel رقم ${row.excelRowNumber}؛ ألغيت العملية دون تغيير البيانات")
                }
                // Re-check uniqueness inside transaction. Stale previews must never silently skip a collision.
                if (!knownCodes.add(row.employeeCode)) {
                    throw DomainException("تعارض جديد في صف ${row.excelRowNumber}: الرقم (ع) ${row.employeeCode} أصبح مستخدما؛ أعد المعاينة. لم يتم استيراد أي صف")
                }
                // A new name collision after preview needs explicit renewed consent.
                val newNameCollision = !knownNames.add(row.fullName)
                if (!row.duplicateNameWarning && newNameCollision) throw DomainException(
                    "تطابق اسم جديد في صف ${row.excelRowNumber}؛ أعد المعاينة للتأكد من أنه فرد مختلف"
                )

                val empId = UUID.randomUUID().toString()
                val targetShiftId = row.resolvedShiftId ?: AlTamamDbHelper.SHIFT_UNASSIGNED_ID
                val currentMatch = shiftsByName[row.shiftName.trim()]
                if ((currentMatch == null) != row.isUnknownShift ||
                    (currentMatch?.id ?: AlTamamDbHelper.SHIFT_UNASSIGNED_ID) != targetShiftId) {
                    throw DomainException("تغيرت الشفتات منذ معاينة صف ${row.excelRowNumber}؛ أعد المعاينة قبل الاستيراد")
                }
                if (row.isUnknownShift) unknownShiftCount++

                db.insertOrThrow("employees", null, ContentValues().apply {
                    put("id", empId)
                    put("employee_code", row.employeeCode)
                    put("rank", row.rank)
                    put("full_name", row.fullName)
                    put("shift_id", targetShiftId)
                    put("joined_date", todayStr)
                    put("is_active", 1)
                    if (row.isUnknownShift) put("imported_unknown_shift_name", row.shiftName)
                    put("version", 1)
                    put("created_at", now)
                    put("updated_at", now)
                })
                db.insertOrThrow("employee_history", null, ContentValues().apply {
                    put("id", UUID.randomUUID().toString())
                    put("employee_id", empId)
                    put("effective_date", todayStr)
                    put("employee_code", row.employeeCode)
                    put("full_name", row.fullName)
                    put("rank", row.rank)
                    put("shift_id", targetShiftId)
                    put("shift_name_snapshot", shiftsById[targetShiftId]?.name ?: "غير محدد")
                    put("changed_by_user_id", actor.id)
                    put("changed_by_name", actor.fullName)
                    put("created_at", now)
                })
                // Imported members have no assumed attendance; their first day is a reconciliation gap.
                imported++
                val outcome = if (row.isUnknownShift) "مستورد؛ الشفت الأصلي: ${row.shiftName}؛ أسند إلى غير محدد" else "مستورد"
                db.insertOrThrow("import_row_results", null, ContentValues().apply {
                    put("run_id", importRunId)
                    put("excel_row_number", row.excelRowNumber)
                    put("outcome", "imported")
                    put("employee_id", empId)
                    put("details", outcome)
                })
                insertAuditLog(db, "نتيجة صف استيراد Excel", actor, "دفعة $importRunId | صف ${row.excelRowNumber}",
                    "معرف الفرد: $empId | الرقم (ع): ${row.employeeCode}", outcome)
            }
            for (row in preview.rejectedRows) {
                val outcome = "صف ${row.excelRowNumber}: ${row.rejectionReason ?: "مستبعد في المعاينة"}"
                details.add(outcome)
                db.insertOrThrow("import_row_results", null, ContentValues().apply {
                    put("run_id", importRunId)
                    put("excel_row_number", row.excelRowNumber)
                    put("outcome", "rejected")
                    putNull("employee_id")
                    put("details", outcome)
                })
                insertAuditLog(db, "نتيجة صف استيراد Excel", actor, "دفعة $importRunId | صف ${row.excelRowNumber}", "-", "مرفوض: $outcome")
            }

            insertAuditLog(
                db, "استيراد كشف Excel", actor, "دفعة $importRunId | استيراد $imported فرداً",
                "إجمالي الصفوف: ${preview.totalRows}",
                "مستورد: $imported | مرفوض: ${preview.rejectedRows.size} | شفت غير محدد: $unknownShiftCount"
            )
            verifyTransactionActor(db, actor)
            if (DateUtils.todayStr() != todayStr)
                throw DomainException("تغير التاريخ الرسمي أثناء الاستيراد؛ أعد المعاينة والمحاولة")
            db.setTransactionSuccessful()
        } finally {
            endAuditedTransaction(db)
        }

        return ImportCommitSummary(
            importedCount = imported,
            rejectedCount = preview.rejectedRows.size,
            unknownShiftAssignedCount = unknownShiftCount,
            warningsCount = preview.warningRows.size,
            details = details
        )
    }

    // =========================================================================
    // 11. REPORTS ENGINE (Sections 6.4 & 15)
    // =========================================================================

    override fun listEmployeesForReporting(startDateStr: String, endDateStr: String): List<Employee> {
        val actor = requireActiveSession()
        if (!DateUtils.isValidIsoDate(startDateStr) || !DateUtils.isValidIsoDate(endDateStr) || startDateStr > endDateStr) {
            throw DomainException("فترة التقرير غير صحيحة")
        }
        val db = dbHelper.readableDatabase
        db.beginTransaction()
        try {
            verifyTransactionActor(db, actor)
            val employees = readEmployeesForReporting(db, startDateStr, endDateStr)
            verifyTransactionActor(db, actor)
            db.setTransactionSuccessful()
            return employees
        } finally { db.endTransaction() }
    }

    override fun generateReports(
        employeeIds: List<String>,
        startDateStr: String,
        endDateStr: String
    ): List<EmployeePeriodReport> {
        val actor = requireActiveSession()
        if (!DateUtils.isValidIsoDate(startDateStr) || !DateUtils.isValidIsoDate(endDateStr)) {
            throw DomainException("صيغة التاريخ غير صالحة")
        }
        val start = DateUtils.parseDate(startDateStr)
        val end = DateUtils.parseDate(endDateStr)
        if (end.isBefore(start)) throw DomainException("تاريخ النهاية قبل تاريخ البداية")
        if (end.isAfter(DateUtils.today())) throw DomainException("لا يمكن إعداد تقرير عن أيام مستقبلية؛ اختر تاريخ اليوم أو قبله")

        val totalCalendarDays = ChronoUnit.DAYS.between(start, end).toInt() + 1
        val db = dbHelper.readableDatabase
        db.beginTransaction()
        try {
        verifyTransactionActor(db, actor)
        val reports = buildEmployeeReports(db, employeeIds, startDateStr, endDateStr, start, end, totalCalendarDays)
        verifyTransactionActor(db, actor)
        db.setTransactionSuccessful()
        return reports
        } finally { db.endTransaction() }
    }

    // =========================================================================
    // 12. SMART NOTIFICATIONS CENTER (Section 12)
    // =========================================================================

    /** Read profile totals and detailed dates in the same SQLite snapshot. */
    override fun getEmployeePeriodDetails(employeeId: String, startDate: String, endDate: String): Pair<EmployeePeriodReport, List<Pair<DailyAttendance, AttendanceStatus>>> {
        val actor = requireActiveSession()
        val db = dbHelper.readableDatabase
        db.beginTransaction()
        try {
            verifyTransactionActor(db, actor)
            val report = generateReports(listOf(employeeId), startDate, endDate).singleOrNull()
                ?: throw DomainException("لا توجد بيانات للفترة المحددة")
            val logs = getEmployeeAttendanceInRange(employeeId, startDate, endDate)
            verifyTransactionActor(db, actor)
            db.setTransactionSuccessful()
            return report to logs
        } finally { db.endTransaction() }
    }

    override fun addReminderNote(title: String, message: String, reminderDate: String, reminderTime: String, repeatCount: Int, intervalMinutes: Int) {
        val actor = requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)
        val cleanTitle = title.trim()
        val cleanMessage = message.trim()
        if (cleanTitle.isEmpty() || cleanTitle.length > 120 || cleanMessage.isEmpty() || cleanMessage.length > 2000)
            throw DomainException("العنوان من 1 إلى 120 حرفا والملاحظة من 1 إلى 2000 حرف")
        val db = dbHelper.writableDatabase
        authenticatedWrite(db, actor) {
            if (!DateUtils.isValidIsoDate(reminderDate) || DateUtils.parseDate(reminderDate).isBefore(DateUtils.today()) ||
                !com.altamam.app.util.AlertPresentationPolicy.validReminderTime(reminderTime) || repeatCount !in 1..com.altamam.app.util.AlertPresentationPolicy.MAX_REMINDER_REPEATS ||
                !com.altamam.app.util.AlertPresentationPolicy.validReminderInterval(intervalMinutes))
                throw DomainException("حدد تاريخا صالحا وساعة وعدد مرات من 1 إلى 100 وفاصلا معتمدا")
            val id = "reminder_note_" + UUID.randomUUID()
            val value = JSONObject().apply {
                put("title", cleanTitle); put("message", cleanMessage); put("created_at", DateUtils.nowEventTimestamp()); put("author", actor.fullName)
                put("reminder_date", reminderDate); put("reminder_time", reminderTime); put("repeat_count", repeatCount); put("interval_minutes", intervalMinutes)
                put("stopped", false); put("deleted", false); put("deliveries", JSONObject())
            }
            ReminderStorageV8.insert(db, id, value)
            insertAuditLog(db, "إضافة ملاحظة تذكيرية", actor, id, "-", "$cleanTitle — $reminderDate $reminderTime — $repeatCount — $intervalMinutes دقيقة")
            verifyTransactionActor(db, actor)
        }
    }

    override fun changeReminderNoteState(id: String, delete: Boolean) {
        val actor = requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)
        val db = dbHelper.writableDatabase
        authenticatedWrite(db, actor) {
            val value = ReminderStorageV8.read(db, id, actor.id) ?: throw DomainException("الملاحظة غير موجودة")
            if (!value.optBoolean("deleted") && (delete || !value.optBoolean("stopped"))) {
                ReminderStorageV8.stop(db, id, delete)
                insertAuditLog(db, if (delete) "حذف ملاحظة تذكيرية" else "إيقاف ملاحظة تذكيرية", actor, id, value.getString("title"), "-")
            }
            verifyTransactionActor(db, actor)
        }
    }

    override fun listReminderNotes(): List<SmartNotification> {
        val actor = requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)
        val db = dbHelper.readableDatabase
        db.beginTransaction()
        try {
            verifyTransactionActor(db, actor)
            val result = readReminderNotes(db, actor.id, sessionManager.getReadNotificationIds(actor))
            verifyTransactionActor(db, actor)
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }

    override fun nextReminderPopup(): SmartNotification? {
        val actor = requireActiveSession()
        val db = dbHelper.readableDatabase
        db.beginTransaction()
        try {
            verifyTransactionActor(db, actor)
            val now = java.time.Instant.now()
            val result = readNextReminderPopup(db, actor.id, sessionManager.getReadNotificationIds(actor), now)
            verifyTransactionActor(db, actor)
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }

    override fun acknowledgeReminderPopup(id: String, expectedCount: Int): Boolean {
        val actor = requireActiveSession()
        val db = dbHelper.writableDatabase
        return authenticatedWrite(db, actor) {
            val value = ReminderStorageV8.read(db, id, actor.id) ?: return@authenticatedWrite false
            val note = reminderModel(id, value, actor.id, sessionManager.getReadNotificationIds(actor)) ?: return@authenticatedWrite false
            val now = java.time.Instant.now()
            if (note.reminderShownCount != expectedCount || !com.altamam.app.util.AlertPresentationPolicy.canPresentReminder(note, now)) return@authenticatedWrite false
            ReminderStorageV8.recordDelivery(db, id, actor.id, expectedCount + 1,
                com.altamam.app.util.AlertPresentationPolicy.nextReminderAt(now, note.reminderIntervalMinutes))
            verifyTransactionActor(db, actor)
            true
        }
    }

    override fun getSmartNotifications(): List<SmartNotification> {
        val actor = requireActiveSession()
        // Read-only snapshot; scheduled catch-up is independent of reading alerts.
        val db = dbHelper.readableDatabase
        db.beginTransaction()
        try {
        verifyTransactionActor(db, actor)
        val readIds = sessionManager.getReadNotificationIds(actor)
        val list = buildSmartNotifications(db, DateUtils.today(), readIds)
        verifyTransactionActor(db, actor)
        db.setTransactionSuccessful()
        return list
        } finally { db.endTransaction() }
    }

    // =========================================================================
    // 13. ANALYTICS & CALENDAR (Sections 13 & 14)
    // =========================================================================

    override fun getAnalytics(
        startDateStr: String, endDateStr: String, shiftIdFilter: String?,
        employeeIdFilter: String?
    ): AnalyticsSummary {
        val actor = requireActiveSession()
        if (!DateUtils.isValidIsoDate(startDateStr) || !DateUtils.isValidIsoDate(endDateStr)) throw DomainException("صيغة التاريخ غير صالحة")
        val from = DateUtils.parseDate(startDateStr)
        val to = DateUtils.parseDate(endDateStr)
        val today = DateUtils.today()
        if (to.isAfter(today)) throw DomainException("لا يمكن تحليل أيام مستقبلية؛ اختر تاريخ اليوم أو قبله")
        if (to.isBefore(from)) throw DomainException("تاريخ نهاية التحليل يسبق البداية")
        if (java.time.temporal.ChronoUnit.DAYS.between(from, to) > 366L) {
            throw DomainException("يجب ألا تتجاوز فترة التحليل سنة واحدة في كل مرة")
        }
        val db = dbHelper.readableDatabase
        db.beginTransaction()
        try {
        verifyTransactionActor(db, actor)
        val summary = buildAttendanceAnalytics(db, startDateStr, endDateStr, from, to, today, shiftIdFilter, employeeIdFilter)
        verifyTransactionActor(db, actor)
        db.setTransactionSuccessful()
        return summary
        } finally { db.endTransaction() }
    }

    // =========================================================================
    // 14. AUDIT LOG (Section 6.6)
    // =========================================================================

    override fun listAuditLogs(searchQuery: String, limit: Int): List<AuditLogEntry> {
        val actor = requireActiveSession()
        val db = dbHelper.readableDatabase
        db.beginTransaction()
        try {
            verifyTransactionActor(db, actor)
            val list = readAuditLogs(db, searchQuery, limit)
            verifyTransactionActor(db, actor)
            db.setTransactionSuccessful()
            return list
        } finally { db.endTransaction() }
    }

    /** Root-only, reauthenticated deletion; the deletion marker and its audit event commit together. */
    override fun deleteAuditLog(id: Long, operatorPassword: String) {
        val actor = requireRole(UserRole.SUPER_ADMIN)
        if (!actor.isProtectedRoot) throw DomainException("الحذف متاح لحساب الإدارة العامة الأساسي فقط")
        val db = dbHelper.writableDatabase
        authenticatedWrite(db, actor) {
            verifyRestoreOperatorPassword(operatorPassword)
            verifyTransactionActor(db, actor)
            val key = db.rawQuery("SELECT ${AUDIT_EVENT_COLUMNS.joinToString(",")} FROM audit_logs WHERE id=?", arrayOf(id.toString())).use { c ->
                if (!c.moveToFirst()) throw DomainException("السجل غير موجود؛ أعد تحديث القائمة")
                AUDIT_EVENT_COLUMNS.indices.map { if (c.isNull(it)) null else c.getString(it) }
            }
            val marker = auditDeletionKey(key)
            val count = auditDeletionMarkers(db)[marker] ?: 0
            writeAuditDeletionMarker(db, marker, Math.addExact(count, 1))
            // Reuse the existing transaction-local integrity exception only for this single delete.
            dbHelper.preparePrivilegedRestore(db)
            try {
                if (db.delete("audit_logs", "id=?", arrayOf(id.toString())) != 1)
                    throw DomainException("تعذر حذف سجل العملية")
            } finally {
                db.delete("system_meta", "meta_key=?", arrayOf("integrity_restore_mode"))
            }
            insertAuditLog(db, "حذف سجل عملية", actor, "سجل رقم $id", "-", "تم حذف سجل واحد بصلاحية الإدارة العامة")
            verifyTransactionActor(db, actor)
        }
    }

    // =========================================================================
    // 15. ENCRYPTED BACKUP & SUPER_ADMIN RESTORE (Section 16)
    // =========================================================================

    private val dailyBackupLock = Any()
    private val dailyBackups by lazy { DailyBackupStore(context) }
    @Volatile private var dailyBackupFailed = false

    override fun configureDailyBackup(passphrase: String) {
        val actor = requireRole(UserRole.SUPER_ADMIN)
        if (passphrase.length !in 12..256) throw DomainException("عبارة مرور النسخ اليومية من 12 إلى 256 خانة")
        synchronized(dailyBackupLock) {
            val db = dbHelper.writableDatabase
            authenticatedWrite(db, actor) {
                dailyBackups.configure(passphrase)
                insertAuditLog(db, "تهيئة النسخ الاحتياطي اليومي", actor, "قاعدة البيانات", "-", "تم حفظ عبارة النسخ بحماية Android Keystore")
            }
        }
        // Schedule through the same trusted maintenance path as startup/rollover.
        (context as? AlTamamApp)?.requestRolloverCatchUp()
    }

    override fun dailyBackupStatus(): String {
        val actor = requireRole(UserRole.SUPER_ADMIN)
        val result = synchronized(dailyBackupLock) {
            val copies = dailyBackups.copies()
            val latest = copies.firstOrNull()?.name ?: "لا توجد نسخة بعد"
            val state = if (!dailyBackups.configured) "تحتاج إلى تهيئة لمرة واحدة" else if (dailyBackupFailed) "تعذر النسخ؛ ستعاد المحاولة" else "مفعلة"
            "$state\nآخر ملف: $latest\nعدد النسخ اليومية: ${copies.size}\n" + copies.mapIndexed { i, file -> "${i + 1}. ${file.name.removePrefix("daily_").removeSuffix(".altamam")}" }.joinToString("\n")
        }
        val current = requireRole(UserRole.SUPER_ADMIN)
        if (current.sessionOwnerId != actor.sessionOwnerId || current.authVersion != actor.authVersion) throw DomainException("تغيرت الجلسة أثناء قراءة حالة النسخ")
        return result
    }

    override fun readDailyBackup(index: Int): ByteArray {
        val actor = requireRole(UserRole.SUPER_ADMIN)
        val bytes = synchronized(dailyBackupLock) {
            val file = dailyBackups.copies().getOrNull(index) ?: throw DomainException("لا توجد نسخة يومية بهذا الترتيب")
            if (file.length() !in 52L..MAX_BACKUP_BYTES.toLong()) throw DomainException("حجم النسخة اليومية غير صالح")
            BackupByteLimits.readFile(file)
        }
        try {
            val current = requireRole(UserRole.SUPER_ADMIN)
            if (current.sessionOwnerId != actor.sessionOwnerId || current.authVersion != actor.authVersion) throw DomainException("تغيرت الجلسة أثناء تصدير النسخة")
            return bytes
        } catch (failure: Throwable) {
            bytes.fill(0)
            throw failure
        }
    }

    /** Audit and journal removal commit together. Legacy files are not re-audited. */
    private fun reconcileDailyPublications() {
        val db = dbHelper.writableDatabase
        beginAuditedTransaction(db)
        try {
            for ((day, digest) in dailyPendingPublications(db)) {
                if (checkDailyPublication(dailyBackups.forDay(day), digest)) {
                    insertAuditLog(db, "إنشاء نسخة احتياطية يومية", null, "قاعدة البيانات", "-", "تم حفظ نسخة يوم $day المشفرة والتحقق منها")
                }
                clearDailyPublication(db, day)
            }
            db.setTransactionSuccessful()
        } finally { endAuditedTransaction(db) }
    }

    /** No user session is fabricated. Only the internal maintenance path can create daily copies. */
    internal fun runTrustedDailyBackup() = synchronized(dailyBackupLock) {
        if (!dailyBackups.configured) return@synchronized
        try {
            reconcileDailyPublications()
            val day = DateUtils.today()
            if (!dailyBackups.forDay(day).isFile) {
                val passphrase = dailyBackups.passphrase()
                val db = dbHelper.readableDatabase
                val payload: JSONObject
                beginAuditedTransaction(db)
                try {
                    payload = captureBackupPayload(db)
                    db.setTransactionSuccessful()
                } finally { endAuditedTransaction(db) }
                val encrypted = encodeBackup(payload, null, passphrase)
                if (encrypted.size > MAX_BACKUP_BYTES) throw DomainException("حجم النسخة اليومية يتجاوز الحد المسموح")
                val (env, checkedPayload) = inspectEncryptedBackup(encrypted, passphrase)
                validateBackupInIsolation(checkedPayload, env.optInt("schema_version", -1))
                val writeDb = dbHelper.writableDatabase
                beginAuditedTransaction(writeDb)
                try {
                    markDailyPublication(writeDb, day, SecurityUtils.sha256Hex(encrypted))
                    writeDb.setTransactionSuccessful()
                } finally { endAuditedTransaction(writeDb) }
                dailyBackups.save(day, encrypted)
                reconcileDailyPublications()
            }
            dailyBackups.prune()
            dailyBackupFailed = false
        } catch (e: Exception) {
            dailyBackupFailed = true
            throw e
        }
    }

    override fun createEncryptedBackup(passphrase: String): ByteArray {
        val actor = requireRole(UserRole.SUPER_ADMIN)
        if (passphrase.length < 12) {
            throw DomainException("كلمة مرور النسخة الجديدة يجب ألا تقل عن 12 خانة")
        }
        val db = dbHelper.readableDatabase
        val payload: JSONObject
        beginAuditedTransaction(db)
        try {
            verifyTransactionActor(db, actor)
            payload = captureBackupPayload(db)
            db.setTransactionSuccessful()
        } finally {
            endAuditedTransaction(db)
        }
        val encrypted = encodeBackup(payload, actor, passphrase)
        try {
            if (encrypted.size > MAX_BACKUP_BYTES) throw DomainException("حجم النسخة يتجاوز الحد المسموح للاستعادة")
            val writeDb = dbHelper.writableDatabase
            authenticatedWrite(writeDb, actor) {
                insertAuditLog(writeDb, "إنشاء نسخة احتياطية مشفرة", actor, "قاعدة البيانات", "-", "تم إنشاء نسخة مشفرة وموثقة بـ SHA-256")
                verifyTransactionActor(writeDb, actor)
            }
            val current = requireRole(UserRole.SUPER_ADMIN)
            if (current.sessionOwnerId != actor.sessionOwnerId || current.authVersion != actor.authVersion) throw DomainException("تغيرت الجلسة أثناء إنشاء النسخة")
            return encrypted
        } catch (failure: Throwable) {
            encrypted.fill(0)
            throw failure
        }
    }

    private fun safetyBackupFile() = java.io.File(context.noBackupFilesDir, "pre_restore.altamam")

    private fun safetyBackupFiles(): List<java.io.File> {
        val folder = context.noBackupFilesDir
        val numbered = folder.listFiles()?.filter { it.isFile && safetyGeneration(it) != null }
            ?.sortedByDescending { safetyGeneration(it) } ?: throw DomainException("تعذر قراءة مجلد نسخ الأمان")
        return numbered + listOf(safetyBackupFile()).filter { it.isFile }
    }

    private fun safetyGeneration(file: java.io.File): Long? =
        if (file.name.startsWith("pre_restore_") && file.name.endsWith(".altamam"))
            file.name.removePrefix("pre_restore_").removeSuffix(".altamam").toLongOrNull()?.takeIf { it > 0 }
        else null

    /** Publish a new durable snapshot before pruning; no current snapshot is overwritten. */
    @Synchronized
    private fun savePreRestoreSafetyBackup(db: SQLiteDatabase, actor: UserAccount, passphrase: String) {
        val encrypted = encodeBackup(captureBackupPayload(db), actor, passphrase)
        if (encrypted.size > MAX_BACKUP_BYTES) throw DomainException("حجم نسخة الأمان قبل الاستعادة يتجاوز الحد المسموح")
        val files = safetyBackupFiles()
        val generation = Math.addExact(files.mapNotNull(::safetyGeneration).maxOrNull() ?: 0L, 1L)
        val destination = java.io.File(context.noBackupFilesDir, "pre_restore_${generation}.altamam")
        val temporary = java.io.File.createTempFile("pre_restore_", ".tmp", destination.parentFile)
        try {
            java.io.FileOutputStream(temporary).use { out ->
                out.write(encrypted)
                out.fd.sync()
            }
            BackupByteLimits.verifyWrittenFile(temporary, encrypted)
            java.nio.file.Files.move(temporary.toPath(), destination.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            syncBackupDirectory(requireNotNull(destination.parentFile))
            // Do not remove an older recovery point until the new encrypted file is published.
            for (old in safetyBackupFiles().drop(3).asReversed()) {
                if (!old.delete()) throw DomainException("تعذر تنظيم نسخ الأمان؛ ألغيت الاستعادة")
            }
        } catch (e: Exception) {
            throw DomainException("تعذر حفظ نسخة الأمان المشفرة؛ ألغيت الاستعادة").apply { initCause(e) }
        } finally { temporary.delete() }
    }

    override fun readPreRestoreSafetyBackup(index: Int): ByteArray {
        val actor = requireRole(UserRole.SUPER_ADMIN)
        if (index !in 0..2) throw DomainException("ترتيب نسخة الأمان غير صالح")
        val bytes = synchronized(this) {
            val file = safetyBackupFiles().getOrNull(index) ?: throw DomainException("لا توجد نسخة أمان بهذا الترتيب")
            BackupByteLimits.readFile(file)
        }
        try {
            val current = requireRole(UserRole.SUPER_ADMIN)
            if (current.sessionOwnerId != actor.sessionOwnerId || current.authVersion != actor.authVersion) throw DomainException("تغيرت الجلسة أثناء قراءة نسخة الأمان")
            return bytes
        } catch (failure: Throwable) {
            bytes.fill(0)
            throw failure
        }
    }

    /** Same constraints for preflight and the real restore; caller owns the transaction. */
    private fun replaceBackupPayload(db: SQLiteDatabase, payload: JSONObject, schemaVersion: Int, preserveLiveAudit: Boolean = false): AuditMergeSummary? {
            var auditSummary: AuditMergeSummary? = null
            val liveAuditDeletions = if (preserveLiveAudit) auditDeletionMarkers(db) else emptyMap()
            val liveDailyPublications = if (preserveLiveAudit) dailyPendingPublications(db) else emptyMap()
            dbHelper.preparePrivilegedRestore(db)
            for (table in BACKUP_TABLES.asReversed()) {
                if (preserveLiveAudit && table == "audit_logs") continue
                db.delete(table, null, null)
            }
            dbHelper.preparePrivilegedRestore(db)
            for (table in BACKUP_TABLES) {
                if (preserveLiveAudit && table == "audit_logs") continue
                val allowedColumns = mutableSetOf<String>()
                db.rawQuery("PRAGMA table_info($table)", null).use { c ->
                    while (c.moveToNext()) allowedColumns.add(c.getString(1))
                }
                val arr = payload.getJSONArray(table)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val cv = ContentValues()
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        if (key !in allowedColumns) throw DomainException("عمود غير متوافق في $table: $key")
                        if (obj.isNull(key)) cv.putNull(key)
                        else when (val value = obj.get(key)) {
                            is Int -> cv.put(key, value)
                            is Long -> cv.put(key, value)
                            is Double -> cv.put(key, value)
                            is String -> cv.put(key, value)
                            else -> throw DomainException("نوع بيانات غير صالح في $table")
                        }
                    }
                    db.insertOrThrow(table, null, cv)
                }
            }
            if (schemaVersion < 8) ReminderStorageV8.migrateLegacy(db)
            ReminderStorageV8.validateStored(db)
            dbHelper.finishPrivilegedRestore(db, legacyMembership = schemaVersion < 7)
            if (preserveLiveAudit) {
                for ((day, digest) in liveDailyPublications) markDailyPublication(db, day, digest)
                val incomingDeletions = auditDeletionMarkers(db)
                for ((key, count) in liveAuditDeletions) {
                    writeAuditDeletionMarker(db, key, maxOf(count, incomingDeletions[key] ?: 0))
                }
                auditSummary = mergeBackupAudit(db, payload.getJSONArray("audit_logs"))
            }
            db.execSQL("INSERT OR IGNORE INTO system_meta VALUES ('dataset_kind','legacy_local_test_review')")
            db.rawQuery("""SELECT 1 FROM import_runs r WHERE
                r.imported_count <> (SELECT COUNT(*) FROM import_row_results x WHERE x.run_id=r.id AND x.outcome='imported')
                OR r.rejected_count <> (SELECT COUNT(*) FROM import_row_results x WHERE x.run_id=r.id AND x.outcome='rejected') LIMIT 1""", null).use { c ->
                if (c.moveToFirst()) throw DomainException("سجل دفعات الاستيراد غير مكتمل؛ ألغيت الاستعادة")
            }
            // A backup with broken references MUST rollback in full.
            db.rawQuery("PRAGMA foreign_key_check", null).use { c ->
                if (c.moveToFirst()) throw DomainException("النسخة تتضمن علاقات بيانات غير سليمة؛ تم إلغاء الاستعادة")
            }
            db.rawQuery("PRAGMA quick_check", null).use { c ->
                if (!c.moveToFirst() || c.getString(0) != "ok") {
                    throw DomainException("فشل فحص اتساق قاعدة البيانات المستعادة")
                }
            }
            return auditSummary
    }

    /** Decrypted backup content stays in memory; no live database or session is changed. */
    private fun validateBackupInIsolation(payload: JSONObject, schemaVersion: Int) {
        try {
            SQLiteDatabase.create(null).use { isolated ->
                dbHelper.onConfigure(isolated)
                isolated.beginTransaction()
                try {
                    dbHelper.onCreate(isolated)
                    replaceBackupPayload(isolated, payload, schemaVersion)
                    // Deliberately do not commit: this is verification only.
                } finally { isolated.endTransaction() }
            }
        } catch (e: DomainException) {
            throw e
        } catch (e: Exception) {
            // Constraint failures and malformed payload types must be safe domain errors.
            throw DomainException("تعذر التحقق من قيود النسخة الاحتياطية؛ لم تتغير البيانات الحالية").apply { initCause(e) }
        }
    }

    override fun verifyBackup(encryptedBytes: ByteArray, passphrase: String): String {
        val actor = requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)
        val (env, payload) = inspectEncryptedBackup(encryptedBytes, passphrase)
        validateBackupInIsolation(payload, env.optInt("schema_version", -1))
        val current = requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)
        if (current.sessionOwnerId != actor.sessionOwnerId || current.authVersion != actor.authVersion) throw DomainException("تغيرت الجلسة أثناء فحص النسخة")
        val empCount = payload.getJSONArray("employees").length()
        val dailyCount = payload.getJSONArray("daily_attendance").length()
        return "النسخة اجتازت فحص التشفير والقيود والعلاقات في قاعدة معزولة (لم تُستعد بعد)\n" +
            "تاريخ الإنشاء: ${env.optString("created_at")}\nعدد الأفراد: $empCount | سجلات الحضور: $dailyCount"
    }

    /** Re-authenticate the current operator, never a password from the incoming backup. */
    override fun verifyRestoreOperatorPassword(password: String) {
        val actor = requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)
        val currentHash = dbHelper.readableDatabase.rawQuery(
            "SELECT password_hash FROM users WHERE id=? AND is_active=1 AND role=? AND auth_version=?",
            arrayOf(actor.id, actor.role.dbValue, actor.authVersion.toString())
        ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
        if (!credentialAttempts.verify(password, currentHash)) throw DomainException("كلمة مرور حسابك الحالي غير صحيحة")
        val current = requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)
        if (current.sessionOwnerId != actor.sessionOwnerId || current.authVersion != actor.authVersion)
            throw DomainException("تغيرت الجلسة أثناء التحقق من كلمة المرور")
    }

    override fun restoreEncryptedBackup(encryptedBytes: ByteArray, passphrase: String, operatorPassword: String, safetyPassphrase: String) {
        val actor = requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)
        if (safetyPassphrase.length < 6) throw DomainException("كلمة مرور نسخة الأمان يجب ألا تقل عن 6 خانات")
        val (env, payload) = inspectEncryptedBackup(encryptedBytes, passphrase)
        validateBackupInIsolation(payload, env.optInt("schema_version", -1))
        val db = dbHelper.writableDatabase
        // SQLite foreign keys remain enabled. PRAGMA foreign_keys inside a transaction is a no-op.
        beginAuditedTransaction(db)
        try {
            verifyTransactionActor(db, actor)
            verifyRestoreOperatorPassword(operatorPassword)
            verifyTransactionActor(db, actor)
            if (env.optInt("schema_version", -1) < 5 && db.rawQuery("SELECT 1 FROM import_runs LIMIT 1", null).use { it.moveToFirst() })
                throw DomainException("النسخة أقدم من سجل دفعات الاستيراد الحالي؛ ألغيت الاستعادة لحفظ هذا السجل")
            val priorReservations = mutableMapOf<String, String>()
            db.rawQuery("SELECT employee_code, employee_id FROM employee_code_registry", null).use { c ->
                while (c.moveToNext()) priorReservations[c.getString(0)] = c.getString(1)
            }
            if (env.optInt("schema_version", -1) < 7 && db.rawQuery("SELECT 1 FROM employee_membership_periods GROUP BY employee_id HAVING count(*)>1 UNION ALL SELECT 1 FROM excluded_attendance LIMIT 1", null).use { it.moveToFirst() })
                throw DomainException("النسخة أقدم من تاريخ العضويات المتعددة؛ ألغيت الاستعادة لحفظه")
            val priorClosedPeriods = db.rawQuery("SELECT employee_id,start_date,end_date FROM employee_membership_periods WHERE end_date IS NOT NULL",null).use { c ->
                buildList { while(c.moveToNext()) add(listOf(c.getString(0),c.getString(1),c.getString(2))) }
            }
            val priorExcludedIds = db.rawQuery("SELECT id FROM excluded_attendance",null).use { c ->
                buildList { while(c.moveToNext()) add(c.getString(0)) }
            }
            // Save the exact pre-restore state under the same write lock; failure aborts replacement.
            savePreRestoreSafetyBackup(db, actor, safetyPassphrase)
            verifyTransactionActor(db, actor)
            // An ordinary admin may restore operational data, never accounts or security flags.
            if (actor.role == UserRole.ADMIN) preserveLiveAccountsForAdminRestore(db, payload)
            val auditSummary = checkNotNull(replaceBackupPayload(db, payload, env.optInt("schema_version", -1), preserveLiveAudit = true))
            if (actor.role == UserRole.ADMIN) verifyTransactionActor(db, actor)
            for (period in priorClosedPeriods) {
                if (!db.rawQuery("SELECT 1 FROM employee_membership_periods WHERE employee_id=? AND start_date=? AND end_date=?",period.toTypedArray()).use { it.moveToFirst() })
                    throw DomainException("النسخة تفقد فترة عضوية تاريخية؛ ألغيت الاستعادة")
            }
            for (id in priorExcludedIds) {
                if (!db.rawQuery("SELECT 1 FROM excluded_attendance WHERE id=?",arrayOf(id)).use { it.moveToFirst() })
                    throw DomainException("النسخة تفقد سجل حضور مستبعدا محفوظا؛ ألغيت الاستعادة")
            }
            for ((code, owner) in priorReservations) {
                val stillOwned = db.rawQuery(
                    "SELECT 1 FROM employee_code_registry WHERE employee_code=? AND employee_id=?",
                    arrayOf(code, owner)
                ).use { it.moveToFirst() }
                if (!stillOwned) throw DomainException("النسخة تفقد ملكية رقم إداري تاريخي محفوظ؛ ألغيت الاستعادة")
            }
            // Preserve the actual operator identity even if the restored account details differ.
            insertAuditLog(db, "استعادة نسخة احتياطية", actor, "قاعدة البيانات",
                "تم حفظ نسخة أمان مشفرة قبل الاستبدال", "استعادة محلية مشفرة مع حفظ سجل العمليات الحالي؛ ${if (actor.role == UserRole.ADMIN) "تم حفظ الحسابات وإعدادات الأمان الحالية؛ " else ""}تاريخ النسخة ${env.optString("created_at")}؛ بصمة محتوى النسخة SHA-256: ${env.getString("sha256")}؛ سجلات مطابقة: ${auditSummary.matched}؛ مستبعدة بعلامات الحذف: ${auditSummary.suppressed}؛ مضافة من النسخة: ${auditSummary.imported}")
            // Root's credentials may have changed in the replacement. Check the original
            // process session without comparing it against the newly restored account row.
            if (actor.role == UserRole.ADMIN) verifyTransactionActor(db, actor)
            if (!sessionManager.matches(actor)) throw DomainException("انتهت الجلسة أثناء الاستعادة؛ ألغيت المعاملة")
            db.setTransactionSuccessful()
        } finally {
            endAuditedTransaction(db)
        }
        sessionManager.clearSession() // Restored users/roles/credentials may be different. Invalidate every session after replacement.
    }



    // =========================================================================
    // INTERNAL HELPERS
    // =========================================================================

    private fun insertAuditLog(
        db: SQLiteDatabase, actionName: String, actor: UserAccount?,
        targetDisplay: String, beforeDetails: String, afterDetails: String
    ) {
        val auditId = db.insert("audit_logs", null, ContentValues().apply {
            put("action_name", actionName)
            put("transaction_id", auditTransactionId.get() ?: UUID.randomUUID().toString())
            if (actor != null) put("actor_user_id", actor.id)
            put("actor_name", actor?.fullName ?: "النظام")
            put("target_display", targetDisplay)
            put("created_at", DateUtils.nowEventTimestamp())
            put("before_details", beforeDetails)
            put("after_details", afterDetails)
        })
        if (auditId == -1L) throw DomainException("تعذر حفظ سجل العملية؛ ألغيت المعاملة لحماية الأثر التاريخي")
    }

}
