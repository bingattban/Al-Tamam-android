"""Final UI source contracts; real Compose layout and TalkBack require a device."""
from pathlib import Path
import unittest

COMPOSE = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app/ui/compose'

class FinalAccessibility(unittest.TestCase):
    def test_selection_label_wraps_and_preserves_selection(self):
        source = (COMPOSE / 'AlTamamTheme.kt').read_text()
        select = source.split('internal fun <T> TamamSelect(', 1)[1].split('internal fun TamamScreen(', 1)[0]
        label = select.split('Text(\n                    selectionLabel,', 1)[1].split('Icon(', 1)[0]
        self.assertNotIn('maxLines', label)
        self.assertNotIn('TextOverflow', label)
        self.assertIn('Modifier.weight(1f)', label)
        self.assertIn('Modifier.fillMaxWidth().heightIn(min = TamamDesignTokens.actionMinHeight)', select)
        self.assertIn('this.selected = isSelected', select)
        self.assertIn('if (!large && enabled) DropdownMenu', select)
        self.assertIn('if (expanded && large && enabled)', select)
        self.assertEqual(select.count('onSelect(option)'), 2)
        self.assertIn('SecureFlagPolicy.SecureOn', select)

    def test_responsive_header_and_accessibility(self):
        source = (COMPOSE / 'TamamComponents.kt').read_text()
        section = source.split('internal fun TamamSectionHeader(', 1)[1].split('internal fun TamamBanner(', 1)[0]
        self.assertIn('BoxWithConstraints(modifier.fillMaxWidth())', section)
        self.assertIn('maxWidth < 280.dp || LocalDensity.current.fontScale >= TamamDesignTokens.largeFontScale', section)
        self.assertIn('if (!stackBadge) badge()', section)
        self.assertIn('if (stackBadge) badge()', section)
        self.assertEqual(section.count('TamamStatusPill('), 1)
        self.assertIn('Modifier.weight(1f).semantics { heading() }', section)
        for width, scale, expected in [(240, 1.0, True), (279, 1.0, True), (280, 1.0, False), (400, 1.3, True), (400, 1.2, False)]:
            self.assertEqual(width < 280 or scale >= 1.3, expected)
        theme = (COMPOSE / 'AlTamamTheme.kt').read_text()
        self.assertIn('Modifier.semantics { heading() }', theme.split('internal fun TamamHeading(', 1)[1].split('internal fun TamamCard(', 1)[0])
        message = (COMPOSE / 'TamamMessageDialog.kt').read_text()
        self.assertIn('Modifier.weight(1f).semantics { heading() }', message)
        self.assertIn('SecureFlagPolicy.SecureOn', message)

    def test_date_picker_cannot_remain_open_when_disabled(self):
        source = (COMPOSE / 'TamamDateButton.kt').read_text()
        self.assertIn('onClick = { if (enabled) open = true }', source)
        self.assertIn('LaunchedEffect(enabled) { if (!enabled) open = false }', source)
        self.assertIn('if (open && enabled) {', source)
        self.assertIn('enabled = state.selectedDateMillis != null', source)
        self.assertIn('atZone(ZoneOffset.UTC)', source)
        self.assertIn('SecureFlagPolicy.SecureOn', source)

    def test_banner_action_uses_shared_touch_height(self):
        source = (COMPOSE / 'TamamComponents.kt').read_text()
        banner = source.split('internal fun TamamBanner(', 1)[1].split('internal fun TamamLoadingState(', 1)[0]
        self.assertIn('if (actionLabel != null && onAction != null)', banner)
        self.assertIn('onClick = onAction,\n                    modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight)', banner)

if __name__ == '__main__':
    unittest.main()
