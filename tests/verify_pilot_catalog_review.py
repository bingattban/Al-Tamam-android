"""Offline evidence comparison and fail-closed transaction regression tests."""
import importlib.util
from pathlib import Path
import sys
import unittest
from unittest.mock import MagicMock,patch

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'server'))


@unittest.skipUnless(importlib.util.find_spec('jwt') and importlib.util.find_spec('cryptography'),
                     'JWT dependencies required by PostgreSQL acceptance')
class CatalogReviewTests(unittest.TestCase):
    def setUp(self):
        import pilot_catalog_review as review
        from cloud_pilot_plan import ROLE
        self.r=review
        self.role=ROLE
        self.schemas=('fixture',)
        self.rows=[('schema','fixture','fixture','','{"owner":"owner"}'),
                   ('table','fixture','items','','{"rls":true,"force":false}'),
                   ('policy','fixture','items','read','{"using":"id = 1"}'),
                   ('routine','fixture','lookup','integer','{"definition":"select 1","definer":false}')]
        self.conn=MagicMock(autocommit=False,closed=False)
        self.cur=self.conn.cursor.return_value.__enter__.return_value
        self.cur.fetchone.side_effect=[(ROLE,True,True,True,True,True,True),None]
        self.cur.fetchall.return_value=self.rows

    def evidence(self,rows):
        return self.r.fingerprint(rows,schemas=self.schemas)

    def test_stable_order_and_json_format(self):
        base=self.evidence(self.rows)
        changed=list(reversed(self.rows))
        changed[-1]=changed[-1][:-1]+(' { "owner" : "owner" } ',)
        self.assertEqual(base,self.evidence(changed))
        self.assertNotIn('select 1',repr(base))

    def test_policy_table_routine_drift_changes_digest(self):
        base=self.evidence(self.rows)
        for index,value in ((1,'{"rls":false,"force":false}'),
                            (2,'{"using":"true"}'),
                            (3,'{"definition":"select 2","definer":true}')):
            changed=self.rows[:]
            changed[index]=changed[index][:-1]+(value,)
            self.assertNotEqual(base.sha256,self.evidence(changed).sha256)

    def test_missing_scope_and_duplicate_rejected(self):
        for rows in (self.rows[1:],self.rows+[self.rows[0]],
                     self.rows+[('table','other','items','','{}')]):
            with self.assertRaises(self.r.PilotConfigRejected):
                self.evidence(rows)
        with self.assertRaises(self.r.PilotConfigRejected):
            self.r.fingerprint(self.rows,schemas=('pg_catalog',))

    def test_read_only_snapshot_and_rollback(self):
        self.assertEqual(self.r.inventory_catalog(self.conn,schemas=self.schemas),
                         self.evidence(self.rows))
        self.assertEqual(self.cur.execute.call_args_list[0].args,
                         ('SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY',))
        self.assertEqual(self.cur.execute.call_args_list[1].args,
                         ('SET LOCAL search_path = pg_catalog',))
        self.conn.rollback.assert_called_once()
        self.conn.commit.assert_not_called()

    def test_review_requires_independent_digest(self):
        expected=self.evidence(self.rows)
        with patch.object(self.r,'inventory_catalog',return_value=expected) as audit:
            with self.assertRaises(self.r.PilotConfigRejected):
                self.r.verify_reviewed_catalog(self.conn,approved_sha256='',schemas=self.schemas)
            audit.assert_not_called()
            self.assertEqual(self.r.verify_reviewed_catalog(self.conn,approved_sha256=expected.sha256,
                                                            schemas=self.schemas),expected)
            with self.assertRaises(self.r.PilotConfigRejected):
                self.r.verify_reviewed_catalog(self.conn,approved_sha256='0'*64,schemas=self.schemas)

    def test_failed_query_and_rollback_reject(self):
        self.cur.fetchall.side_effect=RuntimeError('private detail')
        with self.assertRaisesRegex(self.r.PilotConfigRejected,'^pilot catalog inventory rejected$'):
            self.r.inventory_catalog(self.conn,schemas=self.schemas)
        self.conn.rollback.assert_called_once()
        self.cur.fetchone.side_effect=[(self.role,True,True,True,True,True,True),None]
        self.cur.fetchall.side_effect=None
        self.conn.rollback.side_effect=RuntimeError('rollback failed')
        with self.assertRaises(self.r.PilotConfigRejected):
            self.r.inventory_catalog(self.conn,schemas=self.schemas)


if __name__=='__main__':
    unittest.main()
