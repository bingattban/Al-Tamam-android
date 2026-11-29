"""Execute 03I production SQL against the real V7 schema and compare every alert."""
import sqlite3, unittest
from datetime import date,timedelta
from benchmark_sqlite_baseline import fixture, TARGET, START, DAYS
from benchmark_historical_gaps import read, NEW
from verify_j07_membership import remove, rejoin

class GapFilterTests(unittest.TestCase):
    def setUp(self):
        self.db=sqlite3.connect(':memory:');self.addCleanup(self.db.close);fixture(self.db,5)
    def match(self,today=TARGET):
        old,expected=read(self.db,False,today);new,actual=read(self.db,True,today)
        self.assertEqual(actual,expected);self.assertLessEqual(new,old)
        # Independent calendar enumeration for exact missing dates per eligible period.
        oracle=[]
        for e,c,n,r,s,end in self.db.execute('SELECT e.id,e.employee_code,e.full_name,e.rank,p.start_date,p.end_date FROM employees e JOIN employee_membership_periods p ON p.employee_id=e.id WHERE p.start_date<=? ORDER BY e.id,p.start_date',(today,)):
            first=date.fromisoformat(s);last=min(date.fromisoformat(end or today),date.fromisoformat(today))
            stored={x[0] for x in self.db.execute('SELECT attendance_date FROM daily_attendance WHERE employee_id=? AND attendance_date BETWEEN ? AND ?',(e,s,last.isoformat()))}
            missing=[(first+timedelta(days=i)).isoformat() for i in range((last-first).days+1) if (first+timedelta(days=i)).isoformat() not in stored]
            if missing:oracle.append((e,c,n,r,s,end,len(missing),missing[0],missing[-1]))
        self.assertEqual(actual,oracle)
        return old,new,actual
    def test_all_complete_skipped(self):
        self.assertEqual(self.match(),(5*DAYS,0,[]))
    def test_missing_first_middle_last_and_empty(self):
        self.db.execute("DELETE FROM daily_attendance WHERE id IN ('a1-0','a1-40','a1-89') OR employee_id='emp2'")
        old,new,alerts=self.match();self.assertEqual(new,88);self.assertEqual([a[6] for a in alerts],[3,90]);self.assertEqual( alerts[0][7:],(START.isoformat(),TARGET))
    def test_removed_and_rejoined_separate_periods(self):
        self.db.execute("DELETE FROM daily_attendance WHERE id IN ('a1-2','a1-7')")
        remove(self.db,'2026-01-15');rejoin(self.db,'2026-03-01')
        _,_,alerts=self.match();self.assertEqual(len( alerts),2);self.assertEqual([a[6] for a in alerts],[2,35]);self.assertEqual(alerts[1][7],'2026-03-01')
    def test_complete_closed_period_not_needed_but_new_gap_reported(self):
        remove(self.db,'2026-01-15');rejoin(self.db,'2026-03-01')
        _,new,alerts=self.match();self.assertEqual(new,1);self.assertEqual(len(alerts),1);self.assertEqual(alerts[0][4],'2026-03-01')
    def test_cutoff_and_future_membership(self):
        self.db.execute("INSERT INTO employees(id,employee_code,rank,full_name,shift_id,joined_date,created_at,updated_at) VALUES('future','999','جندي','اسم رباعي فرد جديد','sh1','2027-01-01','t','t')")
        self.db.execute("DELETE FROM daily_attendance WHERE id='a1-89'")
        self.assertEqual(self.match('2026-01-05'),(5,0,[]));self.assertEqual(len(self.match()[2]),1)
    def test_fills_gap_and_next_read_does_not_use_stale_cache(self):
        self.db.execute("DELETE FROM daily_attendance WHERE id='a1-0'");self.assertEqual(len(self.match()[2]),1)
        self.db.execute("INSERT INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,approved_at) VALUES('new','emp1',?,'status-present','manual','t')",(START.isoformat(),));self.assertEqual(self.match()[1:],(0,[]))
    def test_covering_index_available(self):
        plan=' '.join(r[3] for r in self.db.execute('EXPLAIN QUERY PLAN '+NEW,(TARGET,)))
        self.assertIn('COVERING INDEX idx_daily_emp_date',plan)
if __name__=='__main__':unittest.main()
