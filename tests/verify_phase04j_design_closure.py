"""Final source-only design contracts. Android resource linking/rendering is separate."""
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET

MAIN = Path(__file__).resolve().parents[1] / 'app/src/main'
UI = MAIN / 'java/com/altamam/app/ui'


class DesignClosure(unittest.TestCase):
    def test_shared_action_height_and_font_scale(self):
        tokens = (UI / 'compose/TamamDesignTokens.kt').read_text()
        self.assertIn('val actionMinHeight = 48.dp', tokens)
        self.assertIn('const val largeFontScale = 1.3f', tokens)
        source = '\n'.join(p.read_text() for p in UI.rglob('*.kt'))
        self.assertNotRegex(source, r'heightIn\(min = 48\.dp\)')
        self.assertNotRegex(source, r'fontScale\s*[<>]=?\s*1\.3f')
        self.assertEqual(source.count('heightIn(min = TamamDesignTokens.actionMinHeight)'), 66)  # Phase 14 adds eight accessible actions, checked individually
        self.assertIn('heightIn(min = TamamDesignTokens.actionMinHeight)) { Text("تحديث القائمة") }', (UI / 'ReminderNotesActivity.kt').read_text())
        monthly = (UI / 'MonthlyRosterFragment.kt').read_text()
        for label in ('تنقل ودليل', 'بداية الكشف', 'اليوم الحالي', 'نهاية الكشف'):
            button = monthly.split(') { Text("' + label + '") }', 1)[0].rsplit('Button(', 1)[1]
            self.assertIn('heightIn(min = TamamDesignTokens.actionMinHeight)', button)
        self.assertEqual(len(re.findall(r'fontScale\s*[<>]=?\s*TamamDesignTokens.largeFontScale', source)), 14)

    def test_application_resource_references_resolve(self):
        declared = set()
        references = set()
        for path in (MAIN / 'res').glob('*/*'):
            if not path.is_file():
                continue
            if path.parent.name.startswith('values'):
                for elem in ET.parse(path).getroot():
                    kind = elem.get('type') if elem.tag == 'item' else elem.tag
                    if elem.get('name'):
                        declared.add((kind, elem.get('name')))
            else:
                declared.add((path.parent.name.split('-')[0], path.stem))
        for path in MAIN.rglob('*'):
            if path.suffix not in ('.kt', '.xml'):
                continue
            source = path.read_text()
            if path.suffix == '.xml':
                ET.fromstring(source)
            declared.update(('id', n) for n in re.findall(r'@\+id/([\w.]+)', source))
            references.update(re.findall(r'(?<![\w.])R\.(\w+)\.(\w+)', source))
            references.update(re.findall(r'@\+?(\w+)/([\w.]+)', source))
        self.assertTrue(references)
        self.assertEqual(references - declared, set())

    def test_fixed_monthly_geometry_not_tied_to_action_token(self):
        monthly = (UI / 'MonthlyRosterFragment.kt').read_text()
        self.assertIn('48.dp.roundToPx() + 68.dp.roundToPx() + 72.dp.roundToPx()', monthly)
        self.assertEqual(monthly.count('.pinnedName(horizontal, prefixPx)'), 2)
        self.assertNotIn('actionMinHeight.roundToPx()', monthly)


if __name__ == '__main__':
    unittest.main()
