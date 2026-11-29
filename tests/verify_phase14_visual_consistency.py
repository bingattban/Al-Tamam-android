"""Source and palette contracts; actual layout requires Android instrumentation."""
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET
from verify_design_system import palette, contrast

MAIN = Path(__file__).resolve().parents[1] / 'app/src/main'
COMPOSE = MAIN / 'java/com/altamam/app/ui/compose'

class VisualConsistency(unittest.TestCase):
    def test_native_semantic_palette_matches_compose(self):
        theme = (COMPOSE / 'AlTamamTheme.kt').read_text()
        roles = {'surface':'surface','on_surface':'onSurface','surface_variant':'surfaceVariant',
                 'on_surface_variant':'onSurfaceVariant','on_background':'onBackground',
                 'on_primary_container':'onPrimaryContainer','error':'error','on_error':'onError',
                 'error_container':'errorContainer','on_error_container':'onErrorContainer','outline':'outline'}
        for mode, folder in [('light','values'),('dark','values-night')]:
            colors = palette(theme.split(f'private val {mode}Palette =',1)[1].split('\n)',1)[0])
            native = {n.attrib['name']:n.text.lstrip('#') for n in ET.parse(MAIN/'res'/folder/'colors.xml').getroot()}
            attrs = {n.attrib['name']:n.text for n in ET.parse(MAIN/'res'/folder/'themes.xml').getroot().find('style')}
            for name, role in roles.items():
                self.assertEqual(native[name], colors[role], (mode,name))
                self.assertEqual(attrs['color'+role[0].upper()+role[1:]], '@color/'+name)
            for fg,bg in [('on_surface','surface'),('on_surface_variant','surface_variant'),('on_error','error'),('on_error_container','error_container'),('on_background','surface_bg'),('on_primary_container','primary_container')]:
                self.assertGreaterEqual(contrast(native[fg],native[bg]),4.5,(mode,fg,bg))
    def test_heading_badge_can_wrap_without_squeezing_title(self):
        s=(COMPOSE/'TamamComponents.kt').read_text()
        self.assertIn('(badgeText?.length ?: 0) > 18',s)
        self.assertIn('Modifier.widthIn(max = maxWidth * 0.40f)',s)
        self.assertIn('maxLines = if (stackBadge) Int.MAX_VALUE else 2',s)
        self.assertIn('maxLines = maxLines',s)
        self.assertIn('maxLines: Int = 1',s)
    def test_loading_and_search_preserve_layout_and_action(self):
        s=(COMPOSE/'TamamComponents.kt').read_text()
        self.assertIn('color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f)',s)
        self.assertIn('if (value.isNotEmpty() && enabled)',s)
        self.assertIn('TextButton(onClick = { onValueChange("") }, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight)',s)
    def test_date_actions_and_selection_preserved(self):
        s=(COMPOSE/'TamamDateButton.kt').read_text()
        self.assertIn('modifier = modifier.heightIn(min = TamamDesignTokens.actionMinHeight)',s)
        self.assertIn('TextButton(enabled = state.selectedDateMillis != null, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight)',s)
        self.assertIn('TextButton(onClick = { open = false }, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight)',s)
        self.assertIn('atZone(ZoneOffset.UTC)',s)
    def test_conflict_dialog_preserves_security_and_scroll(self):
        s=(COMPOSE/'CloudEditConflictDialog.kt').read_text()
        for token in ('verticalScroll(rememberScrollState())','TamamDesignTokens.dialogTextMaxHeight','securePolicy = SecureFlagPolicy.SecureOn','dismissOnBackPress = !busy','dismissOnClickOutside = false','if (!busy) onRefresh()','onConfirm(conflict.ticketId, conflict.currentRevision)'):
            self.assertIn(token,s)
        self.assertEqual(s.count('TextButton(enabled = !busy, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight)'),3)
        self.assertEqual(s.count('if (conflict.mayConfirm(actor))'),2)
    def test_large_select_close_touch_target(self):
        s=(COMPOSE/'AlTamamTheme.kt').read_text()
        self.assertIn('confirmButton = { TextButton(onClick = { expanded = false }, modifier = Modifier.heightIn(min = TamamDesignTokens.actionMinHeight))',s)

if __name__ == '__main__': unittest.main()
