"""Run old and new SQL on V7 fixtures, comparing full employee and attendance projections."""
import sqlite3, unittest
from benchmark_sqlite_baseline import fixture,TARGET
from benchmark_home_batch import replay
from verify_j07_membership import remove,rejoin

class HomeBatchTests(unittest.TestCase):
    def setUp(self):
        self.db=sqlite3.connect(':memory:');self.addCleanup(self.db.close);fixture(self.db,5)
    def compare(self,day=TARGET):
        old,expected=replay(self.db,False,day);new,actual=replay(self.db,True,day)
        self.assertEqual(expected,actual);self.assertEqual(new,2)
        return {e[0]:(r,s) for e,r,s in actual}
    def test_full_and_historical_dates(self):
        for day in ('2026-01-04','2026-01-05','2026-02-03',TARGET):
            with self.subTest(day=day):self.compare(day)
    def test_missing_today_is_not_absence(self):
        self.db.execute("DELETE FROM daily_attendance WHERE employee_id='emp1' AND attendance_date=?",(TARGET,))
        self.assertEqual(self.compare()['emp1'],(None,None))
    def test_missing_previous_day_breaks_streak(self):
        self.db.execute("DELETE FROM daily_attendance WHERE employee_id='emp1' AND attendance_date=date(?,'-1 day')",(TARGET,))
        self.assertEqual(self.compare()['emp1'][1],TARGET)
    def test_return_to_same_status_is_not_continuous(self):
        self.db.execute("UPDATE daily_attendance SET status_id='status-present' WHERE employee_id='emp1' AND attendance_date>=date(?,'-4 day')",(TARGET,))
        self.db.execute("UPDATE daily_attendance SET status_id='custom' WHERE employee_id='emp1' AND attendance_date=date(?,'-2 day')",(TARGET,))
        self.assertEqual(self.compare()['emp1'][1],'2026-04-03')
    def test_removed_and_rejoined(self):
        remove(self.db,'2026-03-10');self.assertNotIn('emp1',self.compare())
        rejoin(self.db,TARGET)
        self.assertNotIn('emp1',self.compare('2026-03-20'))
        self.db.execute("INSERT INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,approved_at) VALUES('new','emp1',?,'status-present','manual','t')",(TARGET,))
        self.assertEqual(self.compare()['emp1'][1],TARGET)
    def test_long_streak_respects_membership_start(self):
        self.db.execute("UPDATE daily_attendance SET status_id='status-present' WHERE employee_id='emp1'")
        self.assertEqual(self.compare()['emp1'][1],'2026-01-05')

if __name__=='__main__':unittest.main()
