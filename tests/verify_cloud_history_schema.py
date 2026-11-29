import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SQL = (ROOT / 'server/schema_history.sql').read_text().lower()
FIXTURES = (ROOT / 'server/test_schema_history.sql').read_text().lower()
TABLES = {'employee_code_registry', 'leave_permission_grants', 'leave_permission_members', 'audit_logs'}

class CloudHistoryContract(unittest.TestCase):
    def test_extension_is_atomic(self):
        self.assertIn('begin;', SQL)
        self.assertTrue(SQL.strip().endswith('commit;'))
        self.assertLess(SQL.index('lock table'), SQL.index('insert into public.at_employee_code_registry'))
        self.assertIn('union\nselect organization_id, employee_code, employee_id from public.at_employee_history', SQL)

    def test_all_new_tables_are_read_only_and_admin_scoped(self):
        self.assertEqual(set(re.findall(r'create table public.at_(\w+)', SQL)), TABLES)
        policies = dict(re.findall(r'create policy \w+ on public.at_(\w+) for select to authenticated\s+using (.*?);', SQL, re.S))
        self.assertEqual(set(policies), TABLES)
        for name in TABLES:
            t = f'at_{name}'
            self.assertIn(f'alter table public.{t} enable row level security;', SQL)
            self.assertIn(f'revoke all on table public.{t} from public, anon, authenticated;', SQL)
            self.assertIn(f'grant select on table public.{t} to authenticated;', SQL)
            for predicate in (f'o.id = {t}.organization_id', f'm.organization_id = {t}.organization_id', 'o.active', 'm.active', 'm.user_id = (select auth.uid())', "m.role in ('super_admin','admin')"):
                self.assertIn(predicate, policies[name])
        self.assertEqual(len(re.findall(r'^grant ', SQL, re.M)), len(TABLES))
        self.assertNotRegex(SQL, r'security\s+definer|for\s+(insert|update|delete|all)\s+to')

    def test_registry_never_reassigns_code(self):
        self.assertIn('primary key (organization_id, employee_code)', SQL)
        self.assertIn('on conflict (organization_id, employee_code) do nothing', SQL)
        self.assertIn('if owner_id is distinct from target_id', SQL)
        self.assertIn('before update or delete on public.at_employee_code_registry', SQL)
        self.assertIn('on public.at_employees\n    for each row execute function public.at_reserve_employee_code()', SQL)
        self.assertIn('on public.at_employee_history\n    for each row execute function public.at_reserve_employee_code()', SQL)

    def test_grant_contract_and_tenant_keys(self):
        for field, target, key in [('employee_id','employees','id'), ('grant_id','leave_permission_grants','id'), ('source_shift_id','shifts','id'), ('created_by_user_id','memberships','user_id'), ('actor_user_id','memberships','user_id'), ('target_employee_id','employees','id')]:
            self.assertIn(f'foreign key (organization_id, {field}) references public.at_{target}(organization_id, {key})', SQL)
        self.assertIn("grant_type in ('leave','permission')", SQL)
        self.assertIn("scope_type in ('individual','shift_group')", SQL)
        self.assertIn("end_date between start_date and date '9999-12-31'", SQL)
        self.assertIn('primary key (organization_id, grant_id, employee_id)', SQL)
        self.assertIn('when (old.is_frozen)', SQL)
        self.assertEqual(SQL.count('for update;'), 2)

    def test_trigger_functions_not_api_callable(self):
        names = re.findall(r'create function public\.(\w+)\(\)', SQL)
        self.assertEqual(len(names), 3)
        for name in names:
            self.assertIn(f'revoke all on function public.{name}() from public, anon, authenticated;', SQL)
        self.assertEqual(SQL.count("security invoker set search_path = ''"), 3)
        self.assertIn('before update or delete on public.at_audit_logs', SQL)

    def test_disposable_sql_fixtures_cover_negative_cases(self):
        self.assertTrue(FIXTURES.strip().endswith('rollback;'))
        for case in ('historical code reused', 'registry deleted', 'frozen roster expanded', 'grant unfrozen', 'frozen member removed', 'audit modified', 'cross tenant grant member accepted', 'client audit write accepted', 'supervisor history disclosure', 'disabled account audit disclosure', 'anonymous grant read accepted'):
            self.assertIn(case, FIXTURES)
        self.assertIn('set local role authenticated;', FIXTURES)
        self.assertIn('set local role anon;', FIXTURES)

if __name__ == '__main__':
    unittest.main()
