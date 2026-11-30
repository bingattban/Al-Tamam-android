"""Execute old and new production SQL with actual SQLite V7 constraints."""
import sqlite3, unittest
from benchmark_sqlite_baseline import fixture
from benchmark_analytics_batch import replay

class AnalyticsBatchTests(unittest.TestCase):
    def setUp(self):
        self.db=sqlite3.connect(':memory:'); self.addCleanup(self.db.close); fixture(self.db,5)
    def compare(self, **kwargs):
        old,expected=replay(self.db,False,**kwargs)
        new,actual=replay(self.db,True,**kwargs)
        self.assertEqual(expected,actual);self.assertEqual(new,4)
        self.assertEqual(replay(self.db,True,pushdown=False,**kwargs)[1],actual)
        return actual
    def test_full_and_filtered(self):
        for args in ({},{'employee':'emp1'},{'shift':'sh1'},{'shift':'sh2','employee':'emp2'},{'shift':''},{'employee':'missing'}):
            with self.subTest(args=args):self.compare(**args)
    def test_filtered_reads_return_only_selected_employee(self):
        from benchmark_analytics_batch import SHIFT_TEMPLATE, RECORD_TEMPLATE, PERIOD_TEMPLATE
        for template, token, clause, args in (
            (SHIFT_TEMPLATE, '$employeeClause', 'AND h.employee_id = ?', ('2026-03-31','2026-03-31','2026-03-01')),
            (RECORD_TEMPLATE, '$recordEmployeeClause', 'AND d.employee_id = ?', ('2026-03-01','2026-03-31')),
            (PERIOD_TEMPLATE, '$membershipEmployeeClause', 'AND employee_id = ?', ('2026-03-31','2026-03-01')),
        ):
            with self.subTest(token=token):
                all_rows = self.db.execute(template.replace(token,''),args).fetchall()
                selected = self.db.execute(template.replace(token,clause),args+('emp1',)).fetchall()
                self.assertGreater(len(all_rows),len(selected))
                self.assertEqual(sorted(tuple(r) for r in selected),sorted(tuple(r) for r in all_rows if r[0]=='emp1'))
                self.assertEqual(self.db.execute(template.replace(token,clause),args+("emp1' OR 1=1 --",)).fetchall(),[])
    def test_historical_shift_and_same_day_status_ties(self):
        for i,shift in enumerate(('sh2','sh1','sh2')):
            self.db.execute("INSERT INTO employee_history(id,employee_id,effective_date,employee_code,full_name,rank,shift_id,shift_name_snapshot,changed_by_name,created_at) SELECT ?,id,'2026-03-15',employee_code,full_name,rank,?,'test','test',? FROM employees WHERE id='emp1'",(f'x{i}',shift,'z' if i else 'a'))
        for i in range(3):
            self.db.execute("INSERT INTO status_definition_history(id,status_id,effective_date,name,symbol,color_hex,text_color_hex,created_at) VALUES(?,'custom','2026-03-15',?,'x','#111111','#FFFFFF',?)",(f'c{i}',f'custom{i}','z' if i else 'a'))
        records,_=self.compare()
        self.assertEqual({r[3] for r in records if r[0]=='emp1' and r[1]>='2026-03-15'},{'sh2'})
        self.assertEqual({r[4][0] for r in records if r[2]=='custom' and r[1]>='2026-03-15'},{'custom2'})
    def test_missing_records_and_no_history(self):
        self.db.execute("INSERT INTO employees(id,employee_code,rank,full_name,shift_id,joined_date,created_at,updated_at) VALUES('new','9999','جندي','اسم رباعي فرد جديد','sh1','2026-03-28','t','t')")
        records,missing=self.compare(employee='new')
        self.assertEqual(records,[]);self.assertEqual(len(missing),4);self.assertTrue(all(r[2] is None for r in missing))
        self.assertEqual(self.compare(employee='new',shift='sh1')[1],[])
    def test_historical_membership_gap(self):
        from verify_j07_membership import remove,rejoin
        remove(self.db,'2026-03-10');rejoin(self.db,'2026-03-20')
        records,missing=self.compare(employee='emp1')
        self.assertFalse(any('2026-03-10'<r[1]<'2026-03-20' for r in records+missing))

if __name__=='__main__':unittest.main()
