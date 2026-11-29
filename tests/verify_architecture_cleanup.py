"""Source-level regression checks for Phase 02S5 (not Android resource linking)."""
import re
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / 'app/src/main'


class ArchitectureCleanup(unittest.TestCase):
    def test_application_color_string_font_references_resolve(self):
        res = MAIN / 'res'
        declared = {kind: set() for kind in ('color', 'string', 'font')}
        for path in res.glob('values*/*.xml'):
            for element in ET.parse(path).getroot():
                kind = element.get('type') if element.tag == 'item' else element.tag
                if kind in declared and element.get('name'):
                    declared[kind].add(element.get('name'))
        declared['font'].update(path.stem for path in res.glob('font*/*') if path.is_file())
        for path in MAIN.rglob('*.kt'):
            for kind, name in re.findall(r'(?<![\w.])R\.(color|string|font)\.(\w+)', path.read_text()):
                self.assertIn(name, declared[kind], f'{path.name}: R.{kind}.{name}')
        for path in MAIN.rglob('*.xml'):
            for kind, name in re.findall(r'@(color|string|font)/([\w.]+)', path.read_text()):
                self.assertIn(name, declared[kind], f'{path.name}: @{kind}/{name}')

    def test_bundled_fonts_and_generated_binding_layout_remain(self):
        for font in ('cairo_regular', 'cairo_medium', 'cairo_semibold', 'cairo_bold',
                     'tajawal_regular', 'tajawal_medium', 'tajawal_bold'):
            self.assertTrue((MAIN / 'res/font' / (font + '.ttf')).is_file(), font)
        self.assertTrue((MAIN / 'res/font/tajawal_family.xml').is_file())
        layout = ET.parse(MAIN / 'res/layout/activity_main.xml').getroot()
        ns = '{http://schemas.android.com/apk/res/android}'
        self.assertEqual({node.get(ns + 'id') for node in layout},
                         {'@+id/fragmentContainer', '@+id/bottomNav'})

    def test_special_kotlin_suites_are_registered_once(self):
        runner = (ROOT / 'tests/run_f_phase_checks.sh').read_text()
        match = re.search(r'^special_suites=\(\n(.*?)^\)', runner, re.M | re.S)
        self.assertIsNotNone(match)
        names = match.group(1).split()
        self.assertEqual(len(names), len(set(names)))
        after = runner[match.end():]
        for name in names:
            self.assertTrue((ROOT / 'tests' / (name + '.kt')).is_file(), name)
            direct = re.findall(r'\btests/' + re.escape(name) + r'\.kt\b', runner)
            shell = re.findall(r'^bash tests/' + re.escape(name) + r'\.sh\b', runner, re.M)
            self.assertEqual(len(direct) + len(shell), 1, name)
        self.assertIn('"${host_sources[@]}"', after)
        self.assertIn('for test in "${host_sources[@]}"; do', after)
        self.assertNotIn('! -name verify_', runner)
