"""Host SQLite regressions for production batch history and bounded attendance reads."""
import sqlite3, unittest
from contextlib import closing
from benchmark_sqlite_baseline import fixture, Q, MONTH_START, MONTH_END, P
from benchmark_monthly_page import replay, HISTORY, PERIODS, PAGE, bound

class MonthlyPageTests(unittest.TestCase):
    def test_all_pages_match_full_read(self):
        with closing(sqlite3.connect(':memory:')) as db, db:
            fixture(db, 101)
            ids=[]
            for p, expected_count in enumerate((50,50,1)):
                old,full,expected=replay(db,False,p)
                new,rows,actual=replay(db,True,p)
                self.assertEqual(expected,actual)
                self.assertEqual(rows,expected_count*31)
                self.assertLess(new,old)
                ids.extend(actual['ids'])
            self.assertEqual(len(set(ids)),101)
    def test_history_same_day_tie_and_historical_code(self):
        with closing(sqlite3.connect(':memory:')) as db, db:
            fixture(db, 5)
            for i, code in enumerate(('90','80','70')):
                db.execute("INSERT INTO employee_code_registry VALUES(?,'emp1','t')",(code,))
                db.execute("INSERT INTO employee_history(id,employee_id,effective_date,employee_code,full_name,rank,shift_id,shift_name_snapshot,changed_by_name,created_at) SELECT ?,id,'2026-03-15',?,full_name,rank,'sh2','test','test',? FROM employees WHERE id='emp1'",(f'new{i}',code,'z' if i else 'a'))
            old=db.execute(Q['snapshot'],('emp1',MONTH_END)).fetchone()
            batch=db.execute(bound(HISTORY,['emp1']),('emp1',MONTH_END,MONTH_START,MONTH_START)).fetchall()
            self.assertEqual(tuple(batch[-1])[2:],tuple(old))
            self.assertEqual(batch[-1]['employee_code'],'70')
            self.assertEqual(replay(db,False)[2],replay(db,True)[2])
    def test_membership_gap_and_bounded_ids(self):
        from verify_j07_membership import remove,rejoin
        with closing(sqlite3.connect(':memory:')) as db, db:
            fixture(db,3);remove(db,'2026-03-10');rejoin(db,'2026-03-20')
            rows=db.execute(bound(PERIODS,['emp1']),('emp1',MONTH_END,MONTH_START)).fetchall()
            self.assertEqual([tuple(r)[1:] for r in rows],[('2026-01-05','2026-03-10'),('2026-03-20',None)])
            selected=db.execute(bound(PAGE,['emp1']),('emp1',MONTH_START,MONTH_END)).fetchall()
            self.assertEqual({r['employee_id'] for r in selected},{'emp1'})
            self.assertEqual(replay(db,False)[2],replay(db,True)[2])
    def test_bounded_history_preserves_daily_snapshots_and_ties(self):
        from datetime import date, timedelta
        with closing(sqlite3.connect(':memory:')) as db, db:
            fixture(db, 100)
            for i in range(1, 101):
                for j in range(24):
                    day = (date(2026, 1, 5) + timedelta(days=j*2)).isoformat()
                    db.execute("INSERT INTO employee_history(id,employee_id,effective_date,employee_code,full_name,rank,shift_id,shift_name_snapshot,changed_by_name,created_at) SELECT ?,id,?,employee_code,full_name,rank,shift_id,?, 'test',? FROM employees WHERE id=?", (f'old-{i}-{j}',day,f'old {j}', 'z',f'emp{i}'))
                for j,day in enumerate(('2026-03-01','2026-03-01','2026-03-15','2026-04-01')):
                    db.execute("INSERT INTO employee_history(id,employee_id,effective_date,employee_code,full_name,rank,shift_id,shift_name_snapshot,changed_by_name,created_at) SELECT ?,id,?,employee_code,full_name,rank,shift_id,?, 'test',? FROM employees WHERE id=?", (f'new-{i}-{j}',day,f'new {j}', 'z',f'emp{i}'))
            ids=[f'emp{i}' for i in range(1,101)]
            marks=','.join('?' for _ in ids)
            full=list(db.execute(f'SELECT employee_id,effective_date,employee_code,full_name,rank,shift_id,shift_name_snapshot FROM employee_history WHERE employee_id IN ({marks}) AND effective_date<=? ORDER BY employee_id,effective_date,created_at,rowid',(*ids,MONTH_END)))
            limited=list(db.execute(bound(HISTORY,ids),(*ids,MONTH_END,MONTH_START,MONTH_START)))
            self.assertLess(len(limited),len(full))
            self.assertEqual(len(limited),300)
            def snapshots(rows):
                grouped={}
                for row in rows: grouped.setdefault(row[0],[]).append(tuple(row)[1:])
                return {(i,day):next((r for r in reversed(grouped.get(i,[])) if r[0]<=day),None) for i in ids for day in (f'2026-03-{d:02}' for d in range(1,32))}
            self.assertEqual(snapshots(full),snapshots(limited))
            self.assertEqual(snapshots(limited)['emp1','2026-03-01'][-1],'new 1')
            print(f'Historical projection fixture: {len(full)} -> {len(limited)} returned history rows; 3100 equivalent daily snapshots')
    def test_future_month_uses_today_as_earliest_snapshot(self):
        with closing(sqlite3.connect(':memory:')) as db, db:
            fixture(db, 2)
            for j,day in enumerate(('2026-02-01','2026-03-01','2026-04-01')):
                db.execute("INSERT INTO employee_history(id,employee_id,effective_date,employee_code,full_name,rank,shift_id,shift_name_snapshot,changed_by_name,created_at) SELECT ?,id,?,employee_code,full_name,rank,shift_id,?, 'test','z' FROM employees WHERE id='emp1'",(f'future{j}',day,f'label{j}'))
            rows=list(db.execute(bound(HISTORY,['emp1']),('emp1','2026-04-30','2026-02-15','2026-02-15')))
            self.assertEqual([r['effective_date'] for r in rows],['2026-02-01','2026-03-01','2026-04-01'])
            expected=db.execute(Q['snapshot'],('emp1','2026-02-15')).fetchone()
            self.assertEqual(tuple(rows[0])[2:],tuple(expected))
            source=(P/'AlTamamRepository.kt').read_text()
            self.assertIn('historyStart = minOf(startDate, snapshotDate)',source)
    def test_no_anchor_does_not_invent_history(self):
        with closing(sqlite3.connect(':memory:')) as db, db:
            fixture(db, 2)
            rows=list(db.execute(bound(HISTORY,['emp1','missing']),('emp1','missing','2026-03-31','2025-12-01','2025-12-01')))
            self.assertTrue(rows)
            self.assertTrue(all(r['employee_id']=='emp1' and r['effective_date']>'2025-12-01' for r in rows))
            self.assertEqual(list(db.execute(bound(HISTORY,['missing']),('missing','2026-03-31','2026-03-01','2026-03-01'))),[])
    def test_production_wiring(self):
        r=(P/'AlTamamRepository.kt').read_text().split('private fun readMonthlyRoster(',1)[1].split('override fun previewDailyApprovalConflicts(',1)[0]
        self.assertLess(r.index('history.snapshot(emp, identityDate'),r.index('candidates.sortedWith'))
        self.assertLess(r.index('ordered.drop(page * pageSize).take(pageSize)'),r.index('loadMonthlyAttendancePage(db'))
        self.assertIn('verifyTransactionActor(db, actor)',r)
        self.assertIn('if (requestedPage == null) loadMonthlyAttendance',r)
        q=(P/'local/AttendanceReadQueries.kt').read_text().split('internal fun loadMonthlyAttendancePage(',1)[1]
        self.assertIn('if (employeeIds.isEmpty()) return emptyMap()',q)
        self.assertIn('require(employeeIds.size <= 50)',q)
        ui=(P.parent/'ui/MonthlyRosterFragment.kt').read_text()
        self.assertIn('getMonthlyRoster(snapshot.month, snapshot.shiftId, snapshot.searchQuery)',ui)
        self.assertIn('getMonthlyRosterPage(month, shift, query, page, size)',ui)

class MonthlyStatusBatchTests(unittest.TestCase):
    def test_exact_status_batch_matches_point_queries_and_ties(self):
        from benchmark_sqlite_baseline import sql
        from datetime import date, timedelta
        query=sql('local/RepositoryReadQueries.kt','internal fun loadHistoricalStatusPairs(')
        with closing(sqlite3.connect(':memory:')) as db, db:
            fixture(db, 50)
            for i, created in enumerate(('a','z','z')):
                db.execute("INSERT INTO status_definition_history(id,status_id,effective_date,name,symbol,color_hex,text_color_hex,created_at) VALUES(?,'custom','2026-03-15',?,'x','#111111','#FFFFFF',?)",(f'new{i}',f'custom{i}',created))
            pairs=[(s,(date(2025,12,30)+timedelta(days=d)).isoformat()) for s in ('custom','status-present','status-pending','missing') for d in range(120)]
            expected={}
            for k in pairs:
                row=db.execute(Q['status'],k).fetchone()
                if row is not None: expected[k]=tuple(row)
            actual={}
            for i in range(0,len(pairs),400):
                chunk=pairs[i:i+400]
                stmt=query.replace('$placeholders',','.join(['(?,?)']*len(chunk)))
                actual.update({tuple(r)[:2]:tuple(r)[2:] for r in db.execute(stmt,[v for k in chunk for v in k])})
            self.assertEqual(actual,expected)
            self.assertEqual(actual['custom','2026-03-15'][0],'custom2')
            self.assertNotIn(('custom','2025-12-30'),actual)
    def test_status_batch_wired_after_page_selection(self):
        r=(P/'AlTamamRepository.kt').read_text().split('private fun readMonthlyRoster(',1)[1].split('// 6. DAILY ATTENDANCE',1)[0]
        self.assertLess(r.index('loadMonthlyAttendancePage(db'),r.index('loadHistoricalStatusPairs(db'))
        self.assertIn('statusByDate[rec.statusId to rec.attendanceDate] ?: current',r)
        self.assertNotIn('historicalStatusFor(db',r)
        self.assertIn('verifyTransactionActor(db, actor)',r)

if __name__=='__main__':unittest.main()
