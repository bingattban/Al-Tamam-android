"""Host-side design token and palette contracts; not a Compose rendering test."""
import re
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

UI = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app/ui'
COMPOSE = UI / 'compose'

def luminance(hex_color):
    channels = [int(hex_color[i:i+2], 16) / 255 for i in (0, 2, 4)]
    linear = [c / 12.92 if c <= .04045 else ((c + .055) / 1.055) ** 2.4 for c in channels]
    return sum(a*b for a,b in zip(linear, (.2126, .7152, .0722)))

def contrast(a,b):
    lo, hi = sorted((luminance(a), luminance(b)))
    return (hi + .05) / (lo + .05)

def palette(section):
    return {k: v or ('FFFFFF' if named == 'White' else '000000')
            for k,v,named in re.findall(r'(\w+) = Color(?:\(0xFF([A-F0-9]{6})\)|\.(White|Black))', section)}

class DesignSystem(unittest.TestCase):
    def test_material_text_pairs(self):
        source = (COMPOSE/'AlTamamTheme.kt').read_text()
        roles = ('primary','primaryContainer','secondary','secondaryContainer','tertiary',
                 'background','surface','surfaceVariant','error','errorContainer','tertiaryContainer')
        for mode in ('light','dark'):
            colors = palette(source.split(f'private val {mode}Palette =',1)[1].split('\n)',1)[0])
            for role in roles:
                self.assertGreaterEqual(contrast(colors[role],colors['on'+role[0].upper()+role[1:]]),4.5,(mode,role))
    def test_extended_colors(self):
        source = (COMPOSE/'AlTamamTheme.kt').read_text()
        for mode in ('Light','Dark'):
            colors = palette(source.split(f'private val {mode}ExtendedColors =',1)[1].split('\n)',1)[0])
            for fg,bg in [('headerContent','headerBg'),('headerSubtle','headerBg')]+[(s,s+'Container') for s in ('success','warning','danger','info')]:
                self.assertGreaterEqual(contrast(colors[fg],colors[bg]),4.5,(mode,fg,bg))
    def test_reference_palette_surface_and_header_contrast(self):
        source = (COMPOSE/'AlTamamTheme.kt').read_text()
        for mode in ('light','dark'):
            colors = palette(source.split(f'private val {mode}Palette =',1)[1].split('\n)',1)[0])
            ext = palette(source.split(f'private val {mode.title()}ExtendedColors =',1)[1].split('\n)',1)[0])
            self.assertEqual(ext['headerBg'], colors['primaryContainer'])
            self.assertEqual(ext['headerContent'], colors['onPrimaryContainer'])
            self.assertEqual(ext['cardBorder'], colors['outlineVariant'])
            self.assertGreaterEqual(contrast(colors['onSurface'], ext['tableStripe']), 4.5)
            self.assertGreaterEqual(contrast(colors['primary'], colors['background']), 4.5)
            self.assertGreaterEqual(contrast(colors['primary'], colors['surface']), 4.5)
            for role in ('surfaceContainerLowest','surfaceContainerLow','surfaceContainer',
                         'surfaceContainerHigh','surfaceContainerHighest'):
                self.assertGreaterEqual(contrast(colors['onSurface'], colors[role]), 4.5,(mode,role))
            self.assertGreaterEqual(contrast(colors['inverseSurface'],colors['inverseOnSurface']),4.5)

    def test_native_palette_matches_compose_in_both_modes(self):
        source = (COMPOSE/'AlTamamTheme.kt').read_text()
        res = UI.parents[4] / 'res'
        for mode, folder in [('light','values'), ('dark','values-night')]:
            colors = palette(source.split(f'private val {mode}Palette =',1)[1].split('\n)',1)[0])
            xml = {node.attrib['name']: node.text.lstrip('#') for node in ET.parse(res/folder/'colors.xml').getroot()}
            for native, compose in [('primary','primary'),('primary_container','primaryContainer'),
                                    ('on_primary','onPrimary'),('secondary','secondary'),
                                    ('on_secondary','onSecondary'),('surface_bg','background')]:
                self.assertEqual(xml[native],colors[compose],(mode,native))
            items = {node.attrib['name']:node.text for node in ET.parse(res/folder/'themes.xml').getroot().find('style')}
            self.assertEqual(items['android:statusBarColor'],'@color/surface_bg')
            self.assertEqual(items['android:windowLightStatusBar'],str(mode=='light').lower())

    def test_shared_title_preserves_rtl_and_allows_text_wrapping(self):
        source = (COMPOSE/'AlTamamTheme.kt').read_text()
        heading = source.split('internal fun TamamHeading(',1)[1].split('internal fun TamamCard(',1)[0]
        self.assertIn('LocalLayoutDirection provides LayoutDirection.Rtl',source)
        self.assertIn('TamamDesignTokens.headingAccentWidth',heading)
        self.assertIn('Column(Modifier.weight(1f)',heading)
        self.assertNotIn('maxLines',heading)
        self.assertNotIn('TextOverflow.Ellipsis',heading)

    def test_tokens_have_no_orphans_or_unknown_references(self):
        declarations = dict(re.findall(r'val (\w+) = ([\d.]+)\.dp', (COMPOSE/'TamamDesignTokens.kt').read_text()))
        references = set(re.findall(r'TamamDesignTokens\.(\w+)', '\n'.join(p.read_text() for p in UI.rglob('*.kt') if p.name != 'TamamDesignTokens.kt')))
        self.assertIn('const val largeFontScale = 1.3f', (COMPOSE/'TamamDesignTokens.kt').read_text())
        self.assertIn('largeFontScale', references)
        references.remove('largeFontScale')
        self.assertEqual(set(declarations), references)
        self.assertEqual(len(declarations),29)
        self.assertTrue(all(float(v)>0 for v in declarations.values()))
    def test_roster_and_page_dimensions_preserved(self):
        values = dict(re.findall(r'val (\w+) = ([\d.]+)\.dp', (COMPOSE/'TamamDesignTokens.kt').read_text()))
        for k,v in {'pageHorizontal':16,'pageVertical':14,'screenHorizontal':14,'screenVertical':12,'rosterRowMinHeight':52,'rosterCellMinHeight':44,'rosterCellHorizontal':5,'rosterCellVertical':6,'dialogTextMaxHeight':380,'actionMinHeight':48}.items():
            self.assertEqual(float(values[k]),v)
    def test_banner_uses_background_aware_foreground(self):
        banner = (COMPOSE/'TamamComponents.kt').read_text().split('internal fun TamamBanner(',1)[1].split('internal fun TamamLoadingState',1)[0]
        for token in ('readableForeground(fg, bg)','readableForeground(MaterialTheme.colorScheme.onSurface, bg)', 'contentColor = readableMessage','color = readableMessage','tint = readableTone','color = readableTone','textButtonColors(contentColor = readableTone)'):
            self.assertIn(token,banner)

if __name__ == '__main__': unittest.main()
