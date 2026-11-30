import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SQL = (ROOT / 'server/schema_history.sql').read_text().lower()
FIXTURES = (ROOT / 'server/test_schema_history.sql').read_text().lower()
TABLES = {'employee_code_registry', 'leave_permission_grants', 'leave_permission_members', 'audit_logs', 'employee_membership_periods', 'grant_member_periods', 'excluded_attendance', 'imported_audit_events', 'imported_audit_deletions', 'imported_active_attendance', 'imported_employee_history', 'imported_status_history', 'imported_reminder_notes', 'imported_reminder_deliveries', 'imported_excel_runs', 'imported_excel_rows', 'imported_source_shifts', 'imported_source_statuses', 'imported_source_employees', 'imported_source_users', 'imported_source_meta'}

class CloudHistoryContract(unittest.TestCase):
    def test_grant_period_link_preserves_original_beneficiary_and_membership(self):
        body = SQL.split('create table public.at_grant_member_periods (',1)[1].split(');',1)[0]
        self.assertIn('primary key (organization_id, grant_id, employee_id)', body)
        self.assertIn('foreign key (organization_id, grant_id, employee_id) references public.at_leave_permission_members(organization_id, grant_id, employee_id)', body)
        self.assertIn('foreign key (organization_id, employee_id, period_start) references public.at_employee_membership_periods(organization_id, employee_id, start_date)', body)
        self.assertIn('before update or delete on public.at_grant_member_periods', SQL)
        self.assertNotIn('insert into public.at_grant_member_periods', SQL)
        for token in ('grant period rebound','grant period deleted','duplicate grant period accepted','unlisted beneficiary accepted','foreign institution period accepted','admin grant period scope incorrect','client grant period write accepted','anonymous grant period read accepted'):
            self.assertIn(token, FIXTURES)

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
            self.assertRegex(SQL, rf'revoke all on table public\.{t} from public, anon, authenticated(?:, service_role, supabase_auth_admin)?;')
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
        self.assertEqual(len(names), 4)
        for name in names:
            self.assertRegex(SQL, rf'revoke all on function public\.{name}\(\) from public, anon, authenticated(?:, service_role, supabase_auth_admin)?;')
        self.assertEqual(SQL.count("security invoker set search_path = ''"), 4)
        self.assertIn('before update or delete on public.at_audit_logs', SQL)

    def test_excluded_attendance_preserves_original_evidence(self):
        body = SQL.split('create table public.at_excluded_attendance (',1)[1].split(');',1)[0]
        for token in ('primary key (organization_id, source_id)', 'source_type text not null',
                      'approved_by_user_id text', 'approved_at text not null', 'version bigint not null check (version > 0)',
                      'references public.at_employees(organization_id, id)', 'references public.at_statuses(organization_id, id)',
                      'references public.at_leave_permission_grants(organization_id, id)'):
            self.assertIn(token, body)
        self.assertNotIn('unique (organization_id, employee_id, attendance_date)', body)
        self.assertIn('before update or delete on public.at_excluded_attendance', SQL)
        self.assertIn('revoke all on table public.at_excluded_attendance from public, anon, authenticated, service_role, supabase_auth_admin;', SQL)
        self.assertNotIn('insert into public.at_excluded_attendance', SQL)
        for token in ('archive history merged into live attendance', 'archive approval snapshot lost', 'archive rewritten',
                      'archive deleted', 'duplicate archive identity accepted', 'cross tenant archive accepted',
                      'invalid archive revision accepted', 'admin archive scope incorrect', 'client archive write accepted',
                      'anonymous archive read accepted'):
            self.assertIn(token, FIXTURES)

    def test_imported_audit_preserves_event_and_deletion_evidence(self):
        event = SQL.split('create table public.at_imported_audit_events (',1)[1].split(');',1)[0]
        deletion = SQL.split('create table public.at_imported_audit_deletions (',1)[1].split(');',1)[0]
        for field in ('action_name','actor_user_id','actor_name','target_display','created_at','before_details','after_details','transaction_id'):
            self.assertIn(field + ' text', event)
        self.assertIn('primary key (organization_id, source_snapshot_id, source_id)', event)
        self.assertIn('source_id bigint not null check (source_id > 0)', event)
        self.assertIn('primary key (organization_id, source_snapshot_id, event_digest)', deletion)
        self.assertIn("event_digest ~ '^[0-9a-f]{64}$'", deletion)
        self.assertIn('deleted_count between 1 and 2147483647', deletion)
        for table in ('at_imported_audit_events','at_imported_audit_deletions'):
            self.assertIn(f'before update or delete on public.{table}', SQL)
            self.assertNotIn(f'insert into public.{table}', SQL)
        for token in ('audit import evidence lost','duplicate imported audit accepted','invalid imported audit id accepted',
                      'invalid audit deletion marker accepted','imported audit rewritten','audit deletion marker removed',
                      'admin imported audit scope incorrect','client imported audit write accepted','anonymous imported audit read accepted'):
            self.assertIn(token, FIXTURES)

    def test_membership_periods_preserve_inclusive_history(self):
        self.assertIn('primary key (organization_id, employee_id, start_date)', SQL)
        self.assertIn('constraint at_employee_period_no_overlap exclude using gist', SQL)
        self.assertIn("daterange(start_date, end_date, '[]') with &&", SQL)
        self.assertIn('create extension if not exists btree_gist', SQL)
        self.assertIn('old.end_date is not null or new.end_date is null', SQL)
        self.assertIn("if tg_op = 'delete'", SQL)
        self.assertIn('old.start_date is distinct from new.start_date', SQL)
        self.assertNotRegex(SQL, r'insert into public.at_employee_membership_periods')

    def test_membership_periods_require_rollback_fixture(self):
        for token in ('membership gap lost', 'overlapping inclusive period accepted',
                      'second open period accepted', 'cross tenant period accepted',
                      'reversed membership dates accepted', 'closed period reopened',
                      'period identity rewritten', 'period deleted', 'admin period scope incorrect',
                      'client period write accepted', 'anonymous period read accepted'):
            self.assertIn(token, FIXTURES)
        self.assertIn('exception when exclusion_violation', FIXTURES)
        self.assertIn('revoke all on table public.at_employee_membership_periods from public, anon, authenticated, service_role, supabase_auth_admin;', SQL)

    def test_disposable_sql_fixtures_cover_negative_cases(self):
        self.assertTrue(FIXTURES.strip().endswith('rollback;'))
        for case in ('historical code reused', 'registry deleted', 'frozen roster expanded', 'grant unfrozen', 'frozen member removed', 'audit modified', 'cross tenant grant member accepted', 'client audit write accepted', 'supervisor history disclosure', 'disabled account audit disclosure', 'anonymous grant read accepted'):
            self.assertIn(case, FIXTURES)
        self.assertIn('set local role authenticated;', FIXTURES)
        self.assertIn('set local role anon;', FIXTURES)


    def test_imported_active_attendance_is_immutable_and_separate(self):
        body = SQL.split('create table public.at_imported_active_attendance (', 1)[1].split(');', 1)[0]
        self.assertIn('primary key (organization_id, source_snapshot_id, source_id)', body)
        self.assertIn('unique (organization_id, source_snapshot_id, employee_id, attendance_date)', body)
        self.assertNotIn('references public.at_attendance', body)
        self.assertIn('before update or delete on public.at_imported_active_attendance', SQL)
        for token in ('original active history merged into live attendance', 'original active approval lost', 'original active history rewritten', 'original active history deleted', 'duplicate original active identity accepted', 'duplicate original active day accepted', 'foreign original active employee accepted', 'admin original active scope incorrect', 'client original active write accepted', 'anonymous original active read accepted'):
            self.assertIn(token, FIXTURES)

    def test_original_reminders_do_not_activate_live_receipts(self):
        notes=SQL.split('create table public.at_imported_reminder_notes (',1)[1].split(');',1)[0]
        deliveries=SQL.split('create table public.at_imported_reminder_deliveries (',1)[1].split(');',1)[0]
        self.assertIn('reminder_date date,',notes)
        self.assertIn('source_user_id text not null',deliveries)
        self.assertIn('next_at_millis bigint not null check (next_at_millis >= 0)',deliveries)
        self.assertIn('references public.at_imported_reminder_notes(organization_id, source_snapshot_id, source_id)',deliveries)
        self.assertNotIn('references public.at_memberships',deliveries)
        self.assertNotIn('read_at',deliveries)
        for t in ('notes','deliveries'):
            self.assertIn('before update or delete on public.at_imported_reminder_'+t,SQL)
        for token in ('original reminder evidence lost','duplicate reminder evidence accepted','foreign snapshot receipt accepted','original reminder rewritten','original delivery deleted','negative receipt time accepted','admin original reminder scope incorrect','client original delivery write accepted','anonymous delivery read accepted'):
            self.assertIn(token,FIXTURES)

if __name__ == '__main__':
    unittest.main()
