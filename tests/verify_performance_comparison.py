import sqlite3,unittest
from contextlib import closing
from benchmark_performance_comparison import compare,dataset,verify_pages
from benchmark_sqlite_baseline import fixture

class PerformanceComparisonTests(unittest.TestCase):
    def test_rejects_payload_mismatch(self):
        with self.assertRaisesRegex(AssertionError,'payload mismatch'):compare(lambda mode:(1,mode),1)
    def test_rejects_unstable_count(self):
        counts=iter([5,2,4])
        with self.assertRaisesRegex(AssertionError,'Unstable'):compare(lambda mode:(next(counts),'same'),1)
    def test_alternating_order(self):
        calls=[]
        def run(mode):
            calls.append(mode);return (2 if mode else 7),['same']
        result=compare(run,2)
        self.assertEqual(calls,[False,True,False,True,True,False]);self.assertEqual((result['old_sql_calls'],result['new_sql_calls']),(7,2));self.assertEqual(len(result['new_samples_ms']),2)
    def test_all_pages_and_partial_final_page(self):
        with closing(sqlite3.connect(':memory:')) as db:
            fixture(db,51);r=verify_pages(db,51)
            self.assertEqual(r['pages'],2);self.assertEqual(r['unique_employees'],51);self.assertEqual(r['page_rows'],51*31);self.assertEqual(r['repeated_full_replay_rows'],51*31*2)
    def test_small_dataset_all_paths(self):
        with closing(sqlite3.connect(':memory:')) as db:
            fixture(db,5);r=dataset(db,5,1)
            self.assertEqual(len(r['runs']),7);self.assertTrue(all(v['matched'] for v in r['runs'].values()));self.assertEqual(r['runs']['home']['new_sql_calls'],2);self.assertEqual(r['runs']['analytics']['new_sql_calls'],4);self.assertEqual(set(r['remaining_reads']),{'gaps','audit','audit_search'})
if __name__=='__main__':unittest.main()
