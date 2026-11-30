"""Host SQLite crash recovery and T01/T04/T09/T15 guards; not Android UI tests."""
import sqlite3
from contextlib import closing
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from verify_section_b import create_schema, insert_seed, install_rules, ROOT
from verify_f_close import apply_v5
from verify_section_g import install_v6

R = (ROOT/'app/src/main/java/com/altamam/app/data/AlTamamRepository.kt').read_text()
INSERT = "INSERT INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,approved_at) VALUES(?, 'emp1', ?, 'status-present', ?, '2026-01-10 00:00:00+03:00')"

class MandatoryHostChecks(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.path = Path(self.tmp.name)/'DEMO-I.db'
        with closing(sqlite3.connect(self.path)) as db, db:
            db.execute('PRAGMA foreign_keys=ON')
            create_schema(db); insert_seed(db); install_rules(db); apply_v5(db); install_v6(db)
            db.execute('PRAGMA user_version=6')
            db.execute(INSERT, ('d1', '2026-01-05', 'manual'))
            db.execute("INSERT OR REPLACE INTO system_meta VALUES('last_rollover_date','2026-01-05')")
    def tearDown(self):
        self.tmp.cleanup()
    def test_T01_T15_abrupt_process_exit_rolls_back_whole_batch_and_retry_is_unique(self):
        # Kill a separate SQLite writer after it has written but before COMMIT.
        code = '''import sqlite3,sys,time
con=sqlite3.connect(sys.argv[1]); con.execute('PRAGMA foreign_keys=ON'); con.execute('BEGIN IMMEDIATE')
con.execute(sys.argv[2], ('d2', '2026-01-06', 'auto_rollover'))
con.execute("UPDATE system_meta SET meta_value='2026-01-06' WHERE meta_key='last_rollover_date'")
con.execute("INSERT INTO audit_logs(action_name,actor_name,target_display,created_at,transaction_id) VALUES('rollover','DEMO','test','t','crash')")
print('UNCOMMITTED',flush=True)
time.sleep(60)
'''
        p = subprocess.Popen([sys.executable,'-c',code,str(self.path),INSERT], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        try:
            self.assertEqual(p.stdout.readline().strip(),'UNCOMMITTED')
        finally:
            p.kill(); p.communicate(timeout=5)
        with closing(sqlite3.connect(self.path)) as db, db:
            db.execute('PRAGMA foreign_keys=ON')
            self.assertEqual(db.execute('PRAGMA user_version').fetchone(),(6,))
            self.assertEqual(db.execute("SELECT id FROM daily_attendance WHERE employee_id='emp1'").fetchall(),[('d1',)])
            self.assertEqual(db.execute("SELECT meta_value FROM system_meta WHERE meta_key='last_rollover_date'").fetchone(),('2026-01-05',))
            self.assertEqual(db.execute("SELECT count(*) FROM audit_logs WHERE transaction_id='crash'").fetchone(),(0,))
            for n in range(6,10): db.execute(INSERT,(f'd{n}',f'2026-01-{n:02d}','auto_rollover'))
            db.execute("UPDATE system_meta SET meta_value='2026-01-09' WHERE meta_key='last_rollover_date'")
        with closing(sqlite3.connect(self.path)) as db, db:
            self.assertEqual(db.execute("SELECT attendance_date FROM daily_attendance WHERE employee_id='emp1' ORDER BY attendance_date").fetchall(),[(f'2026-01-{n:02d}',) for n in range(5,10)])
            with self.assertRaises(sqlite3.IntegrityError): db.execute(INSERT,('duplicate','2026-01-09','manual'))
            self.assertEqual(db.execute('PRAGMA integrity_check').fetchone(),('ok',))
    def test_T04_soft_removal_retains_all_daily_rows(self):
        with closing(sqlite3.connect(self.path)) as db, db:
            db.execute(INSERT,('d2','2026-01-06','auto_rollover'))
            before=db.execute("SELECT * FROM daily_attendance WHERE employee_id='emp1'").fetchall()
            db.execute("UPDATE employees SET is_active=0,removed_date='2026-02-01' WHERE id='emp1'")
            self.assertEqual(db.execute("SELECT * FROM daily_attendance WHERE employee_id='emp1'").fetchall(),before)
    def test_T15_failed_insert_does_not_advance_rollover(self):
        body=R.split('private fun executeAutoRolloverIfNeeded(',1)[1].split('override fun getHomeData(',1)[0]
        self.assertIn('throw DomainException("تعذر حفظ سجل الترحيل',body)
        self.assertLess(body.index('throw DomainException("تعذر حفظ سجل الترحيل'),body.index('// Idempotent metadata update'))

if __name__ == '__main__': unittest.main()
