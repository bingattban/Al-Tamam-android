"""Exact privilege review tests; no network or grant changes."""
import importlib.util
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'server'))


@unittest.skipUnless(importlib.util.find_spec('jwt') and importlib.util.find_spec('cryptography'),
                     'JWT dependencies required by PostgreSQL acceptance')
class AllowlistTests(unittest.TestCase):
    def setUp(self):
        import pilot_privilege_review as review
        self.review=review
        self.a=('schema','public','public','','USAGE',False)
        self.b=('column','public','fixture','id','SELECT',False)
        self.approved=(self.a,self.b)

    def test_exact_order_independent_match(self):
        result=self.review.compare_privileges((self.b,self.a),approved=self.approved)
        self.assertTrue(result.matches)
        self.assertEqual((result.missing,result.unexpected,result.prohibited),((),(),()))

    def test_extra_and_missing_do_not_cancel_each_other(self):
        extra=('column','public','fixture','secret','SELECT',False)
        result=self.review.compare_privileges((self.a,extra),approved=self.approved)
        self.assertFalse(result.matches)
        self.assertEqual(result.missing,(self.b,))
        self.assertEqual(result.unexpected,(extra,))

    def test_grant_option_and_maintain_prohibited(self):
        for extra in (self.b[:-1]+(True,),
                      ('relation','public','fixture','','MAINTAIN',False),
                      ('relation','public','fixture','','TRUNCATE',False),
                      ('schema','public','public','','CREATE',False)):
            with self.subTest(extra=extra):
                observed=(self.a,extra) if extra[:5]==self.b[:5] else self.approved+(extra,)
                result=self.review.compare_privileges(observed,approved=self.approved)
                self.assertFalse(result.matches)
                self.assertEqual(result.prohibited,(extra,))
                with self.assertRaises(self.review.PilotConfigRejected):
                    self.review.compare_privileges(observed,approved=(extra,))

    def test_empty_duplicate_and_malformed_approval_rejected(self):
        for expected in ((),(self.a,self.a),(self.b,self.b[:-1]+(True,)),
                         (('column','public','fixture','','SELECT',False),),
                         (('schema','public','other','','USAGE',False),),
                         (('relation','public','fixture','','UNKNOWN',False),)):
            with self.subTest(expected=expected),self.assertRaises(self.review.PilotConfigRejected):
                self.review.compare_privileges(self.approved,approved=expected)

    def test_review_gate_does_not_accept_observed_as_approval(self):
        conn=Mock()
        with patch.object(self.review,'inventory_pilot_privileges',return_value=self.approved) as audit:
            with self.assertRaises(self.review.PilotConfigRejected):
                self.review.verify_reviewed_privileges(conn,approved=())
            audit.assert_not_called()
            self.assertTrue(self.review.verify_reviewed_privileges(conn,approved=self.approved).matches)
            audit.assert_called_once_with(conn)
            with self.assertRaisesRegex(self.review.PilotConfigRejected,'^pilot privilege review rejected$'):
                self.review.verify_reviewed_privileges(conn,approved=(self.a,))

    def test_routine_overload_identity_and_column_scope(self):
        routine=('routine','at_private','fence','uuid, text','EXECUTE',False)
        overload=('routine','at_private','fence','uuid','EXECUTE',False)
        result=self.review.compare_privileges((overload,),approved=(routine,))
        self.assertEqual(result.missing,(routine,))
        self.assertEqual(result.unexpected,(overload,))
        self.assertFalse(result.matches)


if __name__=='__main__':
    unittest.main()
