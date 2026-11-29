"""Source and runner contracts only; PostgreSQL contention is a separate gate."""
from pathlib import Path
from contextlib import contextmanager
from unittest.mock import Mock, patch
import re
import unittest
import run_cloud_sql_checks as gate
ROOT = Path(__file__).resolve().parents[1]
DDL = (ROOT/'server/schema_edit_conflict.sql').read_text()
PROBE = (ROOT/'tests/attendance_edit_contention.sql').read_text()
class AttendanceEditContention(unittest.TestCase):
    def body(self, name):
        return re.search(r'create function at_private\.'+name+r'\(.*?as \$\$(.*?)\$\$;', DDL,re.S)[1]
    def test_lock_order(self):
        begin = self.body('begin_attendance_edit')
        ticket = 'lock table at_private.attendance_edit_tickets in row exclusive mode nowait;'
        self.assertLess(begin.index('require_edit_scope'),begin.index(ticket))
        self.assertLess(begin.index(ticket),begin.index('insert into at_private.attendance_edit_tickets'))
        submit = self.body('submit_attendance_edit')
        role = 'lock table at_private.attendance_edit_roles in share row exclusive mode nowait;'
        self.assertLess(submit.index('lock table public.at_attendance'),submit.index(role))
        self.assertLess(submit.index(role),submit.index(ticket))
        self.assertLess(submit.index(ticket),submit.index('for update nowait'))
        self.assertLess(submit.index(role),submit.index('left join at_private.attendance_edit_roles'))
        capture = self.body('capture_attendance_role')
        self.assertLess(capture.index('lock table at_private.attendance_edit_roles in row exclusive mode nowait;'),capture.index('insert into'))
    def test_probe_rejects_wrong_error_and_checks_replay(self):
        self.assertEqual(PROBE.count('exception when lock_not_available'),3)
        for term in ('SQLERRM not like', 'set local lock_timeout = 0', "set local statement_timeout = '5s'", 'contention left partial changes','unblocked replay failed','blocked role capture accepted','blocked begin accepted'):
            self.assertIn(term,PROBE)
        self.assertNotIn('when others',PROBE)
        self.assertTrue(PROBE.strip().endswith('rollback;'))
    def test_runner_releases_both_blockers_before_recovery(self):
        events=[]
        @contextmanager
        def hold(connect, relation):
            events.append(('hold',relation)); yield; events.append(('release',relation))
        def sql(*args,**kwargs): events.append(args[1] if args else 'empty')
        with patch.object(gate,'hold_audit_lock',hold),patch('builtins.print'):
            gate.check_edit_contention(sql,Mock())
        self.assertEqual(events,[('hold','at_private.attendance_edit_tickets'),'blocker=attendance_edit_tickets',('release','at_private.attendance_edit_tickets'),('hold','at_private.attendance_edit_roles'),'blocker=attendance_edit_roles',('release','at_private.attendance_edit_roles'),'blocker=none','empty'])
    def test_blocker_allowlist(self):
        connect=Mock()
        with self.assertRaises(ValueError):
            with gate.hold_audit_lock(connect,'unexpected'): pass
        connect.assert_not_called()
