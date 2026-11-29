"""Verify exact audit-marker SQL on SQLite; no production data or Android timing claims."""
import re
import sqlite3
import unittest
from pathlib import Path

SOURCE = (Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app/data/local/AuditLogQueries.kt').read_text()
QUERY = re.search(r'fun auditDeletionMarkers.*?db.rawQuery\("([^"]+)"', SOURCE, re.S)[1]
PREFIX = re.search(r'AUDIT_DELETION_PREFIX = "([^"]+)"', SOURCE)[1]
END = re.search(r'AUDIT_DELETION_END = "([^"]+)"', SOURCE)[1]
OLD = 'SELECT meta_key,meta_value FROM system_meta WHERE substr(meta_key,1,?)=?'

class AuditQueryOptimization(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(':memory:')
        self.addCleanup(self.db.close)
        self.db.execute('CREATE TABLE system_meta(meta_key TEXT PRIMARY KEY, meta_value TEXT NOT NULL)')
        self.db.executemany('INSERT INTO system_meta VALUES (?,?)', ((f'other_{i}', '1') for i in range(10000)))
        self.keys = [PREFIX, PREFIX+'a'*64, PREFIX+'ب', PREFIX+'bad', PREFIX+'\U0010ffff', END, END+'a', PREFIX[:-1], PREFIX.upper(), 'a'+PREFIX]
        self.db.executemany('INSERT INTO system_meta VALUES (?,?)', ((key, '2') for key in self.keys))

    def test_range_equivalent_including_invalid_markers(self):
        old = self.db.execute(OLD, (len(PREFIX), PREFIX)).fetchall()
        new = self.db.execute(QUERY, (PREFIX, END)).fetchall()
        self.assertCountEqual(old, new)
        self.assertEqual({key for key, _ in new}, {key for key in self.keys if key.startswith(PREFIX)})

    def test_query_uses_primary_key_range(self):
        old = ' '.join(row[3] for row in self.db.execute('EXPLAIN QUERY PLAN '+OLD, (len(PREFIX), PREFIX)))
        new = ' '.join(row[3] for row in self.db.execute('EXPLAIN QUERY PLAN '+QUERY, (PREFIX, END)))
        self.assertIn('SCAN', old)
        self.assertIn('SEARCH', new)
        self.assertIn('meta_key>? AND meta_key<?', new)

    def test_stream_counts_and_null_identity_retained(self):
        merge = SOURCE.split('internal fun mergeBackupAudit(',1)[1]
        self.assertNotIn('buildList', merge)
        self.assertNotIn('groupingBy', merge)
        self.assertIn('if (c.isNull(it)) null else c.getString(it)', merge)
        self.assertIn('counts[key] = (counts[key] ?: 0) + 1', merge)
        self.assertLess(merge.index('validateBackupAuditRows(incoming)'),merge.index('db.rawQuery('))

if __name__ == '__main__': unittest.main()
