"""Source checks and real subprocess handshakes; no PostgreSQL execution here."""
from pathlib import Path
import re
import subprocess
import sys
import unittest
from unittest.mock import Mock, patch
import run_cloud_sql_checks as gate

ROOT = Path(__file__).resolve().parents[1]
DDL = (ROOT/'server/schema_reminder_notes.sql').read_text()
PROBE = (ROOT/'tests/reminder_audit_contention.sql').read_text()


class ReminderAuditContention(unittest.TestCase):
    def test_audit_lock_precedes_note_mutations_only(self):
        for name in ('dispatch_reminder_note','dispatch_reminder_state'):
            body = re.search(r'^create function at_private\.'+name+r'\(.*?as \$\$(.*?)\$\$;', DDL,re.M|re.S)[1]
            audit = body.index('lock table public.at_audit_logs in row exclusive mode nowait;')
            notes = body.index('lock table public.at_reminder_notes in share row exclusive mode nowait;')
            self.assertLess(body.index('require_verified_context'), audit)
            self.assertLess(audit, notes)
            self.assertLess(notes, body.index('insert into public.at_audit_logs'))
            self.assertLess(notes, min(m.start() for m in re.finditer(r'(insert into|update) public.at_reminder_notes',body)))
        read = DDL.split('create function at_private.dispatch_reminder_read(',1)[1]
        self.assertNotIn('at_audit_logs',read)

    def test_probe_distinguishes_lock_failure_from_timeout_and_other_errors(self):
        for term in ("set local statement_timeout = '5s'", 'set local lock_timeout = 0',
                     'exception when lock_not_available', "SQLERRM not like '%at_audit_logs%'",
                     'contention left partial changes','unblocked reminder mutations failed',
                     'independent acknowledgement failed'):
            self.assertIn(term,PROBE)
        self.assertEqual(PROBE.count('exception when lock_not_available'),2)
        self.assertTrue(PROBE.strip().endswith('rollback;'))
        self.assertNotIn('when others',PROBE)

    def fake_connection(self, code):
        children=[]
        def connect():
            p=subprocess.Popen([sys.executable,'-u','-c',code],stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
            children.append(p)
            return p
        return connect,children

    def test_blocker_handshake_and_order(self):
        connect,children=self.fake_connection("import sys; assert 'share row exclusive' in sys.stdin.readline(); assert 'AUDIT_LOCK_READY' in sys.stdin.readline(); print('AUDIT_LOCK_READY',flush=True); assert sys.stdin.readline().strip()=='rollback;'; assert sys.stdin.readline().strip()=='\\\\q'")
        def probe(*args,**kwargs):
            if 'blocked=true' in args: self.assertIsNone(children[0].poll())
            elif 'blocked=false' in args: self.assertEqual(children[0].poll(),0)
        sql=Mock(side_effect=probe)
        with patch('builtins.print'):
            gate.check_reminder_audit_contention(sql,connect)
        self.assertEqual(sql.call_count,3)
        self.assertEqual(sql.call_args.kwargs['input'],gate.EMPTY_CHECK)
        self.assertEqual(children[0].returncode,0)

    def test_blocker_is_reaped_on_probe_failure(self):
        connect,children=self.fake_connection("import sys; sys.stdin.readline(); sys.stdin.readline(); print('AUDIT_LOCK_READY',flush=True); sys.stdin.read()")
        sql=Mock(side_effect=RuntimeError('probe failed'))
        with self.assertRaisesRegex(RuntimeError,'probe failed'):
            gate.check_reminder_audit_contention(sql,connect)
        self.assertEqual(sql.call_count,1)
        self.assertIsNotNone(children[0].poll())

    def test_missing_readiness_does_not_run_probe(self):
        connect,children=self.fake_connection("import sys; sys.stdin.readline(); sys.stdin.readline(); print('error',flush=True); sys.exit(1)")
        sql=Mock()
        with self.assertRaisesRegex(RuntimeError,'exited before readiness'):
            gate.check_reminder_audit_contention(sql,connect)
        sql.assert_not_called()
        self.assertIsNotNone(children[0].poll())
