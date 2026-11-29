"""Source contracts; not Android transaction runtime tests."""
import unittest
from pathlib import Path
P=Path(__file__).resolve().parents[1]/'app/src/main/java/com/altamam/app'
R=(P/'data/AlTamamRepository.kt').read_text()
C=(P/'data/local/AttendanceCorrectionPlanner.kt').read_text()
def body(name):
    return R.split('override fun '+name+'(',1)[1].split('\n    override fun ',1)[0]
class Attendance06D(unittest.TestCase):
    def test_correction_day_captured_under_lock_and_checked_before_success(self):
        for name,lock in [('previewPastCorrectionImpact','db.beginTransaction()'),('applyPastCorrection','beginAuditedTransaction(db)')]:
            b=body(name)
            self.assertLess(b.index(lock),b.index('val today = DateUtils.today()'))
            self.assertLess(b.index('if (DateUtils.today() != today)'),b.index('db.setTransactionSuccessful()'))
    def test_daily_preview_token_binds_official_day(self):
        b=body('previewDailyApproval')
        self.assertIn('leaveScopeShiftId, previewToday, fullShiftId)',b)
        self.assertIn('officialDate.toString()',b)
        self.assertLess(b.index('if (DateUtils.today() != previewToday)'),b.index('db.setTransactionSuccessful()'))
    def test_daily_commit_checks_same_date_before_success(self):
        b=body('approveDailyStatus')
        self.assertLess(b.index('beginAuditedTransaction(db)'),b.index('val commitToday = DateUtils.today()'))
        self.assertIn('leaveScopeShiftId, commitToday, fullShiftId)',b)
        self.assertLess(b.index('if (DateUtils.today() != commitToday)'),b.index('db.setTransactionSuccessful()'))
    def test_rollover_watermark_failure_aborts(self):
        b=R.split('private fun executeAutoRolloverIfNeeded(',1)[1].split('override fun getHomeData',1)[0]
        self.assertIn('val watermarkResult = db.insertWithOnConflict',b)
        self.assertLess(b.index('if (watermarkResult == -1L) throw DomainException'),b.rindex('db.setTransactionSuccessful()'))
    def test_correction_binds_membership_and_grant_details(self):
        for t in ('fingerprint.add("membership", correctionPeriod.startDate, correctionPeriod.endDate)', 'covering?.grantType, covering?.reason', 'endedYesterday?.type, endedYesterday?.reason','row?.approvedByName, row?.approvedAt','fingerprint.finish()'):
            self.assertIn(t,C)
        self.assertNotIn('StringBuilder()',C)
