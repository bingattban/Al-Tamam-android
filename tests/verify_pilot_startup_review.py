"""Offline startup review regression tests."""
import importlib.util
import json
from pathlib import Path
import sys
import unittest
from unittest.mock import MagicMock,Mock

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'server'))


@unittest.skipUnless(importlib.util.find_spec('jwt') and importlib.util.find_spec('cryptography'),
                     'JWT dependencies required by PostgreSQL acceptance')
class StartupReviewTests(unittest.TestCase):
    def setUp(self):
        import pilot_startup_review as review
        from pilot_catalog_review import fingerprint
        from cloud_pilot_plan import ROLE
        self.r=review
        self.ref='x'*20
        self.rows=[('schema','at_pilot_exec','at_pilot_exec','','USAGE',False),
                   ('routine','at_pilot_exec','fence_normal','fixture','EXECUTE',False),
                   ('routine','at_pilot_exec','fence_override','fixture','EXECUTE',False)]
        self.catalog=[('schema',s,s,'','{"owner":"fixture"}') for s in review.SCHEMAS]
        self.approval=review.StartupApproval(self.ref,tuple(self.rows),
                    fingerprint(self.catalog,schemas=review.SCHEMAS).sha256)
        self.conn=MagicMock(autocommit=False,closed=False)
        self.cur=self.conn.cursor.return_value.__enter__.return_value
        self.cur.fetchone.side_effect=[(ROLE,True,True,True,True,True,True),None,(True,True),None]
        self.cur.fetchall.side_effect=[self.rows,self.catalog]

    def test_single_snapshot_and_close(self):
        factory=Mock(return_value=self.conn)
        self.r.review_connection(factory,approval=self.approval,project_ref=self.ref)
        factory.assert_called_once_with()
        self.assertEqual(self.cur.execute.call_args_list[0].args,
                         ('SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY',))
        self.assertEqual(self.cur.execute.call_args_list[1].args,('SET LOCAL search_path = pg_catalog',))
        self.conn.rollback.assert_called_once()
        self.conn.close.assert_called_once()
        self.conn.commit.assert_not_called()

    def test_drift_denied_and_closed(self):
        self.cur.fetchall.side_effect=[self.rows,self.catalog+[('table','public','extra','','{}')]]
        with self.assertRaises(self.r.PilotConfigRejected):
            self.r.review_connection(Mock(return_value=self.conn),approval=self.approval,project_ref=self.ref)
        self.conn.rollback.assert_called_once()
        self.conn.close.assert_called_once()

    def test_wrong_project_and_direct_table_grant_rejected_before_connect(self):
        factory=Mock()
        for approval,ref in ((self.approval,'y'*20),
            (self.r.StartupApproval(self.ref,tuple(self.rows)+
              (('relation','public','items','','SELECT',False),),self.approval.catalog_sha256),self.ref)):
            with self.assertRaises(self.r.PilotConfigRejected):
                self.r.review_connection(factory,approval=approval,project_ref=ref)
        factory.assert_not_called()

    def test_approval_parser_rejects_duplicates_and_missing_wrapper(self):
        value=dict(version=1,project_ref=self.ref,privileges=self.rows,catalog_sha256=self.approval.catalog_sha256)
        self.assertEqual(self.r.parse_approval(json.dumps(value).encode(),project_ref=self.ref).privileges,
                         tuple(sorted(self.rows)))
        for data in (b'{"version":1,"version":1}',json.dumps(dict(value,privileges=self.rows[:2])).encode()):
            with self.assertRaises(self.r.PilotConfigRejected):
                self.r.parse_approval(data,project_ref=self.ref)

    def test_excess_grant_rejected(self):
        self.cur.fetchall.side_effect=[self.rows+[('database','','postgres','','TEMPORARY',False)]]
        with self.assertRaises(self.r.PilotConfigRejected):
            self.r.verify_startup_review(self.conn,approval=self.approval,project_ref=self.ref)
        self.conn.rollback.assert_called_once()

    def test_failed_rollback_denied_and_connection_closed(self):
        self.conn.rollback.side_effect=RuntimeError('rollback failed')
        with self.assertRaises(self.r.PilotConfigRejected):
            self.r.review_connection(Mock(return_value=self.conn),approval=self.approval,project_ref=self.ref)
        self.conn.close.assert_called_once()


if __name__=='__main__':
    unittest.main()
