from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
SQL = (ROOT/'server/schema_access_gate.sql').read_text().lower()
FIXTURE = (ROOT/'server/test_schema_access_gate.sql').read_text().lower()

class CloudAccessGateTests(unittest.TestCase):
    def test_narrow_privileged_helper(self):
        self.assertEqual(SQL.count('security definer'), 2)
        for token in ('active_membership(p_org uuid) returns boolean', 'set search_path = \'\'', 'm.user_id=(select auth.uid())', 'm.active and o.active', 'e.id=m.linked_employee_id and e.active'):
            self.assertIn(token, SQL)
        self.assertIn('as restrictive for select to authenticated', SQL)
        self.assertIn('using (at_access.active_membership(organization_id))', SQL)

    def test_only_granted_helper(self):
        self.assertEqual(re.findall(r'^grant .+;', SQL, re.M), ['grant usage on schema at_access to authenticated;', 'grant execute on function at_access.active_membership(uuid) to authenticated;', 'grant usage on schema at_access to supabase_auth_admin;', 'grant execute on function at_access.block_supervisor_leave_token(jsonb) to supabase_auth_admin;'])
        self.assertIn('revoke all on all functions in schema at_private from public, anon, authenticated, service_role;', SQL)

    def test_all_public_tables_service_role_revoked(self):
        tables = set()
        for name in ('schema.sql','schema_history.sql'):
            tables.update(re.findall(r'create table public\.(at_\w+)', (ROOT/'server'/name).read_text().lower()))
        self.assertEqual(tables, set(re.findall(r'revoke all on table public\.(at_\w+) from service_role;', SQL)))

    def test_owner_only_session_binding(self):
        for token in ('require_session_binding(p_actor uuid, p_session uuid)', 'security invoker', 'p_actor is null or p_session is null', 's.id=p_session and s.user_id=p_actor', 'for share of s nowait', 'for share of u nowait', "if not found then raise exception 'session not authorized'", 'revoke all on function at_private.require_session_binding(uuid,uuid) from public, anon, authenticated, service_role;'):
            self.assertIn(token, SQL)

    def test_live_auth_state_is_not_just_session_presence(self):
        body = SQL.split('create function at_private.require_session_binding(', 1)[1].split('$$;', 1)[0]
        for token in ('s.not_after is null or s.not_after>pg_catalog.clock_timestamp()',
                      'u.id=p_actor and u.deleted_at is null',
                      'u.banned_until is null or u.banned_until<=pg_catalog.clock_timestamp()',
                      'u.is_anonymous is false'):
            self.assertIn(token, body)
        self.assertEqual(body.count("if not found then raise exception 'session not authorized'"), 2)
        self.assertLess(body.index('for share of s nowait'), body.index('for share of u nowait'))
        self.assertNotRegex(body, r'(?m)^\s*(update|delete|insert|grant)\b')

    def test_live_auth_state_fixture_and_shim(self):
        for token in ('expired session accepted', 'banned user accepted', 'deleted user accepted',
                      'anonymous user accepted', 'expired ban must allow active account',
                      'membership deactivated after issuance accepted', 'role change not reflected'):
            self.assertIn(token, FIXTURE)
        runner = (ROOT/'tests/run_cloud_sql_checks.py').read_text().lower()
        for token in ('banned_until timestamptz', 'deleted_at timestamptz',
                      'is_anonymous boolean not null default false', 'not_after timestamptz'):
            self.assertIn(token, runner)

    def test_fixture_has_effective_privilege_and_lifecycle_checks(self):
        for token in ('has_table_privilege', 'has_function_privilege', 'has_schema_privilege', 'relrowsecurity', 'foreign session accepted', 'revoked session accepted', 'inactive linked employee still has access', 'reactivated supervisor scope wrong', 'inactive organization still visible'):
            self.assertIn(token, FIXTURE)
        self.assertTrue(FIXTURE.strip().endswith('rollback;'))
        runner = (ROOT/'tests/run_cloud_sql_checks.py').read_text().lower()
        self.assertIn('alter default privileges grant all on tables to anon,authenticated,service_role;', runner)
        self.assertIn('alter default privileges grant execute on functions to anon,authenticated,service_role;', runner)

    def test_trusted_role_resolution(self):
        body = SQL.split('create function at_private.require_active_role(', 1)[1]
        for token in ('security invoker', 'perform at_private.require_session_binding(p_actor,p_session)', 'o.id=p_org and o.active for share nowait', 'm.user_id=p_actor and m.active for share nowait', "v_role='supervisor'", 'e.id=v_link and e.active for share nowait', 'return v_role', 'revoke all on function at_private.require_active_role(uuid,uuid,uuid) from public, anon, authenticated, service_role'):
            self.assertIn(token, body)
        for token in ('root role mismatch','supervisor role mismatch','foreign organization accepted','inactive membership accepted','inactive supervisor accepted'):
            self.assertIn(token, FIXTURE)

    def test_final_auth_hook_revokes_cover_every_application_table(self):
        final = (ROOT/'server/schema_edit_conflict.sql').read_text().lower()
        block = final.split('-- final least-privilege boundary', 1)[1]
        tables = set()
        for path in (ROOT/'server').glob('schema*.sql'):
            tables.update(re.findall(r'create table public\.(at_\w+)', path.read_text().lower()))
        revoked = block.split('revoke all on table ', 1)[1].split(' from supabase_auth_admin;', 1)[0]
        self.assertEqual(tables, set(re.findall(r'public\.(at_\w+)', revoked)))
        for token in ('revoke all on schema at_private from supabase_auth_admin;',
                      'revoke all on all tables in schema at_private from supabase_auth_admin;',
                      'revoke all on all functions in schema at_private from supabase_auth_admin;',
                      'revoke all on function at_access.active_membership(uuid) from supabase_auth_admin;',
                      'revoke create on schema at_access from supabase_auth_admin;'):
            self.assertIn(token, block)
        self.assertNotRegex(block, r'(?m)^grant ')
        self.assertNotIn('block_supervisor_leave_token(', block)

    def test_effective_acl_checks_include_column_grants_and_owners(self):
        for token in ("pg_has_role(r,t.relowner,'member')", "pg_has_role(r,p.proowner,'member')",
                      "pg_has_role(r,o.nspowner,'member')", "has_any_column_privilege(r,t.oid,'insert,update,references')",
                      "has_any_column_privilege(r,t.oid,'select')", "select with grant option",
                      "execute with grant option", "usage with grant option", "'pg_read_all_data','pg_write_all_data'",
                      "grant select (full_name) on public.at_employees to service_role;",
                      "revoke select (full_name) on public.at_employees from service_role;",
                      "auth hook read attendance", "auth hook called private writer boundary"):
            self.assertIn(token, FIXTURE)
        self.assertIn("p.oid='at_access.block_supervisor_leave_token(jsonb)'::regprocedure", FIXTURE)
        self.assertIn("p.oid='at_access.active_membership(uuid)'::regprocedure", FIXTURE)
        runner = (ROOT/'tests/run_cloud_sql_checks.py').read_text().lower()
        self.assertIn('alter default privileges grant all on tables to supabase_auth_admin;', runner)
        self.assertIn('alter default privileges grant execute on functions to supabase_auth_admin;', runner)

    def test_read_gate_matches_live_session_and_account(self):
        body = SQL.split('create function at_access.active_membership(', 1)[1].split('$$;', 1)[0]
        for token in ("auth.jwt()->>'session_id'", 'case', 'else null end',
                      'join auth.users u on u.id=m.user_id', 'join auth.sessions s on s.user_id=u.id',
                      's.not_after is null or s.not_after>pg_catalog.statement_timestamp()',
                      'u.deleted_at is null and u.is_anonymous is false',
                      'u.banned_until is null or u.banned_until<=pg_catalog.statement_timestamp()'):
            self.assertIn(token, body)
        self.assertNotRegex(body, r'(?m)^\s*(insert|update|delete|grant|lock)\b')

    def test_read_policies_all_use_membership_gate(self):
        policies = []
        for path in (ROOT/'server').glob('schema*.sql'):
            policies.extend(re.findall(r'create policy (\w+) on public\.(at_\w+).*?;', path.read_text().lower(), re.S))
        self.assertEqual(len(policies), 34)
        for path in (ROOT/'server').glob('schema*.sql'):
            for body in re.findall(r'create policy .*?;', path.read_text().lower(), re.S):
                if 'create policy at_memberships_read ' not in body:
                    self.assertTrue('public.at_memberships' in body or 'at_access.active_membership(' in body, body)
        self.assertIn('as restrictive for select to authenticated', SQL)

    def test_read_fixture_exercises_session_denials_and_recovery(self):
        for token in ('valid session read denied', 'missing session read accepted',
                      'malformed session read accepted', 'foreign session read accepted',
                      'unknown session read accepted', 'expired session read accepted',
                      'banned user read accepted', 'deleted user read accepted',
                      'anonymous user read accepted', 'revoked session read accepted',
                      'restored session read denied'):
            self.assertIn(token, FIXTURE)
        self.assertIn('revoked reminder session read accepted', (ROOT/'server/test_schema_reminder_notes.sql').read_text().lower())
        self.assertIn('create function auth.jwt() returns jsonb', (ROOT/'tests/run_cloud_sql_checks.py').read_text().lower())
