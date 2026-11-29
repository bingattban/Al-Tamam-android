"""Run the exact isolated journal SQL against the existing V7 schema using real SQLite."""
import pathlib, re, sqlite3, tempfile, unittest
from contextlib import closing
from verify_j07_membership import baseline, install_v7, attendance

ROOT = pathlib.Path(__file__).resolve().parents[1]
CODE = ROOT / 'app/src/main/java/com/altamam/app'
SOURCE = (CODE / 'data/local/AttendanceChangeJournalPreflight.kt').read_text()
SCHEMA = re.findall(r'"""(.*?)"""', SOURCE, re.S)
MATCH = re.search(r'const val MATCH_GENERATION = "([^"]+)"', SOURCE).group(1)
READ = re.search(r'const val READ_BATCH = "([^"]+)"', SOURCE).group(1)
TABLE = 'attendance_sync_dirty_preflight'

class AttendanceChangeJournal(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup)
        self.path = pathlib.Path(self.tmp.name) / 'fixture.db'
        self.db = sqlite3.connect(self.path); self.addCleanup(self.db.close)
        self.db.execute('PRAGMA journal_mode=WAL')
        baseline(self.db); install_v7(self.db); self.db.commit()
        with self.db:
            for sql in SCHEMA: self.db.execute(sql)

    def rows(self, review=0, limit=256):
        return self.db.execute(READ, (review,limit)).fetchall()

    def ack(self, marker):
        return self.db.execute('DELETE FROM '+TABLE+' WHERE '+MATCH, marker[:3]).rowcount

    def test_insert_rollback_and_commit(self):
        with self.assertRaises(RuntimeError):
            with self.db:
                attendance(self.db,'a','2026-01-06')
                self.assertEqual(len(self.rows()),1)
                raise RuntimeError('simulate failure')
        self.assertEqual(self.rows(),[])
        self.assertEqual(self.db.execute('SELECT count(*) FROM daily_attendance').fetchone(),(0,))
        with self.db: attendance(self.db,'a','2026-01-06')
        self.assertEqual(self.rows()[0][:2],('emp1','2026-01-06'))

    def test_stale_ack_does_not_clear_new_change(self):
        with self.db: attendance(self.db,'a','2026-01-06')
        old = self.rows()[0]
        with self.db: self.db.execute("UPDATE daily_attendance SET version=version+1 WHERE id='a'")
        current = self.rows()[0]
        self.assertNotEqual(old[2], current[2])
        with self.db: self.assertEqual(self.ack(old),0)
        self.assertEqual(self.rows(),[current])
        with self.db: self.assertEqual(self.ack(current),1)
        self.assertEqual(self.rows(),[])

    def test_ack_rolls_back_with_baseline(self):
        with self.db: attendance(self.db,'a','2026-01-06')
        marker=self.rows()[0]
        with self.assertRaises(RuntimeError):
            with self.db:
                self.db.execute("INSERT INTO system_meta VALUES('test_sync_baseline','saved')")
                self.assertEqual(self.ack(marker),1)
                raise RuntimeError('abort baseline commit')
        self.assertEqual(self.rows(),[marker])
        self.assertIsNone(self.db.execute("SELECT 1 FROM system_meta WHERE meta_key='test_sync_baseline'").fetchone())

    def test_delete_reinsert_stays_review(self):
        with self.db: attendance(self.db,'a','2026-01-06')
        with self.db:
            self.db.execute("DELETE FROM daily_attendance WHERE id='a'")
            attendance(self.db,'b','2026-01-06')
        self.assertEqual(self.rows(),[])
        marker=self.rows(1)[0]
        with self.db: self.assertEqual(self.ack(marker),0)
        self.assertEqual(self.rows(1),[marker])

    def test_key_change_marks_both_keys_for_review(self):
        with self.db:
            attendance(self.db,'a','2026-01-06')
            self.db.execute("UPDATE daily_attendance SET attendance_date='2026-01-07' WHERE id='a'")
        self.assertEqual(self.rows(),[])
        self.assertEqual([r[1] for r in self.rows(1)],['2026-01-06','2026-01-07'])

    def test_replace_marks_review_with_recursive_triggers(self):
        with self.db:
            attendance(self.db,'a','2026-01-06')
            self.db.execute("INSERT OR REPLACE INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,approved_at) VALUES('b','emp1','2026-01-06','status-present','manual','t')")
        self.assertEqual(self.rows(),[])
        self.assertEqual(len(self.rows(1)),1)

    def test_reopen_persists_markers_and_batches(self):
        with self.db:
            attendance(self.db,'a','2026-01-06'); attendance(self.db,'b','2026-01-07')
        expected=self.rows()
        with closing(sqlite3.connect(self.path)) as other:
            self.assertEqual(other.execute(READ,(0,1)).fetchall(),expected[:1])
            self.assertEqual(other.execute(READ,(0,256)).fetchall(),expected)
        self.assertEqual(self.db.execute('PRAGMA integrity_check').fetchone(),('ok',))

    def test_not_installed_in_application(self):
        for p in CODE.rglob('*.kt'):
            if p.name != 'AttendanceChangeJournalPreflight.kt':
                self.assertNotIn('AttendanceChangeJournalPreflight',p.read_text(),str(p))
                self.assertNotIn(TABLE,p.read_text(),str(p))
        self.assertNotIn('android.permission.INTERNET',(ROOT/'app/src/main/AndroidManifest.xml').read_text())
