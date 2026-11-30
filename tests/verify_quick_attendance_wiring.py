from pathlib import Path
import unittest
D=Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app'
R=(D/'data/AlTamamRepository.kt').read_text()
U=(D/'ui/QuickAttendanceDialog.kt').read_text()
S=(D/'ui/state/QuickAttendanceState.kt').read_text()
class QuickWiring(unittest.TestCase):
    def test_atomic_and_stale_guard(self):
        s=R.split('override fun commitQuickAttendance',1)[1].split('override fun getEmployeeAttendanceInRange',1)[0]
        self.assertLess(s.index('db.beginTransaction()'),s.index('buildQuickPreview'))
        self.assertLess(s.index('fresh != preview'),s.index('approveDailyStatus('))
        self.assertLess(s.index('applyPastCorrection('),s.index('db.setTransactionSuccessful()'))
        self.assertIn('finally { db.endTransaction() }',s)
        self.assertIn('verifyTransactionActor(db, actor)',s)
    def test_historical_and_protected(self):
        s=R.split('private fun buildQuickPreview',1)[1].split('override fun commitQuickAttendance',1)[0]
        for marker in ['isWithinStandardCorrectionWindow','getEmployeeSnapshotAsOf','listEmployeesForReporting(date, date)','findGrantCovering','alreadyApproved = true','grantRequired = true','duplicates','previewPastCorrectionImpact','previewDailyApproval']:
            self.assertIn(marker,s)
    def test_ui_confirmation_and_nonexport(self):
        self.assertIn('private val host: BaseAuthActivity',U)
        self.assertIn('host.runAuthorizedTask({ repo.previewQuickAttendance',U)
        self.assertIn('host.runAuthorizedTask({ repo.commitQuickAttendance',U)
        self.assertIn('s.input != p.input',S)
        self.assertIn('s.confirmation !== p',S)
        daily = (D/'ui/DailyAttendanceActivity.kt').read_text()
        self.assertIn('QuickAttendanceDialog(this, repo',daily)
        self.assertIn('Text("تمام سريع")',daily)
        self.assertIn('onClick = { showQuickAttendance() }',daily)
        self.assertNotIn('QuickAttendance', (D/'ui/ManagementFragment.kt').read_text())
        self.assertNotIn('QuickAttendanceActivity', (D.parents[3]/'AndroidManifest.xml').read_text())
        self.assertFalse((D/'ui/QuickAttendanceActivity.kt').exists())
    def test_dialog_lifecycle(self):
        daily = (D/'ui/DailyAttendanceActivity.kt').read_text()
        self.assertIn('quickDialog?.close()', daily)
        self.assertIn('if (approvalBusy || quickDialog != null || state.dataLoading || state.dataError != null)',daily)
        self.assertIn('onDismissRequest = { if (!busy) close() }', U)
        self.assertIn('quickDialog?.Content()', daily)
        self.assertIn('reading !== request || mutable.value.closed', S)
        self.assertIn('writing !== request || mutable.value.closed', S)
        self.assertIn('model.close()', U)
        self.assertIn('dismissOnBackPress = !busy', U)
        self.assertIn('SecureFlagPolicy.SecureOn', U)
        self.assertIn('onApproved(count)', U)
if __name__=='__main__': unittest.main()
