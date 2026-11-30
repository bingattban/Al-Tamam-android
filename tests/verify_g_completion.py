"""G: actual SQLite workload/concurrency checks and source contract checks."""
import sqlite3, tempfile, time, unittest
from pathlib import Path
from verify_section_b import create_schema, insert_seed, install_rules, ROOT
from verify_f_close import apply_v5
from verify_section_g import install_v6
P = ROOT/'app/src/main/java/com/altamam/app'

def setup(db):
    db.execute('PRAGMA foreign_keys=ON'); create_schema(db); insert_seed(db); install_rules(db); apply_v5(db); install_v6(db); db.commit()

class GCompletion(unittest.TestCase):
    def test_two_connection_stale_writer_rolls_back(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)/'demo.db'
            a = sqlite3.connect(path); setup(a)
            b = sqlite3.connect(path); b.execute('PRAGMA foreign_keys=ON')
            try:
                with a: a.execute("INSERT INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,approved_at) VALUES('d','emp1','2026-03-04','status-present','manual','t')")
                old = b.execute("SELECT version FROM daily_attendance WHERE id='d'").fetchone()[0]
                with a: a.execute("UPDATE daily_attendance SET status_id='custom',version=version+1 WHERE id='d' AND version=?",(old,))
                with self.assertRaises(RuntimeError):
                    with b:
                        b.execute("INSERT INTO audit_logs(action_name,actor_name,target_display,created_at,transaction_id) VALUES('change','DEMO','d','t','stale')")
                        if b.execute("UPDATE daily_attendance SET status_id='status-present',version=version+1 WHERE id='d' AND version=?",(old,)).rowcount != 1: raise RuntimeError('stale')
                self.assertEqual(a.execute("SELECT status_id,version FROM daily_attendance WHERE id='d'").fetchone(),('custom',old+1))
                self.assertEqual(a.execute("SELECT count(*) FROM audit_logs WHERE transaction_id='stale'").fetchone()[0],0)
            finally: b.close(); a.close()
    def test_month_range_batch_equivalence_and_workload(self):
        source=(P/'data/local/AttendanceReadQueries.kt').read_text()
        query=source.split('internal fun loadMonthlyAttendance(',1)[1].split('db.rawQuery("""',1)[1].split('"""',1)[0]
        marker = '${if (employeeIdFilter != null) "AND d.employee_id = ?" else ""}'
        self.assertIn(marker, query)
        filtered_query = query.replace(marker, "AND d.employee_id = ?")
        query = query.replace(marker, "")
        for n in (100,500,1000):
            db=sqlite3.connect(':memory:'); setup(db)
            try:
                ids=['emp1','emp2']+[f'DEMO-{i}' for i in range(2,n)]
                with db:
                    db.executemany("INSERT INTO employees(id,employee_code,rank,full_name,shift_id,joined_date,created_at,updated_at) VALUES(?,?,'جندي','DEMO اسم رباعي فرد','sh1','2026-01-05','t','t')",[(e,f'DEMO-{i}') for i,e in enumerate(ids[2:])])
                    db.executemany("INSERT INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,approved_at) VALUES(?,?,?,'status-present','manual','t')",[(f'{e}-{d}',e,f'2026-03-{d:02}') for e in ids for d in range(1,32)])
                start=time.perf_counter(); rows=db.execute(query,('2026-03-01','2026-03-31')).fetchall(); batch_ms=(time.perf_counter()-start)*1000
                start=time.perf_counter(); old=[row for e in ids for row in db.execute("SELECT d.*,g.scope_type AS grant_scope_type FROM daily_attendance d LEFT JOIN leave_permission_grants g ON g.id=d.grant_id WHERE d.employee_id=? AND d.attendance_date>=? AND d.attendance_date<=? ORDER BY d.attendance_date",(e,'2026-03-01','2026-03-31'))]; old_ms=(time.perf_counter()-start)*1000
                self.assertEqual(len(rows),n*31); self.assertEqual(set(rows),set(old))
                filtered = db.execute(filtered_query, ("2026-03-01", "2026-03-31", ids[-1])).fetchall()
                self.assertEqual(filtered, old[-31:])
                print(f'G workload {n} employees, {len(rows)} rows: batch {batch_ms:.1f} ms, individual {old_ms:.1f} ms (host SQLite only)')
            finally: db.close()
    def test_report_transaction_and_pdf_pagination(self):
        r=(P/'data/AlTamamRepository.kt').read_text().split('override fun generateReports(',1)[1].split('override fun getSmartNotifications',1)[0]
        self.assertIn('db.beginTransaction()',r); self.assertIn('verifyTransactionActor(db, actor)',r); self.assertIn('finally { db.endTransaction() }',r)
        pdf=(P/'util/PdfReportExporter.kt').read_text()
        self.assertIn('PdfEmployeePagination.place',pdf); self.assertIn('canvas.clipRect',pdf); self.assertIn('finally',pdf); self.assertIn('document.close()',pdf)
    def test_login_revalidates_inside_transaction(self):
        r=(P/'data/AlTamamRepository.kt').read_text().split('override fun login(',1)[1].split('override fun saveAuthorizedSettings',1)[0]
        self.assertLess(r.index('beginAuditedTransaction(writableDb)'),r.index('currentHash != passwordHash'))
        self.assertLess(r.index('currentHash != passwordHash'),r.index('insertAuditLog('))

    def test_async_callbacks_and_private_exports(self):
        base=(P/'ui/BaseAuthActivity.kt').read_text()
        self.assertIn('private val worker = LifecycleTaskQueue()',base)
        queue=(P/'util/LifecycleTaskQueue.kt').read_text()
        self.assertIn('ThreadPoolExecutor(',queue)
        self.assertIn('worker.execute(entry)',queue)
        self.assertIn('current.sessionOwnerId == expected.sessionOwnerId && current.authVersion == expected.authVersion',base)
        self.assertIn('FLAG_SECURE',base)
        for name in ('ReportsActivity','AuditLogActivity','PersonnelActivity','CorrectionActivity','UsersActivity'):
            self.assertIn('runAuthorizedTask', (P/f'ui/{name}.kt').read_text())
        pdf=(P/'ui/ReportsActivity.kt').read_text()
        self.assertIn('snapshot.userId',pdf); self.assertIn('snapshot.authVersion',pdf)
        self.assertIn('GuardedFileTransfer.staged(cacheDir',pdf)
        transfer=(P/'util/GuardedFileTransfer.kt').read_text()
        self.assertIn('finally {',transfer); self.assertIn('file.delete()',transfer)
        self.assertIn('pdfFile.delete()',pdf)
        excel=(P/'ui/ExcelImportActivity.kt').read_text()
        vm=(P/'ui/state/ExcelImportViewModel.kt').read_text()
        self.assertIn('owner = user.sessionOwnerId to user.authVersion',vm)
        self.assertIn('it.previewOwnerKey == request.owner.first && it.previewAuthVersion == request.owner.second',vm)
        self.assertIn('owner != request.owner || confirmation !== request',vm)
        self.assertIn('current.sessionOwnerId == owner.first && current.authVersion == owner.second',excel)
    def test_bundled_fonts_support_shaping_and_permit_embedding(self):
        import struct
        fonts=list((P.parents[3]/'res/font').glob('*.ttf'))
        self.assertEqual(len(fonts),7)
        for font in fonts:
            data=font.read_bytes()
            count=struct.unpack_from('>H',data,4)[0]
            tables={}
            for i in range(count):
                tag,checksum,offset,length=struct.unpack_from('>4sIII',data,12+i*16)
                tables[tag]=(offset,length)
            self.assertTrue({b'cmap',b'GSUB',b'GPOS',b'OS/2'}<=tables.keys(),font.name)
            self.assertEqual(struct.unpack_from('>H',data,tables[b'OS/2'][0]+8)[0],0,font.name)
