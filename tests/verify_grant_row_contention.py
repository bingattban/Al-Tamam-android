"""Source contracts and runner simulations; PostgreSQL execution is a separate gate."""
from pathlib import Path
from contextlib import contextmanager
from unittest.mock import Mock, patch
import re
import unittest
import run_cloud_sql_checks as gate

ROOT = Path(__file__).resolve().parents[1]
DDL = (ROOT/'server/schema_grant_sync.sql').read_text()
PROBE = (ROOT/'tests/grant_row_contention.sql').read_text()


class GrantRowContention(unittest.TestCase):
    def test_parent_row_reservations_before_mutation_only(self):
        body = DDL.split('create function at_private.apply_grant_sync(',1)[1]
        reservations = re.findall(r'perform 1 from public\.(at_\w+).*?for key share nowait;',body,re.S)
        self.assertEqual(reservations,list(gate.GRANT_ROW_BLOCKERS))
        self.assertLess(body.index('return p_grant;'), body.index('perform 1 from public.at_organizations'))
        self.assertLess(body.index('grant status not confirmed'),body.index('perform 1 from public.at_organizations'))
        self.assertLess(body.index('perform 1 from public.at_statuses'), body.index('insert into public.at_leave_permission_grants'))
        self.assertIn('order by e.id for key share nowait;',body)
        self.assertIn('if p_shift is not null then\n        perform 1 from public.at_shifts',body)
        self.assertEqual(body.count('for key share nowait;'),5)
        self.assertIn('m.organization_id=p_org and m.user_id=p_actor for key share nowait',body)
        self.assertIn('e.organization_id=p_org and e.id=any(member_ids)',body)
        self.assertIn('s.organization_id=p_org and s.id=status_key for key share nowait',body)

    def test_probe_checks_exact_failure_and_all_mutations(self):
        self.assertIn(gate.GRANT_PROBE_ORG,PROBE)
        self.assertIn('exception when lock_not_available',PROBE)
        self.assertIn("SQLERRM not like '%'||blocker||'%'",PROBE)
        self.assertIn("set local statement_timeout = '5s'",PROBE)
        self.assertIn('set local lock_timeout = 0',PROBE)
        self.assertNotIn('when others',PROBE)
        self.assertIn('grant contention left partial changes',PROBE)
        for relation in ('public.at_leave_permission_grants','public.at_leave_permission_members','public.at_attendance','public.at_audit_logs','at_private.grant_receipts','at_private.grant_receipt_members'):
            self.assertIn('exists(select 1 from '+relation+')',PROBE)
        self.assertIn('array[e2,e1]',PROBE)
        self.assertIn('array[e1,e2]',PROBE)
        self.assertIn('unblocked grant replay failed',PROBE)
        self.assertTrue(PROBE.strip().endswith('rollback;\n\\endif'))
        for relation,statement in gate.GRANT_ROW_BLOCKERS.items():
            self.assertIn('public.'+relation,statement)
            self.assertTrue(statement.endswith('for update;'))
            self.assertIn(gate.GRANT_PROBE_ORG,statement)

    def test_runner_order_and_cleanup(self):
        events=[]
        @contextmanager
        def hold(connect,statement):
            events.append(('hold',statement)); yield; events.append(('release',statement))
        def sql(*args,**kwargs):
            events.append(args[3] if args else kwargs['input'])
        with patch.object(gate,'hold_sql_blocker',hold), patch('builtins.print'):
            gate.check_grant_row_contention(sql,Mock())
        expected=[gate.EMPTY_CHECK,'blocker=none']
        for rel,stmt in gate.GRANT_ROW_BLOCKERS.items():
            expected.extend([('hold',stmt),'blocker='+rel,('release',stmt)])
        expected.extend(['blocker=none','truncate public.at_organizations, auth.users cascade;',gate.EMPTY_CHECK])
        self.assertEqual(events,expected)

    def test_runner_cleans_seed_on_probe_failure(self):
        events=[]
        @contextmanager
        def hold(connect,statement):
            try: yield
            finally: events.append('released')
        def sql(*args,**kwargs):
            if args and 'seed=false' in args:
                raise RuntimeError('probe failed')
            events.append(args[1] if args else kwargs['input'])
        with patch.object(gate,'hold_sql_blocker',hold):
            with self.assertRaisesRegex(RuntimeError,'probe failed'):
                gate.check_grant_row_contention(sql,Mock())
        self.assertEqual(events,[gate.EMPTY_CHECK,'seed=true','released','truncate public.at_organizations, auth.users cascade;'])
