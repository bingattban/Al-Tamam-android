#!/usr/bin/env python3
"""Static permission-path and UI contract checks for C05-C08.

These enforce key implementation guards in the actual Kotlin files; they are not
Android instrumentation tests or a substitute for a real APK/security review.
"""
from pathlib import Path
import unittest

R = Path(__file__).resolve().parents[1]
U = (R/'app/src/main/java/com/altamam/app/ui/UsersActivity.kt').read_text()
BASE = (R/'app/src/main/java/com/altamam/app/ui/BaseAuthActivity.kt').read_text()
REPO = (R/'app/src/main/java/com/altamam/app/data/AlTamamRepository.kt').read_text()
SEC = (R/'app/src/main/java/com/altamam/app/security/SecurityUtils.kt').read_text()
LOGIN = (R/'app/src/main/java/com/altamam/app/ui/LoginActivity.kt').read_text()
SETTINGS = (R/'app/src/main/java/com/altamam/app/ui/SettingsFragment.kt').read_text()


def method(name):
    start = REPO.index('    override fun '+name+'(')
    next_section = REPO.find('\n    override fun ', start+7)
    return REPO[start:next_section if next_section>=0 else len(REPO)]

class SectionC05C08(unittest.TestCase):
    def test_users_screen_role_rechecked_on_resume_and_interaction(self):
        self.assertIn('override fun screenAccessError(user: UserAccount)', U)
        self.assertIn('user.role == UserRole.SUPER_ADMIN || user.role == UserRole.ADMIN', U)
        self.assertIn('screenAccessError(current)?.let', BASE)
        self.assertIn('if (verifySessionOrRedirect()) {', BASE)
        self.assertIn('override fun onUserInteraction()', BASE)

    def test_user_form_contains_all_fields(self):
        for item in ('OutlinedTextField(username', 'TamamSelect("نوع الحساب"', 'OutlinedTextField(fullName', 'OutlinedTextField(password', 'OutlinedTextField(confirm', 'TamamSelect<Employee?>'):
            self.assertIn(item, U)
        self.assertIn('if (!request.reset) OutlinedTextField(fullName', U)
        self.assertIn('linkedEmployeeId = chosen?.id', U)
        self.assertIn('val name = fullName', U)
        self.assertIn('fullNameInput = name', U)
        self.assertIn('if (!ownerValid(request.owner))', U)
        self.assertIn('PasswordVisualTransformation()', U)

    def test_repository_admin_and_supervisor_creation(self):
        f=method('createUser')
        self.assertIn('requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)',f)
        self.assertIn('if (role == UserRole.SUPER_ADMIN)',f)
        self.assertIn('SecurityUtils.validateUsername(username)',f)
        self.assertIn('SecurityUtils.validatePassword(password)',f)
        self.assertIn('if (resolvedFullName.isBlank())',f)
        self.assertIn('if (linkedEmployeeId.isNullOrBlank())',f)
        self.assertIn('if (!emp.isActive)',f)
        self.assertIn('authenticatedWrite(db, actor)',f)
        self.assertIn('insertAuditLog(',f)

    def test_repository_operation_specific_authorization(self):
        for action in ('listUsers','updateUser','setUserActive','resetUserPassword','deleteUser'):
            self.assertIn('requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)',method(action), action)
        for action in ('updateUser','setUserActive','deleteUser'):
            self.assertIn('actor.role == UserRole.ADMIN && target.role != UserRole.SUPERVISOR',method(action),action)
        reset=method('resetUserPassword')
        self.assertIn('actor.role == UserRole.ADMIN && target.role == UserRole.ADMIN',reset)
        self.assertIn('target.id == actor.id',reset)
        self.assertIn('target.isProtectedRoot',method('deleteUser'))

    def test_live_account_and_session_are_checked_inside_write_transaction(self):
        self.assertIn('sessionManager.isTimedOut()', REPO)
        account_reads = (R/'app/src/main/java/com/altamam/app/data/local/AccountReadQueries.kt').read_text()
        self.assertIn('u.is_active=1 AND u.auth_version=? AND u.role=?', account_reads)
        self.assertIn("u.role<>'supervisor' OR e.is_active=1", account_reads)
        self.assertIn('binding.authVersion != user.authVersion', REPO)

    def test_timeout_not_reset_by_read_background_or_resume(self):
        self.assertNotIn('sessionManager.touchActivity()',REPO)
        self.assertNotIn('recordVerifiedInteraction',REPO)
        self.assertIn('activeUser?.let { app.sessionManager.recordVerifiedInteraction(it) }',BASE)
        self.assertIn('window.decorView.postDelayed(expiryCheck',BASE)
        self.assertIn('window.decorView.removeCallbacks(expiryCheck)',BASE)
        self.assertIn('override fun onPause()',BASE)
        self.assertIn('refreshInactivitySchedule()',SETTINGS)
        self.assertIn('AlTamamApp.instance.repository.saveAuthorizedSettings(updated)',SETTINGS)
        self.assertIn('requireActiveSession()',method('saveAuthorizedSettings'))

    def test_bootstrap_only_debug_and_local(self):
        self.assertIn('ApplicationInfo.FLAG_DEBUGGABLE',REPO)
        self.assertIn('LocalBootstrapPolicy.isAllowed(',REPO)
        self.assertIn('if (!localBootstrapPermitted())',REPO)
        self.assertIn('localBootstrapPermitted() && hasUnconfiguredLocalRoot()',REPO)
        self.assertIn('if (hasUnconfiguredLocalRoot())',REPO)
        self.assertIn('للاختبار المحلي',LOGIN)
        self.assertIn('dataSourceMode == "LOCAL_SQLITE"',SEC)
        self.assertIn('isDebuggable &&',SEC)

    def test_cloud_not_activated_from_settings(self):
        self.assertNotIn('اختبار اتصال Supabase',SETTINGS)
        self.assertNotIn('رفع البيانات إلى Supabase',SETTINGS)
        self.assertNotIn('CloudServerConfig',SETTINGS)

if __name__=='__main__': unittest.main(verbosity=2)
