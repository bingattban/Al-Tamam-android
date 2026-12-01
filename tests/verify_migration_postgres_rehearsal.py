"""Host tests for the integration orchestrator; not a PostgreSQL acceptance result."""
import hashlib
import json
import os
import subprocess
import tempfile
import unittest
from types import SimpleNamespace
from unittest.mock import Mock, patch
from pathlib import Path
from verify_migration_destination_rehearsal import fixture, encode, registry_fixture, connection, ORG
from migration_destination_write import rehearse_with_retry, DestinationRejected, LOCKED_TABLES
from migration_rehearsal_audit import audit_report
from run_migration_postgres_rehearsal import exercise, exercise_contention, exercise_late_readback_mismatch, capture_baseline, seed_other_organization, DATABASE, OWNER, PORT
from migration_destination_contract import COLUMNS


class PostgresRehearsalRunnerTests(unittest.TestCase):
    def test_connection_options_fixed_in_both_connections(self):
        connect = Mock(side_effect=[connection(), connection()])
        with tempfile.TemporaryDirectory() as folder:
            rehearse_with_retry(*encode(fixture()), database='altamam_rehearsal_test', socket_dir=folder,
                                port=55439, user='test_owner', connect=connect)
        self.assertEqual(connect.call_count, 2)
        for call in connect.call_args_list:
            self.assertEqual(call.kwargs, dict(dbname='altamam_rehearsal_test',host=folder,port=55439,
                                              user='test_owner',connect_timeout=5,autocommit=False))

    def test_environment_overrides_rejected_before_connect(self):
        with tempfile.TemporaryDirectory() as folder, patch.dict(os.environ, {'PGHOSTADDR':'192.0.2.1'}):
            with self.assertRaises(DestinationRejected):
                rehearse_with_retry(*encode(fixture()),database='altamam_rehearsal_test',socket_dir=folder)

    def test_real_connection_rejects_nonprivate_or_multihost_socket(self):
        with tempfile.TemporaryDirectory() as folder:
            for name, mode in [('shared',0o755), ('private,other',0o700)]:
                path=Path(folder)/name; path.mkdir(mode=mode)
                # mkdir is filtered by the acceptance runner's restrictive umask.
                # Set the intended fixture permissions explicitly before testing rejection.
                path.chmod(mode)
                self.assertEqual(path.stat().st_mode & 0o777,mode)
                with patch.dict(os.environ,{},clear=True), self.assertRaises(DestinationRejected):
                    rehearse_with_retry(*encode(fixture()),database='altamam_rehearsal_test',socket_dir=str(path))

    def test_invalid_port_and_user_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            for port,user in [(True,None),(0,None),(65536,None),(5432,'owner options=bad')]:
                connect=Mock()
                with self.subTest(port=port,user=user), self.assertRaises(DestinationRejected):
                    rehearse_with_retry(*encode(fixture()),database='altamam_rehearsal_test',socket_dir=folder,port=port,user=user,connect=connect)
                connect.assert_not_called()

    @staticmethod
    def baseline_output(active=False, nonempty=False, drift=False, catalog_drift=False, operational=False):
        catalog={k:[1] for k in ('relations','columns','constraints','triggers','policies','indexes','functions','schemas')}
        if catalog_drift: catalog['constraints']=[2]
        tables={t:[] for t in LOCKED_TABLES}
        tables.update({'public.at_organizations':[{'active':active}], 'auth.users':[], 'auth.sessions':[]})
        if nonempty: tables['public.at_shifts']=[{'existing':True}]
        if operational: tables['public.at_audit_logs']=[{'existing':True}]
        if drift: tables['auth.users']=[{'unexpected':True}]
        return '\n'.join(['CATALOG|'+json.dumps(catalog)]+['TABLE|'+k+'|'+json.dumps(v) for k,v in sorted(tables.items())]+['BASELINE-END',''])

    def _exercise(self, *, drift=False, catalog_drift=False, accept_active=False, accept_nonempty=False, accept_operational=False, wrong_constraint=False, wrong_constraint_name=False):
        raw,pin=encode(registry_fixture())
        plan=registry_fixture()
        report=dict(mode='rollback-only-rehearsal',counts={t:len(v) for t,v in plan['tables'].items()},
                    write_authorized=False,committed=False,plan_sha256=pin,readback_verified=True,rollback_verified=True,attempts=1)
        self.assertTrue(audit_report(raw,pin,report)['report_consistent'])
        active=False; nonempty=False; operational=False; runs=0
        def sql(**kw):
            nonlocal active, nonempty, operational
            if kw.get('capture_output'):
                return SimpleNamespace(stdout=self.baseline_output(active,nonempty,drift and runs>0,catalog_drift and runs>0,operational))
            if 'update public.at_organizations' in kw['input']:
                active='active=true' in kw['input']
            elif 'insert into public.at_shifts' in kw['input']:
                nonempty=True
            elif 'delete from public.at_shifts' in kw['input']:
                nonempty=False
            elif 'insert into public.at_audit_logs' in kw['input']:
                operational=True
            else: self.fail('unexpected SQL operation')
        def attempt(r,p,**kw):
            nonlocal runs
            runs+=1
            self.assertEqual((kw['database'],kw['user'],kw['port']),(DATABASE,OWNER,PORT))
            self.assertEqual(hashlib.sha256(r).hexdigest(),p)
            if p!=pin:
                err=RuntimeError('constraint');err.sqlstate='23503' if wrong_constraint else '23514'
                err.diag=SimpleNamespace(schema_name='public',table_name='at_employees',constraint_name='another_check' if wrong_constraint_name else 'at_employees_full_name_check')
                raise err
            if active and not accept_active: raise DestinationRejected('active')
            if nonempty and not accept_nonempty: raise DestinationRejected('nonempty')
            if operational and not accept_operational: raise DestinationRejected('operational')
            return report
        with patch('run_migration_postgres_rehearsal.rehearse_with_retry',side_effect=attempt):
            return exercise(raw,pin,ORG,Path('/tmp/private-test'),sql)

    def test_integrated_runner_requires_rollback_and_negative_probes(self):
        result=self._exercise()
        self.assertEqual(result['runs'],2)
        self.assertTrue(result['constraint_failure_rolled_back'] and result['full_row_baseline_unchanged'])
        self.assertTrue(result['catalog_baseline_unchanged'] and result['nonempty_target_rejected'] and result['operational_history_rejected'])
        self.assertFalse(result['phase_closed'] or result['write_authorized'])

    def test_integrated_runner_rejects_drift_or_wrong_failure(self):
        for options in ({'drift':True},{'catalog_drift':True},{'accept_active':True},{'accept_nonempty':True},{'accept_operational':True},{'wrong_constraint':True},{'wrong_constraint_name':True}):
            with self.subTest(options=options), self.assertRaises(RuntimeError): self._exercise(**options)

    def test_contention_requires_real_timeout_two_attempts_and_unchanged_baseline(self):
        raw, pin = encode(registry_fixture())
        report = dict(mode='rollback-only-rehearsal',
                      counts={t:len(v) for t,v in registry_fixture()['tables'].items()},
                      write_authorized=False, committed=False, plan_sha256=pin,
                      readback_verified=True, rollback_verified=True, attempts=2)
        for failure in (None, 'wrong-state', 'unexpected-success', 'exhaustion-success',
                        'exhaustion-wrong-state', 'exhaustion-no-retry', 'exhaustion-extra-retry',
                        'no-retry', 'drift'):
            with self.subTest(failure=failure):
                blocker = Mock()
                cursor = blocker.cursor.return_value.__enter__ = Mock(return_value=Mock())
                blocker.cursor.return_value.__exit__ = Mock(return_value=False)
                calls = []
                def attempt(*args, **kw):
                    calls.append(kw)
                    if len(calls) == 1:
                        self.assertEqual(kw['max_attempts'], 1)
                        if failure == 'unexpected-success':
                            return report
                        err = RuntimeError('lock')
                        err.sqlstate = '23514' if failure == 'wrong-state' else '55P03'
                        raise err
                    self.assertEqual(kw['max_attempts'], 2)
                    blocker.rollback.assert_not_called()
                    if len(calls) == 2:
                        if failure != 'exhaustion-no-retry':
                            kw['sleep'](0.25)
                        blocker.rollback.assert_not_called()
                        if failure == 'exhaustion-extra-retry':
                            kw['sleep'](0.5)
                        if failure == 'exhaustion-success':
                            return report
                        err = RuntimeError('persistent lock')
                        err.sqlstate = '23514' if failure == 'exhaustion-wrong-state' else '55P03'
                        raise err
                    self.assertEqual(len(calls), 3)
                    if failure != 'no-retry':
                        kw['sleep'](0.25)
                    return report
                with patch('run_migration_postgres_rehearsal.rehearse_with_retry', side_effect=attempt), \
                     patch('run_migration_postgres_rehearsal.capture_baseline',
                           side_effect=['original', 'changed' if failure == 'drift' else 'original']):
                    if failure is None:
                        result = exercise_contention(raw,pin,Path('/tmp/private-test'),Mock(),Mock(return_value=blocker))
                        self.assertEqual(result, dict(lock_timeout_rejected=True, contention_retry_verified=True,
                                                      contention_baseline_unchanged=True, retry_budget_exhausted=True))
                        self.assertEqual(len(calls), 3)
                    else:
                        with self.assertRaises(RuntimeError):
                            exercise_contention(raw,pin,Path('/tmp/private-test'),Mock(),Mock(return_value=blocker))
                blocker.rollback.assert_called_once_with()
                blocker.close.assert_called_once_with()

    def test_late_readback_requires_actual_fault_rejection_and_rollback(self):
        from migration_destination_write import RehearsalCleanupFailed
        from migration_destination_read import reconcile
        raw, pin = encode(registry_fixture())
        tables = registry_fixture()['tables']
        counts = {name:len(rows) for name,rows in tables.items()}
        for failure in (None, 'early-rejection', 'wrong-counts', 'no-update',
                        'accepted-mismatch', 'cleanup-uncertain', 'retry', 'drift'):
            with self.subTest(failure=failure):
                cursor = Mock()
                cursor.rowcount = 0 if failure == 'no-update' else 1
                def attempt(*args, **kw):
                    self.assertEqual(kw['max_attempts'],3)
                    if failure == 'early-rejection':
                        raise DestinationRejected('early')
                    import migration_destination_write as writer
                    try:
                        writer.reconcile(cursor,ORG,tables)
                    except DestinationRejected:
                        if failure == 'cleanup-uncertain':
                            raise RehearsalCleanupFailed('cleanup')
                        if failure == 'retry':
                            kw['sleep'](0.25)
                        raise
                    return {}
                outcomes = [dict(counts, at_shifts=0) if failure == 'wrong-counts' else counts,
                            counts if failure == 'accepted-mismatch' else DestinationRejected('mismatch')]
                with patch('migration_destination_read.reconcile', side_effect=outcomes), \
                     patch('run_migration_postgres_rehearsal.rehearse_with_retry', side_effect=attempt) as run_mock, \
                     patch('run_migration_postgres_rehearsal.capture_baseline',
                           side_effect=['original', 'changed' if failure == 'drift' else 'original']):
                    if failure is None:
                        result = exercise_late_readback_mismatch(raw,pin,Path('/tmp/private-test'),Mock())
                        self.assertEqual(result, dict(late_readback_mismatch_rejected=True,
                                                     late_failure_no_retry=True,
                                                     late_failure_baseline_unchanged=True))
                        cursor.execute.assert_called_once()
                    else:
                        with self.assertRaises(RuntimeError):
                            exercise_late_readback_mismatch(raw,pin,Path('/tmp/private-test'),Mock())
                    run_mock.assert_called_once()

    def test_baseline_rejects_incomplete_output(self):
        good=self.baseline_output()
        self.assertEqual(capture_baseline(Mock(return_value=SimpleNamespace(stdout=good))),good)
        for output in ('',good.replace('BASELINE-END',''),good.replace('TABLE|public.at_shifts|[]\n',''),good.replace('TABLE|at_private.attendance_edit_tickets|[]\n',''),good.replace('"constraints": [1]','"constraints": []')):
            with self.subTest(output=output[:40]), self.assertRaises(DestinationRejected):
                capture_baseline(Mock(return_value=SimpleNamespace(stdout=output)))

    def test_other_organization_seed_uses_same_uuid_and_code(self):
        plan=registry_fixture()
        employee=plan['tables']['at_employees'][0]
        employee['employee_code']='00007'
        plan['tables']['at_employee_code_registry'][0]['employee_code']='00007'
        raw,pin=encode(plan); sql=Mock()
        other=seed_other_organization(raw,pin,ORG,sql)
        self.assertNotEqual(other,ORG)
        statement=sql.call_args.kwargs['input']
        self.assertIn(other,statement)
        self.assertIn(employee['id'],statement)
        self.assertIn(employee['shift_id'],statement)
        self.assertIn("'00007'",statement)
        self.assertNotIn(ORG,statement)

if __name__=='__main__': unittest.main()
