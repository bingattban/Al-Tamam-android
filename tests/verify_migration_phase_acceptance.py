import unittest
import sys
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT/'server'))
from migration_phase_acceptance import acceptance_inventory, REQUIREMENTS
from cloud_readiness_review import review

class MigrationPhaseAcceptanceTests(unittest.TestCase):
    def test_inventory_is_stable_and_phase_specific(self):
        result=acceptance_inventory(source_review_passed=True)
        self.assertEqual([p['phase'] for p in result['phases']], [127,128])
        self.assertEqual([len(p['open_requirements']) for p in result['phases']], [4,4])
        self.assertEqual(len({r[1] for r in REQUIREMENTS}),8)
        self.assertTrue(all(r[3] for r in REQUIREMENTS))
    def test_local_success_does_not_close_or_authorize(self):
        for source in (True,False,None,'PASS',1):
            result=acceptance_inventory(source_review_passed=source)
            self.assertIs(result['source_review_passed'],source is True)
            self.assertTrue(all(not p['closed'] for p in result['phases']))
            for flag in ('phase_129_allowed','write_authorized','deployment_authorized'):
                self.assertFalse(result[flag])
    def test_readiness_contains_inventory_and_remains_blocked(self):
        result=review(ROOT)
        self.assertTrue(result['source_review_passed'])
        self.assertFalse(result['cloud_ready'])
        self.assertEqual(result['migration_phase_acceptance'],acceptance_inventory(source_review_passed=True))
