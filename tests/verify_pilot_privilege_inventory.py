"""Offline regression tests for bounded catalog evidence and rollback."""
import importlib.util
from pathlib import Path
import sys
import unittest
from unittest.mock import MagicMock

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'server'))


@unittest.skipUnless(importlib.util.find_spec('jwt') and importlib.util.find_spec('cryptography'),
                     'JWT dependencies required by PostgreSQL acceptance')
class PrivilegeInventoryTests(unittest.TestCase):
    def setUp(self):
        from pilot_privilege_inventory import inventory_pilot_privileges, INVENTORY_SQL, MAX_ROWS
        from cloud_pilot_plan import ROLE, PilotConfigRejected
        self.audit,self.sql,self.limit,self.error=inventory_pilot_privileges,INVENTORY_SQL,MAX_ROWS,PilotConfigRejected
        self.conn=MagicMock(autocommit=False,closed=False)
        self.cur=self.conn.cursor.return_value.__enter__.return_value
        self.role=ROLE
        self.cur.fetchone.side_effect=[(ROLE,True,True,True,True,True,True),None]
        self.row=('column','public','fixture','id','SELECT',False)
        self.cur.fetchall.return_value=[self.row]

    def test_snapshot_and_rollback(self):
        self.assertEqual(self.audit(self.conn),(self.row,))
        self.assertEqual(self.cur.execute.call_args_list[0].args,
                         ('SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY',))
        self.assertEqual(self.cur.execute.call_args_list[-1].args,(self.sql,))
        self.conn.rollback.assert_called_once()
        self.conn.commit.assert_not_called()

    def test_overflow_invalid_and_duplicate_evidence(self):
        for rows in ([self.row]*(self.limit+1),[self.row,self.row],
                     [('column','public','fixture','id','SELECT',1)],
                     [('column','public','fixture','id','UNKNOWN',False)]):
            with self.subTest(count=len(rows)):
                self.cur.fetchone.side_effect=[(self.role,True,True,True,True,True,True),None]
                self.cur.fetchall.return_value=rows
                with self.assertRaises(self.error):
                    self.audit(self.conn)
        self.assertEqual(self.conn.rollback.call_count,4)
        self.conn.commit.assert_not_called()

    def test_unsafe_role_and_query_failure_are_opaque(self):
        self.cur.fetchone.side_effect=[(self.role,False,True,True,True,True,True)]
        with self.assertRaisesRegex(self.error,'^pilot privilege inventory rejected$'):
            self.audit(self.conn)
        self.cur.fetchall.assert_not_called()
        self.cur.fetchone.side_effect=[(self.role,True,True,True,True,True,True),None]
        self.cur.fetchall.side_effect=RuntimeError('private detail')
        with self.assertRaisesRegex(self.error,'^pilot privilege inventory rejected$'):
            self.audit(self.conn)
        self.assertEqual(self.conn.rollback.call_count,2)

    def test_failed_rollback_never_returns_success(self):
        self.conn.rollback.side_effect=RuntimeError('rollback failed')
        with self.assertRaises(self.error):
            self.audit(self.conn)


if __name__=='__main__':
    unittest.main()
