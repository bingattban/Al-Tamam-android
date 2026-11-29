"""Design source contracts for 04B. Not a rendered UI or device test."""
import unittest
from pathlib import Path
UI = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app/ui'
LOGIN = (UI/'LoginActivity.kt').read_text()
HOME = (UI/'HomeFragment.kt').read_text()

class LoginHomeDesign(unittest.TestCase):
    def test_login_width_and_keyboard_insets(self):
        screen = LOGIN.split('private fun LoginScreen()',1)[1].split('private fun RootSetupDialog',1)[0]
        for token in ('contentAlignment = Alignment.TopCenter','widthIn(max = 480.dp).fillMaxWidth().fillMaxHeight()', '.systemBarsPadding()', '.imePadding()', '.verticalScroll(rememberScrollState())', 'TamamDesignTokens.pageHorizontal'):
            self.assertIn(token, screen)
        self.assertLess(screen.index('widthIn(max = 480.dp)'),screen.index('.verticalScroll'))
    def test_password_visibility_and_busy(self):
        self.assertIn('TextButton(onClick = { passwordRevealed = !passwordRevealed }, enabled = !busy)', LOGIN)
        self.assertIn('onClick = { passwordRevealed = false; login() }', LOGIN)
        for token in ('FLAG_SECURE', 'isSaveEnabled = false', 'PasswordVisualTransformation()', 'if (coordinator.login(username, password)) password = ""'):
            self.assertIn(token, LOGIN)
    def test_home_responsive_grid_and_card_contents(self):
        for token in ('BoxWithConstraints(Modifier.fillMaxWidth())', 'maxWidth < 320.dp || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale', 'detailCards.chunked(columns)', 'repeat(columns - group.size)', 'openCard(data, card)'):
            self.assertIn(token, HOME)
        card = HOME.split('private fun SummaryCard(',1)[1].split('private fun openCard(',1)[0]
        self.assertNotIn('IntrinsicSize',card)
        self.assertNotIn('TextOverflow.Ellipsis',card)
        self.assertIn('card.count.toString()',card)
        self.assertIn('Text(card.title',card)
        self.assertIn('TamamStatusPill(text = card.symbol, containerColor = accent, contentColor = pillFg,',card)
        self.assertIn('background(accent)',card)
    def test_home_actions_and_date(self):
        self.assertEqual(HOME.count('?.HomeActions()'),1)
        self.assertIn('DateUtils.formatOfficialArabicHeader(data?.date ?: DateUtils.today())',HOME)
        self.assertIn('الموجود: $presentCount',HOME)
        self.assertIn('تنبيه سلامة البيانات',HOME)
        self.assertIn('شاشة عرض فقط',HOME)
        self.assertNotIn('attendancePercentage',HOME)
    def test_centered_login_identity_and_scroll(self):
        self.assertIn('Arrangement.spacedBy(TamamDesignTokens.pageGap, Alignment.CenterVertically)', LOGIN)
        self.assertIn('textAlign = TextAlign.Center', LOGIN)
        self.assertIn('if (setup) RootSetupDialog(ui)', LOGIN)
    def test_home_color_tint_preserves_status_and_contrast(self):
        self.assertIn('lerp(MaterialTheme.colorScheme.surface, accent, 0.10f)', HOME)
        self.assertIn('readableForeground(accent, cardBackground)', HOME)
        self.assertIn('readableForeground(MaterialTheme.colorScheme.onSurfaceVariant, cardBackground)', HOME)
        self.assertIn('underlay = cardBackground', HOME)
    def test_navigation_surface_and_labels(self):
        main = (UI/'MainActivity.kt').read_text()
        self.assertIn('containerColor = MaterialTheme.colorScheme.surface', main)
        self.assertIn('alwaysShowLabel = true', main)
        self.assertIn('maxLines = 2, overflow = TextOverflow.Ellipsis', main)
        self.assertIn('selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer', main)
        self.assertEqual(main.count('Triple(R.id.nav_'), 4)
    def test_layout_does_not_change_readonly_click_guards(self):
        for token in ('current.sessionOwnerId != data.owner','current.authVersion != data.revision','data.date != DateUtils.today()', 'model.selectCard(data, card)', 'model.dismissSelection()', 'showEmployeeProfileDialog(ctx, employeeId)'):
            self.assertIn(token,HOME)

if __name__ == '__main__': unittest.main()
