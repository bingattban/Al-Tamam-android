"""Check offline projection inventory against both source and target definitions."""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
LOCAL = ROOT / 'app/src/main/java/com/altamam/app/data/local'


class MigrationFieldProjectionTests(unittest.TestCase):
    def setUp(self):
        self.source = dict(re.findall(r'Projection\("(\w+)", "([^"]+)"', (LOCAL / 'MigrationSourceSnapshot.kt').read_text()))
        self.source = {t: {c.split(' AS ')[-1] for c in fields.split(',')} for t, fields in self.source.items()}
        self.code = (LOCAL / 'MigrationFieldProjection.kt').read_text()
        self.rules = {}
        for table, target, spec in re.findall(r'"(\w+)" to rule\(("\w+"|null), "([^"]+)"\)', self.code.split("private val implemented",1)[0]):
            pairs = [tuple(token.split('=', 1)) if '=' in token else (token, token) for token in spec.split()]
            self.assertEqual(len(pairs), len(dict(pairs)))
            self.rules[table] = (None if target == 'null' else target.strip('"'), dict(pairs))
        self.cloud = {}
        for file in (ROOT / 'server').glob('schema*.sql'):
            for table, ddl in re.findall(r'create table(?: if not exists)? public\.(\w+)\s*\((.*?)\n\);', file.read_text(), re.I | re.S):
                self.cloud[table] = set(re.findall(r'(?:^|,)\s*(\w+)\s+(?:uuid|text|date|bigint|integer|boolean|timestamptz|time)\b', ddl, re.M))

    def test_all_source_fields_classified_once(self):
        self.assertEqual(len(self.source), 19)
        self.assertEqual(self.source.keys(), self.rules.keys())
        for table, (target, fields) in self.rules.items():
            with self.subTest(table=table):
                self.assertEqual(self.source[table], fields.keys())
                self.assertEqual(len(set(v for v in fields.values() if v != '!')), sum(v != '!' for v in fields.values()))

    def test_candidate_fields_exist_in_current_cloud_ddl(self):
        for table, (target, fields) in self.rules.items():
            with self.subTest(table=table):
                candidates = {v for v in fields.values() if v != '!'}
                if target is None:
                    self.assertFalse(candidates)
                else:
                    self.assertLessEqual(candidates, self.cloud[target])

    def test_implemented_projections_cover_exact_target_columns(self):
        tables = re.search(r'private val implemented = setOf\(([^\n]+)\)', self.code).group(1)
        implemented = re.findall(r'"(\w+)"', tables)
        self.assertEqual(len(implemented), 5)
        for table in implemented:
            target, fields = self.rules[table]
            with self.subTest(table=table):
                self.assertNotIn('!', fields.values())
                extras = {'organization_id', 'source_snapshot_id'} if table == 'audit_logs' else {'organization_id'}
                self.assertEqual(set(fields.values()) | extras, self.cloud[target])
        self.assertEqual(self.cloud['at_imported_audit_deletions'], {'organization_id', 'source_snapshot_id', 'event_digest', 'deleted_count'})
        self.assertIn('val readyForWrite: Boolean get() = false', self.code)

    def test_operational_preview_matches_target_columns_without_claiming_lossless(self):
        tables = re.search(r'private val operational = setOf\((.*?)\)', self.code, re.S).group(1)
        operational = re.findall(r'"(\w+)"', tables)
        self.assertEqual(set(operational), {'shifts', 'statuses', 'employees', 'employee_code_registry',
                                           'status_definition_history', 'employee_history', 'daily_attendance'})
        for table in operational:
            target, fields = self.rules[table]
            with self.subTest(table=table):
                self.assertEqual({v for v in fields.values() if v != '!'} | {'organization_id'}, self.cloud[target])
        for table in ('employee_history', 'status_definition_history'):
            self.assertEqual(self.rules[table][1]['source_rowid'], 'revision')
        self.assertEqual(sum(v == '!' for _, fields in self.rules.values() for v in fields.values()), 50)
        self.assertIn('val readyForWrite: Boolean get() = false', self.code)

    def test_account_grant_preview_target_inventory(self):
        for table in ('users', 'leave_permission_grants', 'reminder_notes'):
            target, fields = self.rules[table]
            extras = {'organization_id', 'author_user_id'} if table == 'reminder_notes' else {'organization_id'}
            self.assertEqual({v for v in fields.values() if v != '!'} | extras, self.cloud[target])
        self.assertEqual(self.cloud['at_supervisor_scope'], {'organization_id', 'user_id', 'employee_id'})
        self.assertIn('accountGrantPreview', self.code)
        self.assertEqual(self.rules['reminder_notes'][1]['author'], '!')

    def test_active_evidence_preserves_all_source_fields_separately(self):
        match = re.search(r'private val activeEvidence = rule\("(\w+)",\s*"([^"]+)"\)', self.code)
        target, spec = match.groups()
        pairs = dict(tuple(token.split('=', 1)) if '=' in token else (token, token) for token in spec.split())
        self.assertEqual(set(pairs), self.source['daily_attendance'])
        self.assertEqual(len(pairs), 12)
        self.assertEqual(set(pairs.values()) | {'organization_id', 'source_snapshot_id'}, self.cloud[target])
        self.assertEqual(sum(v == '!' for v in self.rules['daily_attendance'][1].values()), 8)
        self.assertIn('activeAttendanceEvidencePreview', self.code)
        self.assertIn('val readyForWrite: Boolean get() = false', self.code)

    def test_original_history_preserves_all_columns(self):
        section=self.code.split('private val originalHistory = linkedMapOf(',1)[1].split('fun originalHistoryPreview',1)[0]
        for source,target,spec in re.findall(r'"(\w+)" to rule\("(\w+)", "([^"]+)"\)',section):
            pairs=dict(tuple(token.split('=',1)) if '=' in token else (token,token) for token in spec.split())
            self.assertEqual(set(pairs),self.source[source])
            self.assertEqual(set(pairs.values()) | {'organization_id','source_snapshot_id'},self.cloud[target])
        self.assertEqual(len(re.findall(r' to rule\(',section)),2)

    def test_reminder_evidence_preserves_all_original_columns(self):
        section=self.code.split('private val reminderEvidence = linkedMapOf(',1)[1].split('fun reminderEvidencePreview',1)[0]
        for source,target,spec in re.findall(r'"(\w+)" to rule\("(\w+)", "([^"]+)"\)',section):
            pairs=dict(tuple(token.split('=',1)) if '=' in token else (token,token) for token in spec.split())
            self.assertEqual(set(pairs),self.source[source])
            self.assertEqual(set(pairs.values()) | {'organization_id','source_snapshot_id'},self.cloud[target])
        self.assertEqual(len(re.findall(r' to rule\(',section)),2)
        self.assertNotIn('read_at',self.cloud['at_imported_reminder_deliveries'])

    def test_excel_import_evidence_preserves_all_original_columns(self):
        section=self.code.split('private val importEvidence = linkedMapOf(',1)[1].split('fun importEvidencePreview',1)[0]
        rules=re.findall(r'"(\w+)" to rule\("(\w+)", "([^"]+)"\)',section)
        self.assertEqual({source for source,_,_ in rules},{'import_runs','import_row_results'})
        for source,target,spec in rules:
            pairs=dict(tuple(token.split('=',1)) if '=' in token else (token,token) for token in spec.split())
            self.assertEqual(set(pairs),self.source[source])
            self.assertEqual(set(pairs.values()) | {'organization_id','source_snapshot_id'},self.cloud[target])

    def test_every_unresolved_field_has_exact_source_evidence(self):
        def pairs(spec):
            return dict(tuple(t.split('=',1)) if '=' in t else (t,t) for t in spec.split())
        evidence = {'daily_attendance': pairs(re.search(r'private val activeEvidence = rule\("\w+",\s*"([^"]+)"\)',self.code).group(1))}
        for block,method in [('originalHistory','originalHistoryPreview'),('reminderEvidence','reminderEvidencePreview'),('importEvidence','importEvidencePreview'),('sourceEvidence','sourceEvidencePreview')]:
            section=self.code.split('private val '+block+' = linkedMapOf(',1)[1].split('fun '+method,1)[0]
            for source,target,spec in re.findall(r'"(\w+)" to rule\("(\w+)", "([^"]+)"\)',section):
                mapping=pairs(spec)
                self.assertEqual(set(mapping),self.source[source])
                self.assertEqual(set(mapping.values()) | {'organization_id','source_snapshot_id'},self.cloud[target])
                evidence[source]=mapping
        unresolved={(t,c) for t,(_,fields) in self.rules.items() for c,v in fields.items() if v=='!'}
        self.assertEqual(len(unresolved),50)
        self.assertFalse({(t,c) for t,c in unresolved if c not in evidence.get(t,{})})
        self.assertFalse({'password_hash','internal_email','auth_version'} & set(evidence['users']))
        self.assertIn('val readyForWrite: Boolean get() = false',self.code)

    def test_generated_calendar_matches_target_schema(self):
        self.assertEqual(self.cloud['at_months'], {'organization_id', 'month_start', 'state'})
        calendar = (LOCAL / 'MigrationCalendarPreview.kt').read_text()
        self.assertIn('DateUtils.getMonthArchiveState(month, referenceToday).name', calendar)
        self.assertIn('MigrationIntegratedReview.requireMatchingReadback', calendar)
        self.assertIn('reviewAllWithCalendar', calendar)
