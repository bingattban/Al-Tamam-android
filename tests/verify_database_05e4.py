"""Guards for experimental cutover intent and lifecycle isolation."""
import unittest
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT/'app/src/main/java/com/altamam/app'
JOURNAL = MAIN/'security/DatabaseMigrationJournal.kt'
GATE = MAIN/'security/DatabaseLifecycleGate.kt'
PROBE = ROOT/'app/src/sqlcipherProbe/java/com/altamam/app/SqlcipherProbeInstrumentation.kt'

class LifecycleProtectionTests(unittest.TestCase):
    def test_independent_intent_precedes_activation(self):
        s = JOURNAL.read_text()
        self.assertIn('"${original.name}.cutover"', s)
        self.assertLess(s.index('publish(active, cutover)'), s.index('publish(active)'))
        self.assertIn('syncDirectory(parent)', s)
        self.assertIn('!exists(cutover)', s.split('fun begin()',1)[1].split('private fun verifyFiles',1)[0])
    def test_no_production_routing(self):
        for p in MAIN.rglob('*.kt'):
            if p != GATE:
                self.assertNotIn('DatabaseLifecycleGate(', p.read_text(), str(p))
    def test_probe_holds_leases_and_tests_joint_loss(self):
        s=PROBE.read_text()
        self.assertLess(s.index('gate.withDatabase'), s.index('AlTamamDbHelper(ctx, name)'))
        self.assertLess(s.index('gate.withMigration'), s.index('migration.begin()'))
        self.assertIn('check(File(dest.path + ".migration").delete())',s)
        self.assertIn('DatabaseMigrationJournal(source, dest).begin() }.isFailure',s)
    def test_gate_nonblocking_and_releases(self):
        s=GATE.read_text()
        self.assertEqual(s.count('lease.tryLock()'),2)
        self.assertEqual(s.count('finally { lease.unlock() }'),2)
        self.assertEqual(s.count('lock.readHoldCount == 0'),2)
