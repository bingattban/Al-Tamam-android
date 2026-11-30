import re, sqlite3, unittest, tempfile
from pathlib import Path
from verify_section_b import create_schema, insert_seed, install_rules, ROOT
from verify_f_close import apply_v5
P=ROOT/'app/src/main/java/com/altamam/app'
R=(P/'data/AlTamamRepository.kt').read_text()
V=(P/'data/local/ConsistencyV6.kt').read_text()
def install_v6(db):
    query=V.split('db.rawQuery("""',1)[1].split('"""',1)[0]
    if db.execute(query).fetchone(): raise sqlite3.IntegrityError('legacy overlap')
    for sql in re.findall(r'"""(.*?)"""',V.split('val statements = listOf(',1)[1].split('statements.forEach',1)[0],re.S): db.execute(sql)
class G(unittest.TestCase):
    def setUp(self):
        self.db=sqlite3.connect(':memory:'); self.db.execute('PRAGMA foreign_keys=ON'); create_schema(self.db); insert_seed(self.db); install_rules(self.db); apply_v5(self.db); install_v6(self.db); self.db.commit()
    def tearDown(self): self.db.close()
    def grant(self,id,start,end,scope='individual',kind='leave'):
        self.db.execute('INSERT INTO leave_permission_grants(id,grant_type,scope_type,start_date,end_date,created_at) VALUES(?,?,?,?,?,?)',(id,kind,scope,start,end,'t'))
    def member(self,g,e): self.db.execute('INSERT INTO leave_permission_members VALUES(?,?)',(g,e))
    def test_overlap_inclusive_and_atomic(self):
        with self.db: self.grant('g1','2026-03-01','2026-03-04'); self.member('g1','emp1')
        with self.assertRaises(sqlite3.IntegrityError):
            with self.db:
                self.grant('g2','2026-03-04','2026-03-06',kind='permission'); self.member('g2','emp2'); self.member('g2','emp1')
        self.assertEqual(self.db.execute("SELECT count(*) FROM leave_permission_grants WHERE id='g2'").fetchone()[0],0)
        with self.db: self.grant('g3','2026-03-05','2026-03-06'); self.member('g3','emp1')
        with self.assertRaises(sqlite3.IntegrityError): self.db.execute("UPDATE leave_permission_grants SET start_date='2026-03-04' WHERE id='g3'")
    def test_conflict_on_member_update(self):
        self.grant('g1','2026-03-01','2026-03-04'); self.member('g1','emp1'); self.grant('g2','2026-03-02','2026-03-03'); self.member('g2','emp2')
        with self.assertRaises(sqlite3.IntegrityError): self.db.execute("UPDATE leave_permission_members SET employee_id='emp1' WHERE grant_id='g2'")
    def test_legacy_conflict_rejected(self):
        self.db.execute('DROP TRIGGER trg_v6_member_overlap_insert'); self.grant('g1','2026-03-01','2026-03-04'); self.member('g1','emp1'); self.grant('g2','2026-03-02','2026-03-03'); self.member('g2','emp1')
        with self.assertRaises(sqlite3.IntegrityError): install_v6(self.db)
    def test_stale_daily_revision_and_audit_rollback(self):
        self.db.execute("INSERT INTO daily_attendance(id,employee_id,attendance_date,status_id,source_type,approved_at) VALUES('d','emp1','2026-03-04','status-present','manual','t')"); self.db.commit()
        with self.db: self.db.execute("UPDATE daily_attendance SET version=2 WHERE id='d' AND version=1")
        with self.assertRaises(RuntimeError):
            with self.db:
                self.db.execute("INSERT INTO audit_logs(action_name,actor_name,target_display,created_at,transaction_id) VALUES('change','demo','d','t','tx')")
                if self.db.execute("UPDATE daily_attendance SET version=2 WHERE id='d' AND version=1").rowcount!=1: raise RuntimeError('stale')
        self.assertEqual(self.db.execute("SELECT version FROM daily_attendance WHERE id='d'").fetchone()[0],2)
        self.assertEqual(self.db.execute("SELECT count(*) FROM audit_logs WHERE transaction_id='tx'").fetchone()[0],0)
    def test_repository_rechecks_preview_and_audits_before_commit(self):
        body=R.split('override fun approveDailyStatus(',1)[1].split('override fun getEmployeeAttendanceInRange(',1)[0]
        self.assertLess(body.index('verifyTransactionActor'),body.index('dailyApprovalSignature'))
        self.assertLess(body.index('dailyApprovalSignature'),body.index('upsertDailyAttendanceRow'))
        self.assertLess(body.index('تغيير سجل التمام'),body.index('db.setTransactionSuccessful()'))
        self.assertIn('id = ? AND version = ?', (P/'data/local/AttendanceWriteQueries.kt').read_text().split('internal fun upsertDailyAttendanceRow(',1)[1])
    def test_local_manifest_no_internet_no_backup(self):
        manifest=(P.parents[3]/'AndroidManifest.xml').read_text()
        self.assertNotIn('android.permission.INTERNET',manifest); self.assertIn('android:allowBackup="false"',manifest)
    def test_stale_master_data_rejected_inside_transaction(self):
        for name in ('updateUser','setUserActive','resetUserPassword','deleteUser'):
            body=R.split('override fun '+name+'(',1)[1].split('\n    override fun ',1)[0]
            self.assertLess(body.index('authenticatedWrite'),body.index('target != expected'))
        for name in ('updateCustomStatus','archiveOrDeleteCustomStatus','renameShift'):
            body=R.split('override fun '+name+'(',1)[1].split('\n    override fun ',1)[0]
            self.assertLess(body.index('verifyTransactionActor'),body.index('!= expected'))
        body=R.split('override fun removeEmployeesFromForce(',1)[1].split('\n    override fun ',1)[0]
        self.assertIn('emp.version != expectedVersions[empId]',body)
    def test_monthly_background_and_snapshot_export(self):
        ui=(P/'ui/MonthlyRosterFragment.kt').read_text()
        vm=(P/'ui/state/MonthlyRosterViewModel.kt').read_text()
        self.assertIn('submitRead = app.executors::submitRead',ui); self.assertIn('pendingQuery = submitRead(Runnable',vm); self.assertIn('generation != queryGeneration',vm)
        self.assertIn('val rows = currentRows',ui)
        self.assertIn('snapshot.month, allRows, snapshot.shiftLabel',ui)
        self.assertIn('user.authVersion == snapshot.authVersion',ui)
    def test_v6_upgrade_and_restore_validation_wired(self):
        helper=(P/'data/local/AlTamamDbHelper.kt').read_text()
        self.assertIn('if (oldVersion < 6) ConsistencyV6.install(db)',helper)
        self.assertIn('MembershipV7.validate(db)',helper.split('fun finishPrivilegedRestore',1)[1])
