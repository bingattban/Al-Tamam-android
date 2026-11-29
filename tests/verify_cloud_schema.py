import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SQL = (ROOT / 'server/schema.sql').read_text().lower()
TABLES = {'organizations', 'shifts', 'employees', 'memberships', 'supervisor_scope',
          'statuses', 'employee_history', 'status_history', 'attendance', 'months'}

class CloudSchemaContract(unittest.TestCase):
    def test_each_table_has_rls_and_explicit_read_only_grants(self):
        self.assertEqual(set(re.findall(r'create table public.at_(\w+)', SQL)), TABLES)
        for t in TABLES:
            self.assertIn(f'alter table public.at_{t} enable row level security;', SQL)
            self.assertIn(f'revoke all on table public.at_{t} from public, anon, authenticated;', SQL)
            self.assertIn(f'grant select on table public.at_{t} to authenticated;', SQL)
        self.assertEqual(len(re.findall(r'^grant\s', SQL, re.M)), len(TABLES))
        self.assertNotRegex(SQL, r'security\s+definer|for\s+(insert|update|delete|all)\s+to')

    def test_attendance_key_and_same_tenant_foreign_keys(self):
        self.assertIn('primary key (organization_id, employee_id, official_date)', SQL)
        for target, field in [('employees', 'employee_id'), ('statuses', 'status_id'), ('shifts', 'shift_id')]:
            self.assertIn(f'foreign key (organization_id, {field}) references public.at_{target}(organization_id, id)', SQL)
        self.assertIn('unique (organization_id, employee_code)', SQL)

    def test_identity_and_root_constraints(self):
        self.assertIn('user_id uuid not null references auth.users(id)', SQL)
        self.assertIn("where role = 'super_admin'", SQL)
        self.assertIn("role <> 'super_admin' or linked_employee_id is null", SQL)
        self.assertIn("role <> 'supervisor' or not active or linked_employee_id is not null", SQL)
        self.assertNotIn('user_metadata', SQL)
        self.assertNotIn('password_hash', SQL)

    def test_scope_policy_structure(self):
        policies = dict(re.findall(r'create policy \w+ on public.at_(\w+) for select to authenticated\s+using (.*?);', SQL, re.S))
        self.assertEqual(set(policies), TABLES)
        for name in ('employees', 'employee_history', 'attendance'):
            self.assertIn('public.at_supervisor_scope', policies[name])
            self.assertIn(f's.organization_id = at_{name}.organization_id', policies[name])
            self.assertIn('s.user_id = (select auth.uid())', policies[name])
            self.assertIn('o.active', policies[name])
            self.assertIn('m.active', policies[name])
        self.assertNotIn('at_employees', policies['supervisor_scope'])

    def test_cloud_still_disconnected(self):
        app = ROOT / 'app/src/main'
        self.assertNotIn('android.permission.INTERNET', (app / 'AndroidManifest.xml').read_text())
        for path in app.rglob('*.kt'):
            self.assertNotIn('at_memberships', path.read_text(), str(path))
        self.assertIn('begin;', SQL)
        self.assertTrue(SQL.strip().endswith('commit;'))
        self.assertTrue((ROOT / 'server/test_schema.sql').is_file())
