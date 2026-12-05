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
        preview = app / 'java/com/altamam/app/data/local/MigrationFieldProjection.kt'
        calendar = preview.with_name("MigrationCalendarPreview.kt")
        reminder = preview.with_name("MigrationReminderDisposition.kt")
        disposition = preview.with_name("MigrationEvidenceDisposition.kt")
        acceptance = preview.with_name("MigrationAcceptanceReview.kt")
        administrative = preview.with_name("MigrationAdministrativeReview.kt")
        self.assertTrue(acceptance.is_file() and administrative.is_file())
        self.assertTrue(preview.is_file() and calendar.is_file() and reminder.is_file() and disposition.is_file())
        membership_policy = app / 'java/com/altamam/app/security/CloudProvisioningPolicy.kt'
        self.assertTrue(membership_policy.is_file())
        # Only the reviewed, typed GET request description may name this table
        # outside the offline migration projection. Do not exempt the whole file.
        membership_route = (
            'fun path(): String = "/rest/v1/at_memberships?select=organization_id,user_id,role,active" +\n'
            '            "&organization_id=eq.$organizationId&user_id=eq.$userId&limit=2"'
        )
        for path in app.rglob('*.kt'):
            text = path.read_text()
            if path not in (reminder, acceptance):
                self.assertNotIn('MigrationReminderDisposition', text, str(path))
            if path not in (disposition, acceptance):
                self.assertNotIn('MigrationEvidenceDisposition', text, str(path))
            if path not in (acceptance, administrative):
                self.assertNotIn('MigrationAcceptanceReview', text, str(path))
            if path not in (calendar, acceptance, administrative):
                self.assertNotIn('withDispositionSeal', text, str(path))
            if path == acceptance:
                self.assertIn('val readyForWrite: Boolean get() = false', text)
                self.assertIn('MigrationCalendarPreview.reviewPlan', text)
                self.assertNotIn('at_memberships', text)
                self.assertNotRegex(text, r'(?i)\b(?:https?://|java\.net|okhttp|java\.sql|android\.database|executeSql|rawQuery)')
            elif path == preview:
                # Exactly one offline destination-name declaration, no runtime caller.
                declaration = '"users" to rule("at_memberships",'
                self.assertEqual(text.count(declaration), 1)
                self.assertNotIn('at_memberships', text.replace(declaration, ''))
                self.assertIn('val readyForWrite: Boolean get() = false', text)
                self.assertNotRegex(text, r'(?i)\b(?:https?://|java\.net|okhttp|java\.sql|android\.database|executeSql|rawQuery)')
            elif path == calendar:
                # Only this offline calendar module may compose the existing preview.
                self.assertIn('internal object MigrationCalendarPreview', text)
                self.assertIn('MigrationFieldProjection.reviewAllProjections', text)
                self.assertNotIn('at_memberships', text)
                self.assertNotRegex(text, r'(?i)\b(?:https?://|java\.net|okhttp|java\.sql|android\.database|executeSql|rawQuery)')
            elif path == reminder:
                self.assertIn('internal object MigrationReminderDisposition', text)
                self.assertEqual(text.count('MigrationFieldProjection.reminderEvidencePreview'), 1)
                self.assertNotIn('MigrationFieldProjection', text.replace('MigrationFieldProjection.reminderEvidencePreview', ''))
                self.assertIn('val readyForWrite: Boolean get() = false', text)
                self.assertNotIn('at_memberships', text)
                self.assertNotRegex(text, r'(?i)\b(?:https?://|java\.net|okhttp|java\.sql|android\.database|executeSql|rawQuery)')
            elif path == disposition:
                self.assertIn('internal object MigrationEvidenceDisposition', text)
                self.assertIn('val readyForWrite: Boolean get() = false', text)
                self.assertNotIn('MigrationFieldProjection', text)
                self.assertNotRegex(text, r'(?i)\b(?:https?://|java\.net|okhttp|java\.sql|android\.database|executeSql|rawQuery)')
            elif path in (preview.with_name("MigrationApprovalStore.kt"), preview.with_name("MigrationApprovalKeyStore.kt"), preview.with_name("MigrationApprovalReference.kt"), preview.with_name("MigrationAdministrativeReview.kt")):
                self.assertIn('MigrationCalendarPreview.Plan', text)
                self.assertNotIn('at_memberships', text)
                if path == administrative:
                    # Rebuilder accepts only the account binding type, not direct projections.
                    self.assertEqual(text.count('MigrationFieldProjection.AccountBinding'), 1)
                    self.assertNotIn('MigrationFieldProjection', text.replace('MigrationFieldProjection.AccountBinding', ''))
                    self.assertIn('MigrationAcceptanceReview.inspect', text)
                    self.assertIn('rebuildDecisionCommitment', text)
                else:
                    self.assertNotIn('MigrationFieldProjection', text)
                self.assertNotRegex(text, r'(?i)\b(?:https?://|java\.net|okhttp|java\.sql|android\.database|executeSql|rawQuery)')
            else:
                if path == membership_policy:
                    self.assertEqual(text.count(membership_route), 1)
                    self.assertIn('internal class MembershipFilter(val organizationId: UUID, val userId: UUID)', text)
                    self.assertIn('CURRENT_USER("GET", "/auth/v1/user", true)', text)
                    self.assertIn('require(membership == null || route == AuthRoute.CURRENT_USER)', text)
                    self.assertIn('AuthRequest(this, AuthRoute.CURRENT_USER, accessToken, MembershipFilter(organizationId, userId))', text)
                    self.assertIn('const val DATA_SOURCE_MODE = "LOCAL_SQLITE"', text)
                    self.assertIn('private const val PROJECT_REF = ""', text)
                    self.assertIn('private const val PUBLISHABLE_KEY = ""', text)
                    self.assertNotIn('at_memberships', text.replace(membership_route, '', 1), str(path))
                else:
                    self.assertNotIn('at_memberships', text, str(path))
                self.assertNotIn('MigrationFieldProjection', text, str(path))
                self.assertNotIn('MigrationCalendarPreview', text, str(path))
                self.assertNotIn('MigrationApprovalKeyStore', text, str(path))
                self.assertNotIn('MigrationApprovalStore', text, str(path))
                self.assertNotIn('MigrationApprovalReference', text, str(path))
                self.assertNotIn('MigrationAdministrativeReview', text, str(path))
        self.assertIn('begin;', SQL)
        self.assertTrue(SQL.strip().endswith('commit;'))
        self.assertTrue((ROOT / 'server/test_schema.sql').is_file())
