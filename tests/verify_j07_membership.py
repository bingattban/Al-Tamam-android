"""Execute the production V7 SQL on host SQLite. Android lifecycle tests are separate."""
import re, sqlite3, unittest, tempfile
from pathlib import Path
from verify_section_b import ROOT, create_schema, insert_seed, install_rules
from verify_f_close import apply_v5
from verify_section_g import install_v6
SOURCE=(ROOT/'app/src/main/java/com/altamam/app/data/local/MembershipV7.kt').read_text()
REPO=(ROOT/'app/src/main/java/com/altamam/app/data/AlTamamRepository.kt').read_text()

def statements(name, end):
    return re.findall(r'"""(.*?)"""', SOURCE.split(name,1)[1].split(end,1)[0], re.S)
SCHEMA=statements('private val schema = listOf(', 'private val legacy')
LEGACY=statements('private val legacy = listOf(', 'private val guards')
GUARDS=statements('private val guards = listOf(', 'fun install(')
CHECKS=statements('val checks = listOf(', 'for (check in checks)')
DROPS=['trg_attendance_eligible_insert','trg_attendance_eligible_update','trg_v6_member_overlap_insert','trg_v6_member_overlap_update','trg_v6_grant_overlap_update']

def install_v7(db):
    for sql in SCHEMA+LEGACY: db.execute(sql)
    for name in DROPS: db.execute('DROP TRIGGER IF EXISTS '+name)
    for sql in GUARDS: db.execute(sql)
    for sql in CHECKS:
        if db.execute(sql).fetchone(): raise sqlite3.IntegrityError('V7 validation failure')

def baseline(db):
    db.execute('PRAGMA foreign_keys=ON'); db.execute('PRAGMA recursive_triggers=ON')
    create_schema(db); insert_seed(db); install_rules(db); apply_v5(db); install_v6(db)
    db.execute("INSERT INTO statuses(id,code_key,name,symbol,color_hex,is_system,created_at,updated_at) VALUES('status-leave','leave','إجازة','ج','#FFFF00',1,'t','t')")

def grant(db,g,start,end,member='emp1'):
    db.execute("INSERT INTO leave_permission_grants(id,grant_type,scope_type,start_date,end_date,created_at) VALUES(?,'leave','individual',?,?,'t')",(g,start,end))
    db.execute('INSERT INTO leave_permission_members VALUES(?,?)',(g,member))
    db.execute('UPDATE leave_permission_grants SET is_frozen=1 WHERE id=?',(g,))

def attendance(db,id,date,g=None):
    db.execute('INSERT INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,grant_id,approved_at) VALUES(?,\'emp1\',?,?,?,?,\'t\')',(id,date,'status-leave' if g else 'status-present','grant_auto' if g else 'manual',g))

def remove(db,date):
    db.execute("UPDATE employees SET is_active=0,removed_date=?,version=version+1 WHERE id='emp1'",(date,))

def rejoin(db,start):
    # Exact statements from repository, using an isolated fixture date instead of the wall clock.
    removed=db.execute("SELECT removed_date FROM employees WHERE id='emp1'").fetchone()[0]
    assert start>removed
    archive=re.search(r'db.execSQL\("(INSERT INTO excluded_attendance.*?)", arrayOf\(employeeId,removed\)\)',REPO).group(1)
    db.execute(archive,('emp1',removed))
    db.execute('DELETE FROM daily_attendance WHERE employee_id=? AND attendance_date>?',('emp1',removed))
    db.execute('INSERT INTO employee_membership_periods(employee_id,start_date) VALUES(?,?)',('emp1',start))
    db.execute("UPDATE employees SET is_active=1,removed_date=NULL,version=version+1 WHERE id='emp1'")

class MembershipTests(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory(); self.path=Path(self.tmp.name)/'demo.db';self.db=sqlite3.connect(self.path);baseline(self.db)
    def tearDown(self): self.db.close();self.tmp.cleanup()
    def validate(self):
        for sql in CHECKS: self.assertIsNone(self.db.execute(sql).fetchone(),sql)
        self.assertEqual(self.db.execute('PRAGMA foreign_key_check').fetchall(),[])
    def test_migration_preserves_removed_future_rows_and_grant(self):
        grant(self.db,'g1','2026-01-08','2026-01-25');attendance(self.db,'a','2026-01-20','g1');remove(self.db,'2026-01-10');self.db.commit()
        with self.db: install_v7(self.db); self.db.execute('PRAGMA user_version=7')
        self.db.close();self.db=sqlite3.connect(self.path);self.db.execute('PRAGMA foreign_keys=ON')
        self.assertEqual(self.db.execute("SELECT start_date,end_date FROM employee_membership_periods WHERE employee_id='emp1'").fetchall(),[('2026-01-05','2026-01-10')]);self.assertEqual(self.db.execute("SELECT id FROM daily_attendance WHERE id='a'").fetchone(),('a',));self.assertEqual(self.db.execute("SELECT period_start,period_end FROM effective_grant_members WHERE grant_id='g1'").fetchone(),('2026-01-05','2026-01-10'));self.assertEqual(self.db.execute('PRAGMA user_version').fetchone(),(7,));self.validate()
    def test_multiple_returns_preserve_identity_and_gap(self):
        install_v7(self.db);attendance(self.db,'a','2026-01-09');remove(self.db,'2026-01-10');rejoin(self.db,'2026-01-20');attendance(self.db,'b','2026-01-20');remove(self.db,'2026-01-22');rejoin(self.db,'2026-01-30');
        self.assertEqual(self.db.execute("SELECT start_date,end_date FROM employee_membership_periods WHERE employee_id='emp1' ORDER BY start_date").fetchall(),[('2026-01-05','2026-01-10'),('2026-01-20','2026-01-22'),('2026-01-30',None)])
        self.assertEqual(self.db.execute("SELECT employee_id FROM employee_code_registry WHERE employee_code='100'").fetchone(),('emp1',));self.assertEqual(self.db.execute("SELECT id FROM daily_attendance ORDER BY id").fetchall(),[('a',),('b',)]);self.validate()
    def test_old_grant_archived_and_never_carries_into_new_membership(self):
        install_v7(self.db);grant(self.db,'g1','2026-01-08','2026-01-25');attendance(self.db,'old','2026-01-20','g1');remove(self.db,'2026-01-10');rejoin(self.db,'2026-01-20')
        self.assertEqual(self.db.execute('SELECT id,grant_id FROM excluded_attendance').fetchall(),[('old','g1')]);self.assertEqual(self.db.execute('SELECT grant_id,employee_id FROM leave_permission_members').fetchall(),[('g1','emp1')]);self.assertIsNone(self.db.execute("SELECT id FROM daily_attendance WHERE attendance_date='2026-01-20'").fetchone())
        with self.assertRaises(sqlite3.IntegrityError): attendance(self.db,'stale','2026-01-21','g1')
        grant(self.db,'g2','2026-01-20','2026-01-22');attendance(self.db,'new','2026-01-20','g2');self.validate()
        with self.assertRaises(sqlite3.IntegrityError): self.db.execute("DELETE FROM excluded_attendance WHERE id='old'")
    def test_outside_service_and_same_day_overlap_rejected(self):
        install_v7(self.db);remove(self.db,'2026-01-10')
        with self.assertRaises(sqlite3.IntegrityError): self.db.execute("INSERT INTO employee_membership_periods VALUES('emp1','2026-01-10',NULL)")
        with self.assertRaises(sqlite3.IntegrityError): self.db.execute("UPDATE employees SET is_active=1,removed_date=NULL WHERE id='emp1'")
        rejoin(self.db,'2026-01-20')
        with self.assertRaises(sqlite3.IntegrityError): attendance(self.db,'outside','2026-01-11')
        with self.assertRaises(sqlite3.IntegrityError): self.db.execute("UPDATE employee_membership_periods SET end_date='2026-01-15' WHERE employee_id='emp1' AND start_date='2026-01-05'")
        self.validate()
    def test_new_employee_automatically_gets_period(self):
        install_v7(self.db);self.db.execute("INSERT INTO employees(id,employee_code,rank,full_name,shift_id,joined_date,created_at,updated_at) VALUES('emp3','300','جندي','اسم رباعي فرد جديد','sh1','2026-01-20','t','t')")
        self.assertEqual(self.db.execute("SELECT start_date,end_date FROM employee_membership_periods WHERE employee_id='emp3'").fetchone(),('2026-01-20',None));self.validate()
    def test_rejoin_failure_rolls_back_archival(self):
        install_v7(self.db);grant(self.db,'g1','2026-01-08','2026-01-25');attendance(self.db,'old','2026-01-20','g1');remove(self.db,'2026-01-10');self.db.commit()
        with self.assertRaises(sqlite3.IntegrityError):
            with self.db:
                rejoin(self.db,'2026-01-20');self.db.execute("INSERT INTO employee_membership_periods VALUES('emp1','2026-01-21',NULL)")
        self.assertEqual(self.db.execute("SELECT is_active,removed_date FROM employees WHERE id='emp1'").fetchone(),(0,'2026-01-10'));self.assertEqual(self.db.execute('SELECT count(*) FROM excluded_attendance').fetchone(),(0,));self.assertEqual(self.db.execute("SELECT id FROM daily_attendance WHERE id='old'").fetchone(),('old',));self.validate()
    def test_legacy_backup_backfill_and_v7_roundtrip(self):
        install_v7(self.db);grant(self.db,'g1','2026-01-08','2026-01-25');attendance(self.db,'old','2026-01-20','g1');remove(self.db,'2026-01-10');rejoin(self.db,'2026-01-20')
        tables=re.search(r'internal val BACKUP_TABLES = listOf\((.*?)\n\)',(ROOT/'app/src/main/java/com/altamam/app/data/local/BackupPayloadQueries.kt').read_text(),re.S).group(1)
        tables=[t for t in re.findall(r'"([a-z_]+)"',tables) if t not in {"reminder_notes", "reminder_deliveries"}]  # this fixture intentionally models V7
        snapshots={t:self.db.execute('SELECT * FROM '+t).fetchall() for t in tables}
        # Recreate V7 in a separate database, and load using the same FK-safe table order.
        other=sqlite3.connect(':memory:');baseline(other);install_v7(other)
        try:
            with other:
                other.execute("INSERT OR REPLACE INTO system_meta VALUES('integrity_restore_mode','1')")
                for t in reversed(tables): other.execute('DELETE FROM '+t)
                other.execute("INSERT OR REPLACE INTO system_meta VALUES('integrity_restore_mode','1')")
                for t,rows in snapshots.items():
                    for row in rows: other.execute('INSERT INTO '+t+' VALUES('+','.join('?' for _ in row)+')',row)
                for q in CHECKS: self.assertIsNone(other.execute(q).fetchone())
                other.execute("DELETE FROM system_meta WHERE meta_key='integrity_restore_mode'")
            for t in tables: self.assertEqual(other.execute('SELECT * FROM '+t).fetchall(),snapshots[t],t)
            self.assertEqual(other.execute('PRAGMA foreign_key_check').fetchall(),[])
        finally: other.close()
    def test_new_grant_overlap_same_period_is_rejected(self):
        install_v7(self.db);grant(self.db,'g1','2026-01-08','2026-01-10')
        with self.assertRaises(sqlite3.IntegrityError): grant(self.db,'g2','2026-01-09','2026-01-11')
    def test_actual_read_query_excludes_gap(self):
        install_v7(self.db);attendance(self.db,'a','2026-01-09');attendance(self.db,'outside','2026-01-14');remove(self.db,'2026-01-10');rejoin(self.db,'2026-01-20');attendance(self.db,'b','2026-01-20')
        q=(ROOT/'app/src/main/java/com/altamam/app/data/local/ReportingReadQueries.kt').read_text().split('internal fun readEmployeeAttendanceRange(',1)[1].split('db.rawQuery(',1)[1].split('"""',2)[1]
        self.assertEqual([r[0] for r in self.db.execute(q,('emp1','2026-01-01','2026-01-31')).fetchall()],['a','b']);self.validate()
    def test_supervisor_not_reactivated_on_return(self):
        install_v7(self.db)
        self.db.execute("INSERT INTO users(id,username,internal_email,password_hash,full_name,role,linked_employee_id,is_active,created_at,updated_at) VALUES('sup','demo','demo@example.invalid','hash','DEMO','supervisor','emp1',1,'t','t')")
        # Authentication trigger installation is part of SQLiteOpenHelper; host rule extractor includes it.
        remove(self.db,'2026-01-10');rejoin(self.db,'2026-01-20')
        self.assertEqual(self.db.execute("SELECT is_active FROM users WHERE id='sup'").fetchone(),(0,));self.validate()
if __name__=='__main__':unittest.main()
