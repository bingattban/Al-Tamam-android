"""Static guards for the isolated SQL pilot; executable database fixtures are separate."""
import unittest
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1]
SQL = (ROOT/'server/schema_rollover_sync.sql').read_text().lower()
FIXTURE = (ROOT/'server/test_schema_rollover_sync.sql').read_text().lower()

class CloudRolloverTests(unittest.TestCase):
    def test_private_access(self):
        for term in ('security invoker set search_path', 'enable row level security',
                     'from public,anon,authenticated,service_role', "m.role in ('super_admin','admin')", 'm.active and o.active'):
            self.assertIn(term, SQL)
        self.assertLess(SQL.index('rollover not authorized'), SQL.index('return false'))

    def test_insert_only_and_window(self):
        for term in ('p_date > today', 'p_date<today-9', "month_state not in ('open','prelim_closed')", 'month_state is distinct from expected_state',
                     'downstream attendance requires review', "'asia/aden'", 'return false'):
            self.assertIn(term, SQL)
        for term in ('update public.at_attendance','delete from public.at_attendance','on conflict'):
            self.assertNotIn(term, SQL)

    def test_grant_priority_and_origin(self):
        for term in ('ambiguous covering grant', 'unfrozen covering grant', "source_kind:='grant_auto'",
                     'preceding grant inconsistent', 'selected_grant.end_date<>p_date-1', "source_kind:='smart_pending'",
                     'origin_kind:=selected_grant.grant_type','r.revision=prev.revision','r.status_id=prev.status_id','unknown pending origin'):
            self.assertIn(term, SQL)
        self.assertLess(SQL.index('ambiguous covering grant'), SQL.index('missing previous attendance'))

    def test_no_invented_status(self):
        for term in ('missing first-day approval','missing previous attendance',"previous_code in ('present','absent')",'unsupported preceding status requires review',
                     'employee history not confirmed','rollover status history not confirmed'):
            self.assertIn(term, SQL)

    def test_atomic_provenance(self):
        for term in ('in share row exclusive mode nowait','before update or delete on at_private.rollover_provenance',
                     'foreign key (organization_id,grant_id,employee_id)', 'previous_revision bigint', 'revision bigint not null check (revision = 1)'):
            self.assertIn(term, SQL)
        self.assertLess(SQL.index('insert into public.at_attendance'),SQL.index('insert into public.at_audit_logs'))
        self.assertLess(SQL.index('insert into public.at_audit_logs'),SQL.index('insert into at_private.rollover_provenance'))

    def test_fixture_and_app_isolation(self):
        self.assertTrue(FIXTURE.strip().endswith('rollback;'))
        for term in ('supervisor rollover accepted','future rollover accepted','missing previous accepted','unknown pending accepted',
                     'outside window accepted','incorrect leave provenance','incorrect permission provenance','rollover rollback failed',
                     'incorrect ordinary provenance','downstream gap accepted','duplicate rollover audit','rollover provenance mutated',
                     'disabled actor replay accepted','rollover function exposed'):
            self.assertIn(term,FIXTURE)
        app=ROOT/'app/src/main'
        self.assertNotIn('android.permission.INTERNET',(app/'AndroidManifest.xml').read_text())
        for p in app.rglob('*.kt'):
            self.assertNotIn('apply_rollover_sync',p.read_text())

if __name__=='__main__': unittest.main()
