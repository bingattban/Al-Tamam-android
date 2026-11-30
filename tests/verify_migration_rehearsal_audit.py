import copy
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock
sys.path.insert(0, str(Path(__file__).resolve().parents[1]/'server'))
from migration_rehearsal_audit import audit_report
from migration_destination_read import DestinationRejected
from migration_destination_write import rehearse_with_retry
from verify_migration_destination_rehearsal import fixture, encode, connection


class RehearsalAuditTests(unittest.TestCase):
    def setUp(self):
        self.raw, self.pin = encode(fixture())
        with tempfile.TemporaryDirectory() as tmp:
            self.report = rehearse_with_retry(self.raw,self.pin,database='altamam_rehearsal_test',socket_dir=tmp,connect=Mock(side_effect=[connection(),connection()]))

    def test_valid_report_is_not_acceptance(self):
        r = audit_report(self.raw,self.pin,self.report)
        self.assertTrue(r['report_consistent'])
        self.assertEqual(r['table_count'],30)
        self.assertEqual(r['row_count'],2)
        for flag in ('independently_authenticated','phase_closed','write_authorized','deployment_authorized'):
            self.assertIs(r[flag],False)

    def test_flags_and_attempt_count_fail_closed(self):
        for key, value in [('committed',True),('write_authorized',1),('readback_verified',False),('rollback_verified',1),('attempts',True),('attempts',4),('mode','production'),('plan_sha256','b'*64)]:
            with self.subTest(key=key,value=value):
                r=dict(self.report,**{key:value})
                with self.assertRaises(DestinationRejected): audit_report(self.raw,self.pin,r)

    def test_reject_missing_extra_or_wrong_counts(self):
        for change in (lambda c:c.pop('at_months'),lambda c:c.update(other=0),lambda c:c.update(at_shifts=True),lambda c:c.update(at_shifts=0)):
            r=copy.deepcopy(self.report);change(r['counts'])
            with self.assertRaises(DestinationRejected): audit_report(self.raw,self.pin,r)

    def test_reject_other_plan_or_unknown_report_fields(self):
        p=fixture();p['tables']['at_shifts'][0]['name']='different';raw,pin=encode(p)
        with self.assertRaises(DestinationRejected):audit_report(raw,pin,self.report)
        with self.assertRaises(DestinationRejected):audit_report(self.raw,self.pin,dict(self.report,accepted=True))

if __name__ == '__main__': unittest.main()
