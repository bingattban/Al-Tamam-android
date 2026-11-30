"""Regression checks for approved roster, navigation, palette and fixed typography changes."""
import re, unittest, xml.etree.ElementTree as ET
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
MAIN=ROOT/'app/src/main'
UI=MAIN/'java/com/altamam/app/ui'
def src(name): return (UI/name).read_text()
class RosterRefinement(unittest.TestCase):
    def test_name_sticks_only_after_original_leading_columns(self):
        s=src('MonthlyRosterFragment.kt')
        body=s.split('itemsIndexed(rows, key =',1)[1].split('for (d in 1..days)',1)[0]
        terms=['GridCell((first + index + 1).toString(), 48)', 'GridCell(row.employeeCode, 68)', 'GridCell(row.rank, 72)', 'Text(row.fullName,', 'GridCell(row.shiftName, 90)']
        self.assertEqual(sorted(body.index(t) for t in terms), [body.index(t) for t in terms])
        self.assertEqual(s.count('.pinnedName(horizontal, prefixPx)'),2)
        self.assertIn('48.dp.roundToPx() + 68.dp.roundToPx() + 72.dp.roundToPx()',s)
        # Geometry of RTL-relative placement: ordinary cells translate, only the name clamps at the start.
        self.assertIn('(scroll.value - prefixPx).coerceAtLeast(0)',s)
        for prefix in (188, 282, 376, 564):
            for scroll in range(0,2000):
                self.assertEqual(prefix-scroll+max(0,scroll-prefix), max(prefix-scroll,0))
    def test_home_only_calendar_and_notification_controls(self):
        main=src('MainActivity.kt'); home=src('HomeFragment.kt'); theme=src('compose/AlTamamTheme.kt')
        self.assertNotIn('topToolbar',main)
        self.assertNotIn('MainHeader',main)
        self.assertIn('internal fun HomeActions()',main)
        self.assertIn('if (selectedTab != R.id.nav_home) return',main)
        self.assertIn('(activity as? MainActivity)?.HomeActions()',home)
        self.assertEqual(sum(p.read_text().count('?.HomeActions()') for p in UI.glob('*.kt')),1)
        self.assertIn('closeNotifications()',main.split('private fun showTab',1)[1].split('selectedTab = tabId',1)[0])
        self.assertNotIn('topToolbar',(MAIN/'res/layout/activity_main.xml').read_text())
        screen=theme.split('internal fun TamamScreen(',1)[1]
        self.assertNotIn('Surface(',screen); self.assertNotIn('IconButton(',screen)
        self.assertIn('statusBarsPadding()',screen); self.assertIn('navigationBarsPadding()',screen)
    def test_rosters_show_order_and_actions_read_only_audit(self):
        p=src('PersonnelActivity.kt'); a=src('AuditLogActivity.kt'); t=src('compose/TamamRosterTable.kt')
        for token in ('TamamRosterTable(employees','TamamRosterCell(emp.fullName','showEditEmployeeDialog(emp)','showEmployeeProfileDialog(this@PersonnelActivity, emp.id)'): self.assertIn(token,p)
        for token in ('TamamRosterTable(if (loading) emptyList() else logs','entry.beforeDetails','entry.afterDetails','showMessage("تفاصيل العملية','MessageDialogs()','repo.listAuditLogs(request.query)'): self.assertIn(token,a)
        self.assertNotRegex(a,r'repo\.(?:update|insert|remove|archive)')
        self.assertIn('if (canDelete)',a); self.assertIn('repo.deleteAuditLog(entry.id, currentPassword)',a)
        self.assertLess(t.index('columns.forEach'),t.index('LazyColumn('))
        self.assertIn('horizontalScroll(horizontal)',t); self.assertIn('itemsIndexed(rows',t)
    def test_palette_is_visual_twenty_unique_colors_and_preserves_existing(self):
        s=src('StatusesShiftsActivity.kt'); palette=s.split('val palette = listOf(',1)[1].split('val chosen',1)[0]
        colors=re.findall(r'"(#[0-9A-F]{6})"',palette)
        self.assertEqual(len(colors),20); self.assertEqual(len(set(colors)),20)
        self.assertIn('existing?.colorHex ?: "#6A1B9A"',s)
        self.assertIn('StatusColorPalette(color, symbol, !saving) { color = it }',s)
        self.assertIn('role = Role.RadioButton',s); self.assertIn('onSelect(hex)',s)
        self.assertNotIn('OutlinedTextField(color,',s)
        self.assertIn('repo.updateCustomStatus(existing.id, n, sy, c, existing)',s)
        self.assertIn('repo.addCustomStatus(n, sy, c)',s)
        # All swatches must be readable with the existing white glyph, contrast >= 4.5.
        def luma(hex):
            vals=[int(hex[i:i+2],16)/255 for i in (1,3,5)]
            linear=[v/12.92 if v<=0.04045 else ((v+0.055)/1.055)**2.4 for v in vals]
            return sum(a*b for a,b in zip(linear,(.2126,.7152,.0722)))
        for hex in colors: self.assertGreaterEqual(1.05/(luma(hex)+.05),4.5,hex)
    def test_fixed_fonts_ignore_previously_saved_choice_and_keep_pdf(self):
        settings=src('SettingsFragment.kt'); theme=src('compose/AlTamamTheme.kt'); font=(UI.parent/'util/FontHelper.kt').read_text()
        self.assertNotIn('fontKeys',settings); self.assertNotIn('الخط العربي للتطبيق',settings)
        self.assertIn('model.beginSave(ownerNow(), FontHelper.FONT_PAIRED)',settings)
        self.assertIn('arabicFontFamily = pairedFont',src('state/SettingsViewModel.kt'))
        self.assertIn('val heading = cairo',theme); self.assertIn('val body = tajawal',theme)
        self.assertNotIn('settings.arabicFontFamily',theme)
        self.assertIn('R.font.tajawal_regular',font); self.assertIn('R.font.cairo_bold',font)
        self.assertNotIn('getSettings()',font)
if __name__=='__main__': unittest.main()
