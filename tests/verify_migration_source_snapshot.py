"""Exercise exact projections against actual V8 SQLite DDL, not Android instrumentation."""
import re
import sqlite3
import unittest
from verify_j07_membership import baseline, install_v7
from verify_reminder_storage_v8 import DDL
from verify_section_b import ROOT

SOURCE = (ROOT / 'app/src/main/java/com/altamam/app/data/local/MigrationSourceSnapshot.kt').read_text()
PROJECTIONS = re.findall(r'Projection\("([a-z_]+)", "([^"]+)", "([^"]+)"(?:, "([^"]+)")?\s*\)', SOURCE)

class MigrationSourceSnapshotTest(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(':memory:')
        self.addCleanup(self.db.close)
        baseline(self.db)
        install_v7(self.db)
        for sql in DDL:
            self.db.execute(sql)
    def query(self, p):
        table, fields, order, condition = p
        args = ('audit_deleted_sha256:', 'audit_deleted_sha256;') if table == 'system_meta' else ()
        return self.db.execute(f'SELECT {fields} FROM {table}{condition} ORDER BY {order}', args)
    def test_inventory_matches_v8_and_only_explicit_credential_exclusions(self):
        tables = {row[0] for row in self.db.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")}
        self.assertEqual(len(PROJECTIONS), 19)
        self.assertEqual(tables, {p[0] for p in PROJECTIONS})
        for p in PROJECTIONS:
            table = p[0]
            actual = {row[1] for row in self.db.execute(f'PRAGMA table_info({table})')}
            projected = {d[0] for d in self.query(p).description}
            if table == 'users':
                actual -= {'password_hash', 'internal_email', 'auth_version'}
            if table in {'employee_history', 'status_definition_history', 'reminder_notes'}:
                actual.add('source_rowid')
            self.assertEqual(projected, actual, table)
    def test_meta_filter_excludes_security_and_journal_state(self):
        marker = 'audit_deleted_sha256:' + 'a' * 64
        keys = [('dataset_kind','fixture'), ('last_rollover_date','2026-01-01'), (marker,'2'), ('secret','private-data'), ('daily_pending_x','private-data')]
        self.db.executemany('INSERT OR REPLACE INTO system_meta VALUES (?,?)', keys)
        p = next(p for p in PROJECTIONS if p[0] == 'system_meta')
        self.assertEqual(dict(self.query(p).fetchall()), dict(keys[:3]))
    def test_history_preserves_original_rowid_and_text(self):
        p = next(p for p in PROJECTIONS if p[0] == 'employee_history')
        rows = self.query(p).fetchall()
        self.assertEqual([r[-1] for r in rows], [r[0] for r in self.db.execute('SELECT rowid FROM employee_history ORDER BY rowid')])
        self.assertEqual(len(rows), self.db.execute('SELECT count(*) FROM employee_history').fetchone()[0])
        p = next(p for p in PROJECTIONS if p[0] == 'employees')
        self.assertEqual(len(self.query(p).fetchall()), self.db.execute('SELECT count(*) FROM employees').fetchone()[0])
