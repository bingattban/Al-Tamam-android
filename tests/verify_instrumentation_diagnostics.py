"""Instrumentation diagnostics must preserve the complete original device suite."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "app/src/androidTest/java/com/altamam/app/FoundationInstrumentation.kt"
EXPECTED = ["exerciseFreshDatabase","exerciseUpgrade","ReminderMigrationChecks","exerciseCorruptionPreservation","RepositoryFoundationChecks","RepositoryAttendanceChecks","MandatoryAttendanceChecks","MandatorySecondChecks","MembershipInstrumentationChecks","QuickAttendanceInstrumentationChecks","PreLinkRequirementsChecks","exerciseArabicPdf","exerciseBackupDirectoryDurability","exerciseExcelXmlSecurity","exerciseSyncKeyStore","MigrationApprovalKeyChecks"]

class InstrumentationDiagnostics(unittest.TestCase):
    def test_all_named_checks_are_still_executed_in_order(self):
        source = SOURCE.read_text()
        actual = re.findall(r'^\s*runCheck\("([^"]+)", "[a-z-]+"\) \{', source, re.MULTILINE)
        self.assertEqual(actual, EXPECTED)
        self.assertLess(source.index('if (targetContext.packageName != "com.altamam.app.acceptance")'), source.index('runCheck("exerciseFreshDatabase",'))
        self.assertLess(source.index('runCheck("MigrationApprovalKeyChecks",'), source.index('finish(Activity.RESULT_OK, result)'))

    def test_diagnostics_do_not_convert_failure_into_success(self):
        source = SOURCE.read_text()
        runner = source.split('private fun runCheck(', 1)[1].split('override fun onStart()', 1)[0]
        self.assertLess(runner.index('CI_CHECK_START:'), runner.index('action()'))
        self.assertLess(runner.index('action()'), runner.index('CI_CHECK_PASS:'))
        self.assertNotIn('catch', runner)
        failure = source.split('catch (e: Throwable)', 1)[1].split('private fun exerciseSyncKeyStore', 1)[0]
        self.assertIn('FAIL: $activeCheck', failure)
        self.assertIn('stackTrace', failure)
        self.assertIn('finish(Activity.RESULT_CANCELED, result)', failure)
        self.assertNotIn('RESULT_OK', failure)
