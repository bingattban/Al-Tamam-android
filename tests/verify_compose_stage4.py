"""Source contract checks for Stage 4, not Android UI/runtime tests."""
import unittest
from pathlib import Path
UI=Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app/ui'
def src(n): return (UI/n).read_text()
class ComposeStage4(unittest.TestCase):
    def test_message_dialog_is_secure_scrollable_and_owner_bound(self):
        for t in ('AlertDialog(', 'SecureFlagPolicy.SecureOn','verticalScroll(rememberScrollState())','onDismissRequest = onDismiss'):
            self.assertIn(t,src('compose/TamamMessageDialog.kt'))
        for t in ('MessageRequest?', 'user.sessionOwnerId to user.authVersion','activeUser?.let { it.sessionOwnerId to it.authVersion } == request.owner','messageRequest = null; request.cancel()', 'request.confirm()'):
            self.assertIn(t,src('BaseAuthActivity.kt'))
    def test_all_six_screens_host_dialogs_and_no_legacy_builder(self):
        for name in ('DailyAttendance','Correction','ExcelImport','CalendarAnalytics','Backup','Personnel'):
            s=src(name+'Activity.kt')
            self.assertIn('MessageDialogs()',s,name)
            self.assertNotIn('MaterialAlertDialogBuilder',s,name)
            self.assertNotIn('EditText(',s,name)
    def test_daily_preview_signed_and_owner_worker(self):
        s=src('DailyAttendanceActivity.kt')
        for t in ('runAuthorizedTask(task = { repo.previewDailyApproval', 'executeApprove(request, preview.signature)', 'expectedPreviewSignature = signature', 'expectedGroupEmployeeIds = if (scopeShiftId != null) empIds else null','negative = "إلغاء"'):
            self.assertIn(t,s)
        self.assertNotIn('Thread {',s)
    def test_correction_cancellation_and_import_recheck(self):
        s=src('CorrectionActivity.kt'); self.assertIn('onCancel = { model.cancelPreview(request) }',s);self.assertIn('expectedPreviewSignature = impact.signature',s)
        s=src('ExcelImportActivity.kt'); self.assertIn('current.sessionOwnerId == owner.first && current.authVersion == owner.second',s);self.assertIn('repo.commitExcelImport(preview)',s)
    def test_backup_passwords_and_phrase_no_saved_state(self):
        s=src('BackupActivity.kt')
        for t in ('phrase.trim() != "استعادة"','password.isBlank()', 'requireOwner(request.owner)', 'repo.restoreEncryptedBackup(bytes, backupPass, ownerPassword)','PasswordVisualTransformation()', 'pass = ""; model.cancel(request)', 'phrase = ""; password = ""; model.cancel(request)', 'request.action.minimumPassLength()','SecureFlagPolicy.SecureOn','model.beginRestore(request, ownerNow()'):
            self.assertIn(t,s)
        vm=(UI/'state/BackupViewModel.kt').read_text()
        self.assertIn('12 else 1',vm)
        self.assertIn('recoveryPass.length < 6',vm)
        self.assertIn('BackupPhase.CONFIRM_RESTORE',vm)
        self.assertNotIn('rememberSaveable',s)
        ui_state=vm.split('internal data class BackupUiState(',1)[1].split(') {',1)[0]
        self.assertNotIn('passphrase',ui_state.lower())
        self.assertNotIn('ByteArray',ui_state)
    def test_personnel_preserves_duplicate_confirmation_and_optimistic_versions(self):
        s=src('PersonnelActivity.kt')
        for t in ('EmployeeEditor(request: Editor)','MemberSelection(request: Selection)','repo.checkDuplicateFullName(name, emp.id)', 'duplicateNameConfirmed = duplicateNameConfirmed','expectedVersion = emp.version','effectiveDate = effectiveDate', 'repo.rejoinEmployee(employee.id, employee.version)', 'val versions = people.associate { it.id to it.version }','repo.removeEmployeesFromForce(toRemove, versions)','ownerValid(request.owner)','تأكيد إزالة ${toRemove.size}'):
            self.assertIn(t,s)
if __name__=='__main__': unittest.main()
