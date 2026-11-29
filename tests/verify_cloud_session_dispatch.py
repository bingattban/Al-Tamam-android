from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
SQL = (ROOT/'server/schema_session_dispatch.sql').read_text().lower()
FIXTURE = (ROOT/'server/test_schema_session_dispatch.sql').read_text().lower()

class SessionDispatchTests(unittest.TestCase):
    def test_private_invoker_only(self):
        self.assertEqual(SQL.count("security invoker set search_path = ''"), 6)
        self.assertEqual(len(re.findall(r'^revoke all on function at_private\..+ from public,anon,authenticated,service_role;', SQL, re.M)), 6)
        self.assertNotRegex(SQL, r'(?m)^grant |security definer|create function public\.')

    def test_claim_types_and_time_validation(self):
        for value in ('p_claims->>\'iss\' is distinct from p_issuer', 'p_claims->>\'role\' is distinct from \'authenticated\'', 'p_claims->\'aud\'', 'p_claims->\'is_anonymous\'', 'expires<=now_epoch', 'issued>now_epoch', 'expires<=issued', "p_claims->>'nbf'", 'pg_catalog.clock_timestamp()', 'pg_catalog.jsonb_typeof', '32768'):
            self.assertIn(value, SQL)
        self.assertIn('this sql does not verify jwt signatures', SQL)

    def test_actor_and_session_not_operation_arguments(self):
        self.assertIn("actor := (p_claims->>'sub')::uuid", SQL)
        self.assertIn("session_id := (p_claims->>'session_id')::uuid", SQL)
        self.assertIn('perform at_private.require_active_role(p_org,actor,session_id)', SQL)
        self.assertNotIn('p_actor', SQL)

    def test_all_five_mutations_are_guarded_before_and_after(self):
        for name, target in [('attendance','apply_attendance_sync'),('grant','apply_grant_sync'),('correction','apply_correction_sync'),('rollover','apply_rollover_sync'),('pending','resolve_pending_sync')]:
            body = SQL.split(f'create function at_private.dispatch_{name}(',1)[1].split('$$;',1)[0]
            before = body.index('actor := at_private.require_verified_context')
            mutate = body.index(f'result := at_private.{target}(p_org,actor,')
            after = body.index('perform at_private.require_verified_context')
            self.assertLess(before, mutate)
            self.assertLess(mutate, after)
            self.assertLess(after, body.index('return result'))

    def test_historical_attendance_requires_correction(self):
        self.assertIn("p_date is distinct from (pg_catalog.clock_timestamp() at time zone 'asia/aden')::date", SQL)
        self.assertIn('historical dispatch accepted', FIXTURE)

    def test_fixture_replay_revocation_and_no_mutations(self):
        for value in ('valid context rejected','invalid context accepted','foreign organization accepted','rejected context mutated data','incorrect dispatch receipt','dispatch duplicated audit','revoked replay accepted','revoked grant accepted','revoked correction accepted','revoked rollover accepted','revoked pending accepted','revoked context mutated data'):
            self.assertIn(value, FIXTURE)
        self.assertTrue(FIXTURE.strip().endswith('rollback;'))
        self.assertNotIn('android.permission.INTERNET', (ROOT/'app/src/main/AndroidManifest.xml').read_text())
