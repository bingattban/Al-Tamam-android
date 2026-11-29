"""Source-contract checks; actual PostgreSQL fixture requires isolated database."""
from pathlib import Path
import unittest

ROOT=Path(__file__).resolve().parents[1]
SQL=(ROOT/'server/schema_edit_conflict.sql').read_text()
BODY=SQL.split('create function at_private.fence_confirmed_override(',1)[1].split('end; $$;',1)[0]
SUBMIT=SQL.split('create function at_private.submit_attendance_edit(',1)[1].split('end; $$;',1)[0]

class OverrideFenceChecks(unittest.TestCase):
    def test_lock_order_shared_with_submit(self):
        locks=['lock table public.at_organizations','lock table public.at_attendance','lock table at_private.attendance_edit_roles','lock table at_private.attendance_edit_tickets','for update nowait']
        for body in (BODY,SUBMIT):
            indices=[body.index(lock) for lock in locks]
            self.assertEqual(indices,sorted(indices))
        self.assertLess(BODY.index('for update nowait'),BODY.index('evidence:=at_private.fence_attendance_operation'))
        self.assertIn("current_setting('transaction_isolation') <> 'read committed'",BODY)

    def test_exact_review_identity(self):
        for field in ('e.organization_id=p_org','e.actor_user_id=actor','e.session_id=p_original_session','e.id=p_ticket',
                      't.employee_id is distinct from p_employee','t.official_date is distinct from p_date',
                      't.base_revision>=p_expected','t.reviewed_revision is distinct from p_expected','t.reviewed_status is distinct from p_status',
                      "'attendance-status-v1'","'attendance-sync-v1'",'invalid override fingerprint'):
            self.assertIn(field,BODY)
        self.assertIn('override recovery ticket unavailable',BODY)
        self.assertNotIn('require_fresh_edit_ticket',BODY)

    def test_no_false_commit_or_write(self):
        self.assertIn("t.committed_operation is null and (evidence->>'result') is distinct from 'fenced'",BODY)
        self.assertIn("t.committed_operation is not null and (evidence->>'result') is distinct from 'committed'",BODY)
        self.assertIn('t.committed_operation is distinct from p_operation',BODY)
        self.assertIn('t.committed_status is distinct from p_status',BODY)
        self.assertIn("'ticket_id',t.id,'original_session_id',t.session_id",BODY)
        self.assertEqual(BODY.count('require_verified_context'),2)
        self.assertNotRegex(BODY,r'(?im)^\s*(insert into|update|delete|grant)\b')
        self.assertNotIn('apply_attendance_sync',BODY)
        self.assertIn('security invoker set search_path',BODY)
        self.assertIn('revoke all on function at_private.fence_confirmed_override(uuid,jsonb,text,uuid,uuid,uuid,date,uuid,bigint,text)\n    from public,anon,authenticated,service_role,supabase_auth_admin;',SQL)

    def test_fixture_and_disconnected_mode(self):
        fixture=(ROOT/'server/test_schema_edit_conflict.sql').read_text()
        for name in ('override committed proof mismatch','unrelated receipt accepted as override','foreign original session accepted',
                     'wrong override review accepted','wrong override fingerprint accepted','override cancellation replay mismatch',
                     'delayed confirmed override accepted','override cancellation mutated attendance','override cancellation exposed'):
            self.assertIn(name,fixture)
        self.assertTrue(fixture.strip().endswith('rollback;'))
        self.assertNotIn('android.permission.INTERNET',(ROOT/'app/src/main/AndroidManifest.xml').read_text())
