"""Compare exact production SQL to previous single-person/date queries on V7 fixtures."""
import sqlite3,unittest
from contextlib import closing
from benchmark_sqlite_baseline import fixture,TARGET
from benchmark_daily_approval_batch import replay
from verify_j07_membership import grant,remove,rejoin

class DailyApprovalBatchTests(unittest.TestCase):
    def setUp(self):
        self.db=sqlite3.connect(':memory:');self.addCleanup(self.db.close);fixture(self.db,5)
    def compare(self,ids,start,end,today=TARGET):
        _,expected=replay(self.db,ids,start,end,today,False);_,actual=replay(self.db,ids,start,end,today,True)
        self.assertEqual(expected,actual);return actual
    def test_empty_duplicate_unknown_ids(self):
        self.assertEqual(self.compare([],TARGET,TARGET),({},set(),{},{}))
        self.assertEqual(set(self.compare(['emp3','emp3','unknown'],TARGET,TARGET)[0]),{'emp3'})
    def test_membership_start_and_history(self):
        self.assertEqual(self.compare(['emp1','emp2'],'2026-01-04','2026-01-06')[1],set())
        self.assertEqual(self.compare(['emp1','emp2'],'2026-01-05','2026-01-06')[2],{'emp1':'2026-01-05','emp2':'2026-01-05'})
    def test_inclusive_grant_range(self):
        grant(self.db,'g','2026-04-06','2026-04-09')
        for start,end,want in [('2026-04-05','2026-04-05',{}),('2026-04-05','2026-04-06',{'emp1':'2026-04-06'}),('2026-04-09','2026-04-09',{'emp1':'2026-04-09'}),('2026-04-10','2026-04-12',{})]:
            self.assertEqual(self.compare(['emp1','emp2'],start,end)[3],want)
    def test_old_grant_stops_at_original_membership_end(self):
        grant(self.db,'g','2026-03-01','2026-04-09');remove(self.db,'2026-03-10');rejoin(self.db,'2026-03-20')
        self.assertEqual(self.compare(['emp1'],'2026-03-10','2026-03-10')[3],{'emp1':'2026-03-10'})
        self.assertEqual(self.compare(['emp1'],'2026-03-11','2026-04-09')[3],{})
        self.assertEqual(self.compare(['emp1'],'2026-03-19','2026-03-21')[1],set())
        self.assertEqual(self.compare(['emp1'],'2026-03-20','2026-03-21')[1],{'emp1'})
    def test_first_overlap_per_member(self):
        grant(self.db,'g1','2026-04-07','2026-04-08');grant(self.db,'g2','2026-04-10','2026-04-12');grant(self.db,'g3','2026-04-06','2026-04-09','emp2')
        self.assertEqual(self.compare(['emp1','emp2'],'2026-04-05','2026-04-12')[3],{'emp1':'2026-04-07','emp2':'2026-04-06'})
    def test_historical_read_skips_missing_days(self):
        self.db.execute("DELETE FROM daily_attendance WHERE employee_id='emp1' AND attendance_date='2026-04-01'")
        self.assertEqual(self.compare(['emp1'],'2026-04-01','2026-04-05')[2],{'emp1':'2026-04-02'})
        self.assertEqual(self.compare(['emp1'],TARGET,TARGET)[2],{})
    def test_permission_conflicts_are_not_excluded(self):
        self.db.execute("INSERT INTO leave_permission_grants(id,grant_type,scope_type,start_date,end_date,created_at) VALUES('perm','permission','individual','2026-04-06','2026-04-08','t')")
        self.db.execute("INSERT INTO leave_permission_members VALUES('perm','emp1')")
        self.db.execute("UPDATE leave_permission_grants SET is_frozen=1 WHERE id='perm'")
        self.assertEqual(self.compare(['emp1','emp2'],'2026-04-05','2026-04-08')[3],{'emp1':'2026-04-06'})
    def test_chunk_boundary_and_read_count(self):
        with closing(sqlite3.connect(':memory:')) as db, db:
            fixture(db,500);ids=[f'emp{i}' for i in range(1,501)]
            grant(db,'last','2026-04-07','2026-04-09','emp500')
            old,expected=replay(db,ids,TARGET,'2026-04-11',TARGET,False)
            new,actual=replay(db,ids,TARGET,'2026-04-11',TARGET,True)
            self.assertEqual(expected,actual);self.assertEqual(new,6);self.assertGreater(old,3000)
            self.assertEqual(actual[3],{'emp500':'2026-04-07'})
if __name__=='__main__':unittest.main()
