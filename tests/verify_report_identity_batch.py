import sqlite3,unittest
from contextlib import closing
from benchmark_sqlite_baseline import fixture,MONTH_START,MONTH_END
from benchmark_report_identity import replay
from verify_j07_membership import remove,rejoin

class ReportIdentityBatch(unittest.TestCase):
    def test_chunked_identity_reads(self):
        with closing(sqlite3.connect(':memory:')) as db, db:
            fixture(db,500);ids=[f'emp{i}' for i in range(1,501)]+['unknown']
            old,expected=replay(db,ids,MONTH_START,MONTH_END,False);new,actual=replay(db,ids,MONTH_START,MONTH_END,True)
            self.assertEqual(expected,actual);self.assertEqual(new,6);self.assertLess(new,old)
    def test_membership_gap_and_same_day_versions(self):
        with closing(sqlite3.connect(':memory:')) as db, db:
            fixture(db,3);remove(db,'2026-03-10');rejoin(db,'2026-03-20')
            for i,code in enumerate(('90','80','70')):
                db.execute("INSERT INTO employee_code_registry VALUES(?,'emp1','t')",(code,))
                db.execute("INSERT INTO employee_history(id,employee_id,effective_date,employee_code,full_name,rank,shift_id,shift_name_snapshot,changed_by_name,created_at) SELECT ?,id,'2026-03-25',?,full_name,rank,'sh2','test','test',? FROM employees WHERE id='emp1'",(f'new{i}',code,'z' if i else 'a'))
            ids=['emp2','emp1','missing'];old,expected=replay(db,ids,MONTH_START,MONTH_END,False);new,actual=replay(db,ids,MONTH_START,MONTH_END,True)
            self.assertEqual(expected,actual);self.assertEqual(actual[1][1][0],'70')
            self.assertEqual([(x[0],x[1]) for x in actual[1][2]],[('2026-03-01','2026-03-10'),('2026-03-20','2026-03-24'),('2026-03-25','2026-03-31')])
    def test_outside_membership_report(self):
        with closing(sqlite3.connect(':memory:')) as db, db:
            fixture(db,2);remove(db,'2026-02-10')
            self.assertEqual(replay(db,['emp1'],MONTH_START,MONTH_END,False)[1],replay(db,['emp1'],MONTH_START,MONTH_END,True)[1])
            self.assertEqual(replay(db,['emp1'],MONTH_START,MONTH_END,True)[1][0][2],[])
    def test_attendance_batch_matches_point_reads(self):
        from benchmark_sqlite_baseline import sql
        query=sql('local/ReportingReadQueries.kt','internal fun buildEmployeeReports(')
        with closing(sqlite3.connect(':memory:')) as db, db:
            fixture(db,500); remove(db,'2026-03-10'); rejoin(db,'2026-03-20')
            ids=[f'emp{i}' for i in range(1,501)]
            old=query.replace('IN ($placeholders)', '= ?').replace('d.employee_id ASC, ', '')
            expected={i:[tuple(r) for r in db.execute(old,(i,MONTH_START,MONTH_END))] for i in ids}
            actual={i:[] for i in ids}
            calls=0
            for pos in range(0,len(ids),100):
                chunk=ids[pos:pos+100]
                stmt=query.replace('$placeholders',','.join('?' for _ in chunk))
                for r in db.execute(stmt,(*chunk,MONTH_START,MONTH_END)):
                    actual[r['employee_id']].append(tuple(r))
                calls+=1
            self.assertEqual(expected,actual)
            self.assertEqual(calls,5)
            self.assertFalse(any('2026-03-15'==r['attendance_date'] for r in db.execute(query.replace('$placeholders','?'),('emp1',MONTH_START,MONTH_END))))
            self.assertEqual(list(db.execute(query.replace('$placeholders','?'),('unknown OR 1=1',MONTH_START,MONTH_END))),[])
    def test_report_batch_wiring(self):
        from benchmark_sqlite_baseline import P
        source=(P/'local/ReportingReadQueries.kt').read_text().split('internal fun buildEmployeeReports(',1)[1].split('internal fun buildAttendanceAnalytics(',1)[0]
        self.assertIn('chunked(batchSize)',source)
        self.assertIn('5000 / totalCalendarDays.coerceAtLeast(1)',source)
        self.assertIn('recordsByEmployee[empId].orEmpty()',source)
        self.assertIn('loadHistoricalStatusPairs(db, statusMap, missingPairs)',source)
        self.assertNotIn('historicalStatusFor(db',source)
