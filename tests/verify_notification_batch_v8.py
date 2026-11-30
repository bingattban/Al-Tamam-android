"""Exercise actual source SQL with SQLite; no Android or production data."""
import re
import random
from datetime import date, timedelta
import sqlite3
import unittest
from pathlib import Path
P = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app'
SOURCE = (P/'data/local/NotificationReadQueries.kt').read_text()
MEMBERS = re.search(r'db.rawQuery\("""(.*?)"""', SOURCE, re.S)[1]
REMINDERS = re.search(r'db.rawQuery\("(SELECT meta_key, meta_value.*?)"', (P/'data/local/ReminderStorageV8.kt').read_text())[1]
class NotificationBatch(unittest.TestCase):
    def setUp(self):
        self.db=sqlite3.connect(':memory:')
        self.addCleanup(self.db.close)
        self.db.executescript('''
        CREATE TABLE shifts(id TEXT PRIMARY KEY,name TEXT);
        CREATE TABLE employees(id TEXT PRIMARY KEY,employee_code TEXT,shift_id TEXT,is_active INTEGER);
        CREATE TABLE employee_membership_periods(employee_id TEXT,start_date TEXT,end_date TEXT,PRIMARY KEY(employee_id,start_date));
        CREATE TABLE daily_attendance(id TEXT PRIMARY KEY,employee_id TEXT,attendance_date TEXT,status_id TEXT,pending_origin_type TEXT,UNIQUE(employee_id,attendance_date));
        CREATE TABLE system_meta(meta_key TEXT PRIMARY KEY,meta_value TEXT NOT NULL);
        INSERT INTO shifts VALUES ('s','shift');
        INSERT INTO employees VALUES ('a','2','s',1),('b','10','s',1),('c','3','s',1),('d','4','s',0),('e','5','s',1),('f','1','s',1);
        INSERT INTO employee_membership_periods VALUES ('a','2026-11-01','2026-11-28'),('b','2026-11-01',NULL),('c','2026-11-01',NULL),('d','2026-11-01',NULL),('e','2026-11-29',NULL),('f','2026-11-01','2026-11-27');
        INSERT INTO daily_attendance VALUES ('1','a','2026-11-28','pending','leave'),('2','b','2026-11-28','present',NULL),('3','d','2026-11-28','pending','permission'),('4','c','2026-11-27','pending','permission');
        ''')
    def test_active_membership_and_pending_equivalent(self):
        rows=self.db.execute(MEMBERS, ('2026-11-28','pending')).fetchall()
        self.assertEqual([(r[0],r[-2],r[-1]) for r in rows],[('a','1','leave'),('c',None,None),('b',None,None)])
    def test_inclusive_end_and_no_invented_attendance(self):
        rows=self.db.execute(MEMBERS, ('2026-11-29','pending')).fetchall()
        self.assertEqual([r[0] for r in rows],['c','e','b'])
        self.assertTrue(all(r[-2] is None for r in rows))
    def test_membership_start_matches_previous_ordered_lookup(self):
        self.db.execute("UPDATE employee_membership_periods SET end_date='2026-11-10' WHERE employee_id='a'")
        self.db.execute("INSERT INTO employee_membership_periods VALUES ('a','2026-11-20',NULL)")
        for day in ('2026-11-10','2026-11-15','2026-11-20','2026-11-28','2026-11-29'):
            for row in self.db.execute(MEMBERS,(day,'pending')):
                expected=self.db.execute("SELECT start_date FROM employee_membership_periods WHERE employee_id=? AND start_date<=? AND (end_date IS NULL OR end_date>=?) ORDER BY start_date LIMIT 1",(row[0],day,day)).fetchone()[0]
                self.assertEqual(row[-3],expected)
    def test_pending_streak_never_crosses_rejoin(self):
        self.db.execute("UPDATE employee_membership_periods SET end_date='2026-11-26' WHERE employee_id='a'")
        self.db.execute("INSERT INTO employee_membership_periods VALUES ('a','2026-11-28',NULL)")
        self.db.execute("INSERT INTO daily_attendance VALUES ('5','a','2026-11-27','pending','leave')")
        member=self.db.execute(MEMBERS,('2026-11-28','pending')).fetchone()
        self.assertEqual(member[-3],'2026-11-28')
        self.assertEqual(member[-4],'2026-11-28')
        source=(P/'data/local/AttendanceReadQueries.kt').read_text()
        sql=re.search(r'internal fun calculateStreakInternal.*?db.rawQuery\(\s*"""(.*?)"""',source,re.S)[1]
        self.assertEqual(self.db.execute(sql,('a','2026-11-28',member[-3])).fetchall(),[('2026-11-28','pending')])
    def test_nonpending_members_have_no_streak(self):
        rows=self.db.execute(MEMBERS, ('2026-11-28','pending')).fetchall()
        self.assertEqual([(r[0],r[-4]) for r in rows],[('a','2026-11-28'),('c',None),('b',None)])
    def test_batch_streak_matches_old_descending_algorithm(self):
        rng=random.Random(22)
        target=date(2026,11,28)
        for i in range(100):
            emp=f'bulk{i}'
            self.db.execute('INSERT INTO employees VALUES (?,?,?,1)',(emp,str(100+i),'s'))
            start=target-timedelta(days=rng.randrange(0,60))
            self.db.execute('INSERT INTO employee_membership_periods VALUES (?,?,NULL)',(emp,start.isoformat()))
            for j in range(70):
                day=target-timedelta(days=j)
                if j and rng.random()<0.12: continue
                status='pending' if j==0 or rng.random()<0.84 else 'present'
                self.db.execute('INSERT INTO daily_attendance VALUES (?,?,?,?,NULL)',(f'{emp}-{j}',emp,day.isoformat(),status))
        rows=self.db.execute(MEMBERS,(target.isoformat(),'pending')).fetchall()
        self.assertEqual(len([r for r in rows if r[0].startswith('bulk')]),100)
        for row in rows:
            if row[-2] is None: continue
            expected=target
            for day,status in self.db.execute('SELECT attendance_date,status_id FROM daily_attendance WHERE employee_id=? AND attendance_date BETWEEN ? AND ? ORDER BY attendance_date DESC',(row[0],row[-3],target.isoformat())):
                if day!=expected.isoformat() or status!='pending': break
                expected-=timedelta(days=1)
            self.assertEqual(row[-4],(expected+timedelta(days=1)).isoformat(),row[0])
    def test_long_pending_streak_stops_at_membership_boundary(self):
        self.db.executemany('INSERT INTO daily_attendance VALUES (?,?,?,?,NULL)',[(f'long{i}','a',(date(2026,11,28)-timedelta(days=i)).isoformat(),'pending') for i in range(1,90)])
        row=self.db.execute(MEMBERS,('2026-11-28','pending')).fetchone()
        self.assertEqual(row[-4],'2026-11-01')
    def test_projection_is_read_only_and_transaction_owned_by_repository(self):
        projection=(P/'data/local/NotificationProjection.kt').read_text()
        for forbidden in ('beginTransaction(', 'endTransaction(', 'setTransactionSuccessful(', 'db.insert(', 'db.update(', 'db.delete(', 'execSQL('):
            self.assertNotIn(forbidden,projection)
        repo=(P/'data/AlTamamRepository.kt').read_text().split('override fun getSmartNotifications()',1)[1].split('override fun getAnalytics(',1)[0]
        self.assertEqual(repo.count('verifyTransactionActor(db, actor)'),2)
        self.assertLess(repo.index('verifyTransactionActor(db, actor)'),repo.index('buildSmartNotifications('))
        self.assertLess(repo.index('buildSmartNotifications('),repo.rindex('verifyTransactionActor(db, actor)'))
    def test_reminder_prefix_index_and_order(self):
        keys=['other','reminder_note_z','reminder_note','reminder_note_a','reminder_note_','reminder_note`','reminder_noteX','reminder_note_ع']
        self.db.executemany('INSERT INTO system_meta VALUES (?,?)',[(k,'{}') for k in keys])
        old=self.db.execute("SELECT meta_key, meta_value FROM system_meta WHERE substr(meta_key,1,14)='reminder_note_'").fetchall()
        new=self.db.execute(REMINDERS,('reminder_note_','reminder_note`')).fetchall()
        self.assertEqual(old,new)
        self.assertIn('SEARCH',str(self.db.execute('EXPLAIN QUERY PLAN '+REMINDERS,('reminder_note_','reminder_note`')).fetchall()))
    def test_repository_uses_batch_without_per_employee_daily_query(self):
        r=(P/'data/AlTamamRepository.kt').read_text().split('override fun getSmartNotifications()',1)[1].split('override fun getAnalytics(',1)[0]
        projection=(P/'data/local/NotificationProjection.kt').read_text()
        self.assertIn('buildSmartNotifications(db, DateUtils.today(), readIds)',r)
        self.assertIn('readNotificationMembers(db, todayStr)',projection)
        self.assertNotIn('getDailyRecordInternal(',projection)
        self.assertIn('member.pendingStreakStart',projection)
        self.assertNotIn('calculateStreakInternal(',projection)
        self.assertNotIn('members.map',projection)
        self.assertNotIn('getDailyRecordInternal(',r)
        self.assertIn('verifyTransactionActor(db, actor)',r)
    def test_ui_filters_and_home_integrity_guard(self):
        notes=(P/'ui/ReminderNotesActivity.kt').read_text()
        self.assertIn('LaunchedEffect(foreground)',notes)
        self.assertIn('foreground = false; super.onPause()',notes)
        self.assertIn('items(visibleNotes, key = { it.id })',notes)
        home=(P/'ui/HomeFragment.kt').read_text()
        self.assertIn('accounted == total && incomplete == 0',home)
        self.assertIn('segments.sumOf { it.count.toLong() } == card.count.toLong()',home)
        self.assertNotIn('attendancePercentage',home)
if __name__=='__main__': unittest.main()
