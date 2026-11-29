"""Migration protocol source guards. No Android execution is implied."""
import unittest
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT/'app/src/main/java/com/altamam/app'
PROBE = ROOT/'app/src/sqlcipherProbe/java/com/altamam/app/SqlcipherProbeInstrumentation.kt'
JOURNAL = MAIN/'security/DatabaseMigrationJournal.kt'

class MigrationJournalTests(unittest.TestCase):
    def test_not_wired_into_production(self):
        for p in MAIN.rglob('*.kt'):
            if p != JOURNAL:
                self.assertNotIn('DatabaseMigrationJournal', p.read_text(), str(p))
    def test_cutover_is_durable_and_locked(self):
        s = JOURNAL.read_text()
        for token in ['f.channel.lock()', 'it.fd.sync()', 'StandardCopyOption.ATOMIC_MOVE', 'syncDirectory()', 'syncFile(encrypted)', 'Stage.PREPARING', 'Stage.VERIFIED', 'Stage.ACTIVE']:
            self.assertIn(token, s)
        self.assertNotIn('original.delete', s)
        self.assertNotIn('encrypted.delete', s)
    def test_active_has_no_plaintext_fallback(self):
        active = JOURNAL.read_text().split('fun selectActive(',1)[1].split('companion object',1)[0]
        self.assertIn('check(record.stage == Stage.ACTIVE && read(cutover) == record)', active)
        self.assertIn('validate(encrypted)', active)
        self.assertNotIn('original', active)
    def test_probe_checks_real_key_and_isolated_cutover(self):
        s = PROBE.read_text()
        for token in ['migration.begin()', 'resumed.markVerified', 'cutover.activate', 'selectActive(::validateEncrypted)', 'store.loadExisting()', 'digestFile(source).contentEquals(sourceBefore)', 'probe_${UUID.randomUUID()}']:
            self.assertIn(token, s)
        self.assertNotIn('altamam_local.db', s)
