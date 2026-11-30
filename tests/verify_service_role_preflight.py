"""Source contract and runner behavior. PostgreSQL execution is a separate gate."""
from pathlib import Path
import subprocess
import unittest
from unittest.mock import Mock, patch
import run_cloud_sql_checks as gate

ROOT = Path(__file__).resolve().parents[1]
SQL = (ROOT / 'tests/service_role_preflight.sql').read_text().lower()

class ServiceRolePreflightTests(unittest.TestCase):
    def test_read_only_and_fail_closed(self):
        self.assertIn('begin isolation level repeatable read read only;', SQL)
        self.assertIn('set local search_path = pg_catalog;', SQL)
        self.assertIn("rolname::text = :'candidate_role'", SQL)
        self.assertIn('candidate missing', SQL)
        self.assertIn('final pilot schema missing', SQL)
        self.assertIn('count(*)=0 as preflight_ok', SQL)
        self.assertIn(r'\if :preflight_ok', SQL)
        self.assertIn("raise exception 'service role preflight rejected'", SQL)
        self.assertTrue(SQL.strip().endswith('rollback;'))
        self.assertNotRegex(SQL, r'(?m)^\s*(grant|revoke|create|alter|drop|insert|update|delete)\s')

    def test_deny_ownership_membership_and_direct_access(self):
        for term in ('rolsuper','rolinherit','rolcreaterole','rolcreatedb','rolreplication','rolbypassrls',
                     'm.member=r.oid or m.roleid=r.oid', "d.deptype='o'", 'has_database_privilege',
                     'has_schema_privilege','has_table_privilege','has_any_column_privilege',
                     'has_sequence_privilege','has_function_privilege', "n.nspname in ('at_private','at_access','auth')"):
            self.assertIn(term, SQL)
        self.assertIn('gateway not authorized', SQL)

    def test_runner_accepts_only_expected_rejection(self):
        def simulate(*args, **kwargs):
            if '-f' not in args:
                return subprocess.CompletedProcess(args, 0)
            candidate = args[1].split('=')[1]
            if candidate == 'altamam_runtime_missing':
                raise subprocess.CalledProcessError(3, args, output='candidate missing', stderr='unrelated SQL error')
            return subprocess.CompletedProcess(args, 0, stdout='PASS: isolated role baseline only')
        with self.assertRaises(subprocess.CalledProcessError):
            gate.check_service_role_baseline(Mock(side_effect=simulate))

    def test_runner_rejects_unexpected_success(self):
        sql = Mock(return_value=subprocess.CompletedProcess([], 0, stdout='PASS: isolated role baseline only'))
        with self.assertRaisesRegex(RuntimeError, 'Unexpected service role preflight result'):
            gate.check_service_role_baseline(sql)

    def test_runner_negative_probes_and_recheck(self):
        state = {'reason': None, 'clean': 0, 'rejected': 0}
        def simulate(*args, **kwargs):
            if '-f' in args:
                candidate = args[1].split('=')[1]
                reason = {'altamam_runtime_missing':'candidate missing', 'altamam_test':'unsafe role attributes'}.get(candidate, state['reason'])
                if reason:
                    state['rejected'] += 1
                    raise subprocess.CalledProcessError(3, args, output=reason, stderr='service role preflight rejected')
                state['clean'] += 1
                return subprocess.CompletedProcess(args, 0, stdout='PASS: isolated role baseline only')
            command = kwargs['input']
            if command.startswith('grant temporary') and ' to public' not in command: state['reason']='database temporary access'
            elif command.startswith('alter role') and ' set ' in command: state['reason']='role startup settings'
            elif command.startswith('create table public.runtime_probe'): state['reason']='table or column access'
            elif command.startswith('create sequence public.runtime_probe'): state['reason']='sequence access'
            elif command.startswith('create function public.runtime_probe'): state['reason']='application function access'
            elif command.startswith('grant temporary') and ' to public' in command: state['reason']=None
            elif command.startswith('grant select'): state['reason']='table or column access'
            elif command.startswith('grant execute'): state['reason']='application function access'
            elif command.startswith('grant usage'): state['reason']='private schema access'
            elif command.startswith('grant '): state['reason']='role membership'
            elif command.endswith(' bypassrls;'): state['reason']='unsafe role attributes'
            elif command.startswith('create schema'): state['reason']='object ownership'
            else: state['reason']=None
            return subprocess.CompletedProcess(args, 0)
        with patch('builtins.print'):
            gate.check_service_role_baseline(Mock(side_effect=simulate))
        self.assertEqual(state, {'reason':None, 'clean':14, 'rejected':15})

    def test_startup_settings_and_non_app_object_coverage(self):
        self.assertIn('pg_catalog.pg_db_role_setting', SQL)
        self.assertIn('s.setrole=r.oid', SQL)
        self.assertIn('cardinality(s.setconfig)>0', SQL)
        self.assertIn("current_database(),'temporary'", SQL)
        self.assertIn("set local lock_timeout = '5s'", SQL)
        self.assertIn("set local statement_timeout = '30s'", SQL)
        tables = SQL.split("select 'table or column access:")[1].split('union all')[0]
        sequences = SQL.split("select 'sequence access:")[1].split('union all')[0]
        routines = SQL.split("select 'application function access:")[1].split(')\nselect count')[0]
        for scope in (tables, sequences, routines):
            self.assertIn("left(n.nspname,3)<>'pg_'", scope)
            self.assertIn("n.nspname<>'information_schema'", scope)
        self.assertNotIn('left(c.relname', tables + sequences)
        self.assertIn("or\n            pg_catalog.has_schema_privilege(r.oid,n.oid,'usage')", routines)

    def test_probe_restores_temporary_and_rejects_role_setting(self):
        commands = []
        def simulate(*args, **kwargs):
            if '-f' in args:
                candidate = args[1].split('=')[1]
                if candidate == 'altamam_runtime_missing':
                    raise subprocess.CalledProcessError(3,args,output='candidate missing',stderr='service role preflight rejected')
                if candidate == 'altamam_test':
                    raise subprocess.CalledProcessError(3,args,output='unsafe role attributes',stderr='service role preflight rejected')
                if commands[-1].startswith('grant temporary'):
                    raise subprocess.CalledProcessError(3,args,output='database temporary access',stderr='service role preflight rejected')
                if commands[-1].startswith('alter role') and ' set ' in commands[-1]:
                    raise subprocess.CalledProcessError(3,args,output='role startup settings',stderr='unexpected SQL failure')
                return subprocess.CompletedProcess(args,0,stdout='PASS: isolated role baseline only')
            commands.append(kwargs['input'])
            return subprocess.CompletedProcess(args,0)
        with self.assertRaises(subprocess.CalledProcessError):
            gate.check_service_role_baseline(Mock(side_effect=simulate))
        self.assertEqual(commands[0], 'revoke temporary on database postgres from public;')
        self.assertEqual(commands[-1], 'alter role altamam_runtime_probe reset search_path;')
