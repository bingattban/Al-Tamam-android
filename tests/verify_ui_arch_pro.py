"""UI-Arch regression guards; real SQLite indexes, not a device rendering test."""
import re, sqlite3, unittest
from pathlib import Path
from verify_section_b import create_schema, insert_seed
P = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app'
def src(p): return (P/p).read_text()
class UiArchPro(unittest.TestCase):
    def test_j09_no_percentage(self):
        s=src('ui/HomeFragment.kt')
        for token in ('presentRatio','LinearProgressIndicator','الحضور $pct','attendancePercentage'):
            self.assertNotIn(token,s)
        self.assertIn('الموجود: $presentCount',s)
    def test_frozen_monthly_header_and_name(self):
        s=src('ui/MonthlyRosterFragment.kt'); header=s.split('// Fixed header:',1)[1].split('LazyColumn',1)[0]
        self.assertIn('Text("الاسم"',header); self.assertIn('for (d in 1..days) GridCell',header)
        self.assertEqual(s.count('horizontalScroll(horizontal)'),1); self.assertIn('Column(Modifier.fillMaxSize().horizontalScroll(horizontal).width(tableWidth))', s); self.assertEqual(s.count('width(nameWidth)'),2)
        for name in ('الرقم','الرقم (ع)','الرتبة','الشفت'): self.assertIn(f'GridCell("{name}"',header)
        self.assertIn('row.fullName,',s); self.assertIn('row.shiftName, 90',s)
        self.assertLess(header.index('GridCell("الرتبة"'), header.index('Text("الاسم"'))
        self.assertLess(header.index('Text("الاسم"'), header.index('GridCell("الشفت"'))
        self.assertEqual(s.count('.pinnedName(horizontal, prefixPx)'), 2)
        self.assertIn('zIndex(1f).offset { IntOffset((scroll.value - prefixPx).coerceAtLeast(0), 0) }', s)
    def test_monthly_width_captured_in_constraints_scope(self):
        s=src('ui/MonthlyRosterFragment.kt').split('private fun MonthlyScreen()',1)[1]
        outer=s.index('BoxWithConstraints(')
        column=s.index('Column(Modifier.fillMaxSize()',outer)
        capture=s.index('val nameWidth = (maxWidth * 0.42f).coerceIn(100.dp, 180.dp)',outer)
        self.assertLess(capture,column, 'Read maxWidth before the nested Column scope hides it')
        self.assertNotIn('maxWidth',s[column:s.index('private fun GridCell',column)])
    def test_group_selection_explicit_hidden(self):
        s=src('ui/DailyAttendanceActivity.kt')
        vm=src('ui/state/DailyAttendanceViewModel.kt')
        for token in ('fun selectFullShift','s.allEmployees.filter { it.isActive && it.shiftId == id }'): self.assertIn(token,vm)
        for token in ('model.selectFullShift(shift.id)','model.selectFullShift(null)','خارج البحث','عرض المحددين','مسح الكل','preview.members.joinToString','expectedPreviewSignature = signature'): self.assertIn(token,s)
    def test_theme_semantic_contrast(self):
        s=src('ui/compose/TamamComponents.kt'); self.assertIn('>= 4.5f',s); self.assertIn('compositeOver(underlay)',s)
        self.assertEqual(src('ui/ManagementFragment.kt').count('TamamReadableAccent('),2)
        self.assertIn('isAppearanceLightNavigationBars = !darkTheme',src('ui/compose/AlTamamTheme.kt'))
        self.assertIn('surfaceVariant',src('ui/CalendarAnalyticsActivity.kt'))
    def test_indexes_actual_sql_idempotent_preserve_rows(self):
        db=sqlite3.connect(':memory:'); self.addCleanup(db.close); create_schema(db); insert_seed(db)
        db.execute('CREATE INDEX idx_grant_members_employee ON leave_permission_members(employee_id, grant_id)')
        db.execute('CREATE INDEX idx_lpm_emp_grant ON leave_permission_members(employee_id, grant_id)')
        db.execute('CREATE INDEX idx_lpg_dates ON leave_permission_grants(start_date, end_date)')
        db.execute('CREATE INDEX idx_emp_history_effective ON employee_history(effective_date, employee_id)')
        before=db.execute('SELECT * FROM employees ORDER BY id').fetchall()
        sql=re.findall(r'"((?:CREATE|DROP) INDEX [^"]+)"',src('data/local/PerformanceIndexesV7.kt')); self.assertEqual(len(sql),6)
        for _ in range(2):
            with db:
                for stmt in sql: db.execute(stmt)
        self.assertEqual(before,db.execute('SELECT * FROM employees ORDER BY id').fetchall())
        self.assertEqual(db.execute('PRAGMA integrity_check').fetchone()[0],'ok'); self.assertEqual(db.execute('PRAGMA foreign_key_check').fetchall(),[])
        for stmt,idx in [('SELECT id FROM employees WHERE shift_id=? AND is_active=1','idx_emp_shift_active'),('SELECT id FROM leave_permission_grants WHERE end_date=?','idx_lpg_end_start'),('SELECT id FROM daily_attendance WHERE status_id=?','idx_daily_status_date')]:
            self.assertIn(idx,str(db.execute('EXPLAIN QUERY PLAN '+stmt,('test',)).fetchall()))
        indexes=db.execute("SELECT name FROM sqlite_master WHERE type='index'").fetchall()
        self.assertIn(('idx_grant_members_employee',),indexes); self.assertNotIn(('idx_lpm_emp_grant',),indexes)
        helper=src('data/local/AlTamamDbHelper.kt'); self.assertIn('const val DB_VERSION = 8',helper); self.assertIn('override fun onOpen',helper); self.assertIn('if (!db.isReadOnly)',helper); self.assertIn('setWriteAheadLoggingEnabled(true)',helper); self.assertNotIn('PRAGMA busy_timeout',helper)
    def test_fresh_data_and_owner_guard(self):
        self.assertNotIn('HomeSnapshotCache',src('ui/state/TabStateStore.kt')); self.assertIn('if (boundOwner == owner)',src('ui/state/TabStateStore.kt'))
        self.assertIn('mutableState.value = HomeUiState()',src('ui/state/HomeViewModel.kt')); self.assertIn('model.refresh()',src('ui/HomeFragment.kt')); self.assertIn('expectedOwner != (user.sessionOwnerId to user.authVersion)',src('ui/state/MonthlyRosterViewModel.kt')); self.assertIn('page = rows.page',src('ui/state/MonthlyRosterViewModel.kt'))
    def test_gateways_still_composite(self):
        s=src('data/AlTamamRepositoryContract.kt')
        for name in ('AuthSessionGateway','UserManagementGateway','PersonnelGateway','AttendanceGateway','RosterAnalyticsGateway','CatalogImportGateway','GovernanceBackupGateway'):
            self.assertIn('interface '+name,s); self.assertIn(name,s.split('interface AlTamamRepositoryContract :',1)[1])
        self.assertFalse((P/'data/local/DbTransactionSupport.kt').exists())
if __name__=='__main__': unittest.main()
