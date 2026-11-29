"""Host SQLite and source checks, not on-device Compose rendering."""
import re, sqlite3, unittest
from pathlib import Path
from contextlib import closing
P = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app'
class Phase4(unittest.TestCase):
    def test_audit_search_extended_fields(self):
        src=(P/'data/local/AuditLogQueries.kt').read_text()
        sql=re.search(r'"""\s*(SELECT \* FROM audit_logs.*?)"""',src,re.S).group(1)
        self.assertIn('arrayOf(like, like, like, like, like, like, like, q, limit.toString())',src)
        with closing(sqlite3.connect(':memory:')) as db, db:
            db.execute('CREATE TABLE audit_logs(id INTEGER PRIMARY KEY,action_name TEXT,actor_name TEXT,target_display TEXT,after_details TEXT,transaction_id TEXT,before_details TEXT,created_at TEXT)')
            db.executemany('INSERT INTO audit_logs VALUES(?,?,?,?,?,?,?,?)',[(12,'action','actor','target','after','tx','old-value','2026-11-27'),(13,'other','other','other','new','tx2','different','2026-11-28')])
            def search(q,limit=300): return [row[0] for row in db.execute(sql, ['%'+q+'%']*7+[q,limit])]
            for q in ('old-value','2026-11-27','12','action','actor','target','after'): self.assertEqual(search(q),[12],q)
            self.assertEqual(search('tx'),[13,12]); self.assertEqual(search('tx',1),[13]);self.assertEqual(search("' OR 1=1 --"),[])
    def test_audit_refresh_and_stale_visibility(self):
        s=(P/'ui/AuditLogActivity.kt').read_text()
        for token in ('TamamRosterTable(if (loading) emptyList() else logs','model.search(state.searchQuery, ownerNow())?.let(::loadTable)','logs.size >= 300','!loading && !deleting && state.deletion == null','model.beginDeletion(request, ownerNow(), password.isNotEmpty())'): self.assertIn(token,s)
    def test_report_search_discloses_hidden_selection(self):
        s=(P/'ui/ReportsActivity.kt').read_text()
        for token in ('itemsIndexed(visibleEmployees','model::toggleVisible','model.toggleAll()','خارج نتائج البحث: $hiddenSelected (يشملهم التقرير)','launchPdfExport(snapshot)'): self.assertIn(token,s)
    def test_profile_dates_retry_and_secure(self):
        s=(P/'ui/EmployeeProfileDialog.kt').read_text()
        for token in ('today.minusDays(6)','today.withDayOfMonth(1)','model.retryPeriod()?.let(::refreshPeriodReport)','FLAG_SECURE','profile.currentStreak?.let','if (periodLoading) item'): self.assertIn(token,s)
        for file,labels in [('EmployeeProfileDialog.kt',['الشهر الحالي حتى اليوم','آخر 7 أيام','إعادة تحميل تقرير الفترة']),('ReportsActivity.kt',['مسح البحث'])]:
            s=(P/'ui'/file).read_text()
            for label in labels: self.assertIn('heightIn(min = TamamDesignTokens.actionMinHeight)',s.split('Text("'+label+'")',1)[0].rsplit('Button(',1)[1])
if __name__=='__main__': unittest.main()
