#!/usr/bin/env python3
"""Scope-limited C01/C06 closure contracts; not a replacement for real Android device testing."""
from pathlib import Path
import re, unittest

R=Path(__file__).resolve().parents[1]
BASE=R/'app/src/main/java/com/altamam/app'
REPO=(BASE/'data/AlTamamRepository.kt').read_text()
APP=(BASE/'AlTamamApp.kt').read_text()
SCHED=(BASE/'util/RolloverScheduler.kt').read_text()
MANIFEST=(R/'app/src/main/AndroidManifest.xml').read_text()

class Closure(unittest.TestCase):
    def test_duplicate_name_read_is_authenticated(self):
        method=REPO.split('    override fun checkDuplicateFullName(',1)[1].split('    override fun addEmployee(',1)[0]
        self.assertIn('requireActiveSession()', method.split('dbHelper.readableDatabase')[0])
    def test_no_public_raw_database_escape_hatch(self):
        self.assertNotIn('fun getReadableDatabase()', REPO)
        self.assertNotRegex(REPO, r'fun\s+\w+\([^)]*\)\s*:\s*SQLiteDatabase\b')
    def test_no_externally_exposed_db_helper_on_application(self):
        self.assertIn('private lateinit var dbHelper: AlTamamDbHelper', APP)
    def test_authenticated_rollover_requires_valid_session(self):
        method=REPO.split('    override fun runAutoRolloverIfNeeded(',1)[1].split('    internal fun runTrustedScheduledRollover(',1)[0]
        self.assertIn('requireActiveSession()', method)
        self.assertIn('return executeAutoRolloverIfNeeded(targetEndDate)', method)
    def test_trusted_schedule_has_no_external_arguments(self):
        self.assertIn('internal fun runTrustedScheduledRollover(): Int = executeAutoRolloverIfNeeded(DateUtils.today())', REPO)
        self.assertIn('private fun executeAutoRolloverIfNeeded(targetEndDate: LocalDate)',REPO)
    def test_receiver_not_exported(self):
        self.assertRegex(MANIFEST,r'<receiver\s+android:name="\.util\.MidnightRolloverReceiver"\s+android:exported="false"')
    def test_receiver_action_validated_and_immutable(self):
        self.assertIn('PendingIntent.FLAG_IMMUTABLE',SCHED)
        self.assertIn('RolloverScheduler.ACTION_DAILY_ROLLOVER ->',SCHED)
        self.assertIn('Intent.ACTION_BOOT_COMPLETED ->',SCHED)
        self.assertIn('else -> Unit',SCHED)
    def test_only_internal_receiver_uses_trusted_route(self):
        production=list(BASE.rglob('*.kt'))
        callers=[str(p.relative_to(BASE)) for p in production if 'runTrustedScheduledRollover()' in p.read_text()]
        self.assertEqual(set(callers), {'AlTamamApp.kt', 'data/AlTamamRepository.kt'})
        self.assertIn('rolloverExecutor.execute', APP)
        self.assertIn('AlTamamApp.instance.requestRolloverCatchUp()', SCHED)
        self.assertNotIn('runTrustedScheduledRollover()', SCHED)
    def test_offline_local_only(self):
        self.assertIn('localBootstrapPermitted()', REPO)
        self.assertIn('FLAG_DEBUGGABLE', REPO)
        self.assertNotIn('SupabaseClient(', REPO)

if __name__=='__main__': unittest.main(verbosity=2)
