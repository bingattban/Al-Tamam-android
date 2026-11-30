import unittest
from pathlib import Path
P=Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app'
R=(P/'data/AlTamamRepository.kt').read_text()
def section(a,b): return R.split(a,1)[1].split(b,1)[0]
class ApprovedPolicies(unittest.TestCase):
    def test_optional_ordinal(self):
        s=(P/'util/EmployeeImportPlanner.kt').read_text()
        self.assertNotIn('missingFields.add("الرقم")',s)
        for field in ['الرقم (ع)','الرتبة','الاسم','الشفت']:
            self.assertIn('missingFields.add("'+field+'")',s)
        self.assertIn('listOf("الرقم", "الرقم (ع)", "الرتبة", "الاسم", "الشفت")',(P/'util/ExcelHelper.kt').read_text())
    def test_exceptional_protected_at_both_boundaries(self):
        s=(P/'data/local/AttendanceCorrectionPlanner.kt').read_text().split('internal fun preparedCorrection(',1)[1].split('internal fun correctionImpactPlan(',1)[0]
        self.assertIn('if (exceptional && (actor.role != UserRole.SUPER_ADMIN || !actor.isProtectedRoot))',s)
        self.assertIn('if (exceptional && reason.isBlank())',s)
        self.assertIn('MonthArchiveState.LOCKED',s)
        self.assertLess(s.index('if (exceptional && (actor.role'),s.index('DateUtils.datesBetweenInclusive'))
        for a,b in [('override fun previewPastCorrectionImpact(', 'override fun applyPastCorrection('),('override fun applyPastCorrection(', 'override fun listActiveEmployees(')]:
            self.assertIn('preparedCorrection(employeeId',section(a,b))
        self.assertIn('exceptionalMode',(P/'ui/CorrectionActivity.kt').read_text())
    def test_backup_role_at_all_boundaries(self):
        self.assertIn('val actor = requireRole(UserRole.SUPER_ADMIN)',section('override fun createEncryptedBackup(', 'private fun replaceBackupPayload('))
        for a,b in [('override fun verifyBackup(', 'override fun verifyRestoreOperatorPassword('),('override fun verifyRestoreOperatorPassword(', 'override fun restoreEncryptedBackup('),('override fun restoreEncryptedBackup(', '// INTERNAL HELPERS')]:
            self.assertIn('val actor = requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)',section(a,b))
        self.assertIn('val current = requireRole(UserRole.SUPER_ADMIN, UserRole.ADMIN)',section('override fun verifyBackup(', 'override fun verifyRestoreOperatorPassword('))
        ui=(P/'ui/BackupActivity.kt').read_text()
        self.assertIn('override fun screenAccessError',ui)
        self.assertIn('user.role != UserRole.SUPER_ADMIN',ui)
        settings=(P/'ui/SettingsFragment.kt').read_text().split('if (user?.role == UserRole.SUPER_ADMIN || user?.role == UserRole.ADMIN) {',1)[1].split('app.repository.logout()',1)[0]
        self.assertIn('current.role != UserRole.SUPER_ADMIN && current.role != UserRole.ADMIN',settings)
        self.assertIn('Intent(ctx, BackupActivity::class.java)',settings)
        self.assertNotIn('BackupActivity::class.java',(P/'ui/ManagementFragment.kt').read_text())
    def test_no_percentage_in_navigation(self):
        self.assertNotIn('نسب الحضور',(P/'ui/ManagementFragment.kt').read_text())
    def test_no_fabricated_history_on_add_import(self):
        for a,b in [('override fun addEmployee(', 'override fun updateEmployee('),('override fun commitExcelImport(', 'override fun listEmployeesForReporting(')]:
            s=section(a,b)
            self.assertNotIn('insertDailyAttendanceRow(',s)
            self.assertNotIn('upsertDailyAttendanceRow(',s)
        self.assertIn('put("joined_date", todayStr)',section('override fun commitExcelImport(', 'override fun listEmployeesForReporting('))
if __name__=='__main__': unittest.main()
