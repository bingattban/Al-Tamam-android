"""Source-contract checks for Compose screen migration, not Compose runtime tests."""
from pathlib import Path
import unittest
UI=Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app/ui'
class ComposeStage2(unittest.TestCase):
    def test_all_remaining_activity_bodies_are_native_compose(self):
        for name in ['Personnel','Correction','Reports','StatusesShifts','ExcelImport','Users','AuditLog','CalendarAnalytics','Backup']:
            text=(UI/f'{name}Activity.kt').read_text()
            self.assertIn('setContentView(ComposeView(this).apply',text,name)
            self.assertIn('DisposeOnViewTreeLifecycleDestroyed',text,name)
            self.assertIn('TamamScreen(',text,name)
            if name in ('Personnel', 'AuditLog'):
                self.assertIn('TamamRosterTable(',text,name)
                self.assertIn('LazyColumn(', (UI/'compose/TamamRosterTable.kt').read_text())
            else:
                self.assertIn('LazyColumn(',text,name)
            self.assertNotIn('AndroidView(',text,name)
    def test_correction_preserves_signed_preview_and_session(self):
        s=(UI/'CorrectionActivity.kt').read_text()
        for token in ('repo.previewPastCorrectionImpact(', 'expectedPreviewSignature = impact.signature', 'exceptionalClosedMonthOverride = request.exceptional', 'model.beginCommit(request, impact.signature, activeUser?.let { it.sessionOwnerId to it.authVersion })', 'onCancel = { model.cancelPreview(request) }'):
            self.assertIn(token,s)
        vm=(UI/'state/CorrectionViewModel.kt').read_text()
        for token in ('currentOwner != request.owner', 'acceptedSignature != signature', 'pending === request', 'user.role == UserRole.SUPER_ADMIN && user.isProtectedRoot', 'if (isPending(request)) resetApproval()'):
            self.assertIn(token,vm)
    def test_roster_actions_and_user_protection(self):
        p=(UI/'PersonnelActivity.kt').read_text()
        for token in ('showAddEmployeeDialog()', 'showRemoveEmployeesDialog()', 'showRejoinDialog()', 'showEditEmployeeDialog(emp)', 'showEmployeeProfileDialog(this@PersonnelActivity, emp.id)'):
            self.assertIn(token,p)
        u=(UI/'UsersActivity.kt').read_text()
        vm=(UI/'state/UsersViewModel.kt').read_text()
        for token in ('target.isProtectedRoot || target.role == UserRole.SUPER_ADMIN) return false', 'UserRole.ADMIN -> target.role == UserRole.SUPERVISOR', 'UserRole.SUPER_ADMIN -> true'):
            self.assertIn(token,vm)
        for token in ('model.canManage(u)', 'model.beginToggle(u, ownerNow())', 'repo.setUserActive(u.id, !u.isActive, u)'):
            self.assertIn(token,u)
    def test_excel_and_report_retained_confirmation(self):
        s=(UI/'ExcelImportActivity.kt').read_text()
        for token in ('model.state.collectAsState()', 'model.beginConfirmation(currentOwner())', 'onCancel = { model.cancelConfirmation(request) }', 'model.beginCommit(request, currentOwner())', 'repo.commitExcelImport(preview)', 'p.rejectedRows', 'p.unknownShiftRows', 'p.warningRows'):
            self.assertIn(token,s)
        r=(UI/'ReportsActivity.kt').read_text()
        for token in ('model.select(emp.id, checked)', 'model.toggleAll()', 'model.beginReport(activeUser?.let { it.sessionOwnerId to it.authVersion })', 'model.finishReport(request, result)', 'repo.generateReports(ids, from, to)', 'PdfRenderer('): self.assertIn(token,r)
    def test_calendar_historical_projection_and_backup_authorization(self):
        vm=(UI/'state/ReportsViewModel.kt').read_text()
        for token in ('selection !== request', 'report !== request', 'bound != currentOwner', 's.selectedIds.toList()', 's.copy(reportBusy = true)'):
            self.assertIn(token,vm)
        c=(UI/'CalendarAnalyticsActivity.kt').read_text()
        for token in ('rosterRow?.daySymbol(dNum)', 'r.daySymbol(day)', 'repo.getMonthlyRoster(month, employeeIdFilter = emp.id)', 'repo.getAnalytics(aStart, aEnd, shift, employee)', 'repo.getAnalytics(bStart, bEnd, shift, employee)'):
            self.assertIn(token,c)
        b=(UI/'BackupActivity.kt').read_text()
        for token in ('user.role != UserRole.SUPER_ADMIN', 'captureOwner()', 'requireOwner(owner)', 'repo.restoreEncryptedBackup(bytes, backupPass, ownerPassword)', 'phrase.trim() != "استعادة"'):
            self.assertIn(token,b)
if __name__=='__main__': unittest.main()
