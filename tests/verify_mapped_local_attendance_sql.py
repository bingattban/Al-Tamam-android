import pathlib
import re
import sqlite3
import unittest

ROOT=pathlib.Path(__file__).resolve().parents[1]
SOURCE=(ROOT/'app/src/main/java/com/altamam/app/data/local/AttendanceReadQueries.kt').read_text()
QUERY=re.search(r'fun readMappedLocalAttendance\(.*?db\.rawQuery\("""(.*?)"""',SOURCE,re.S).group(1)

class MappedLocalAttendanceSql(unittest.TestCase):
    def setUp(self):
        self.db=sqlite3.connect(':memory:')
        self.addCleanup(self.db.close)
        self.db.executescript("""
            CREATE TABLE employees(id TEXT PRIMARY KEY);
            CREATE TABLE statuses(id TEXT PRIMARY KEY);
            CREATE TABLE system_meta(meta_key TEXT PRIMARY KEY,meta_value TEXT);
            CREATE TABLE daily_attendance(employee_id TEXT NOT NULL,attendance_date TEXT NOT NULL,
                status_id TEXT NOT NULL,version INTEGER NOT NULL,
                UNIQUE(employee_id,attendance_date));
            INSERT INTO employees VALUES('0007'),('7'),('missing-status');
            INSERT INTO statuses VALUES('present'),('absent');
            INSERT INTO daily_attendance VALUES
              ('0007','2026-12-10','present',7),
              ('7','2026-12-10','absent',2),
              ('0007','2026-12-09','absent',3),
              ('missing-status','2026-12-10','unknown',1),
              ('missing-employee','2026-12-10','present',1);
        """)

    def read(self,employee='0007',day='2026-12-10'):
        return self.db.execute(QUERY,(employee,day)).fetchall()

    def test_exact_keys_and_no_writes(self):
        before=self.db.total_changes
        self.assertEqual(self.read(),[('0007','2026-12-10','present',7)])
        self.assertEqual(self.read('7'),[('7','2026-12-10','absent',2)])
        self.assertEqual(self.read(day='2026-12-09'),[('0007','2026-12-09','absent',3)])
        self.assertEqual(self.read("0007' OR 1=1 --"),[])
        self.assertEqual(self.read('missing-status'),[])
        self.assertEqual(self.read('missing-employee'),[])
        self.assertEqual(self.db.total_changes,before)

    def test_restore_mode_blocks_read(self):
        self.db.execute("INSERT INTO system_meta VALUES('integrity_restore_mode','1')")
        self.assertEqual(self.read(),[])
        self.db.execute("DELETE FROM system_meta WHERE meta_key='integrity_restore_mode'")
        self.assertEqual(len(self.read()),1)

if __name__=='__main__': unittest.main()
