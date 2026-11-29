"""Resource contract tests; no Android SDK or extra Python libraries required."""
import struct
import unittest
from pathlib import Path
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
RES = ROOT / 'app/src/main/res'
A = '{http://schemas.android.com/apk/res/android}'
AP = '{http://schemas.android.com/aapt}'

class LauncherVectorTests(unittest.TestCase):
    def test_vector_layers(self):
        for layer in ('background', 'foreground', 'monochrome'):
            root=ET.parse(RES/'drawable'/f'ic_launcher_{layer}.xml').getroot()
            self.assertEqual(root.tag,'vector')
            for attr,val in [('width','108dp'),('height','108dp'),('viewportWidth','108'),('viewportHeight','108')]:
                self.assertEqual(root.get(A+attr),val)
            self.assertTrue(all(e.tag in ('vector','group','path',AP+'attr','gradient','item') for e in root.iter()))
            self.assertTrue(all(e.get(A+'pathData') for e in root.iter('path')))
    def test_adaptive_resources_and_manifest(self):
        for v in (26,33):
            for name in ('ic_launcher','ic_launcher_round'):
                root=ET.parse(RES/f'mipmap-anydpi-v{v}'/(name+'.xml')).getroot()
                self.assertEqual(root.tag,'adaptive-icon')
                self.assertEqual([e.tag for e in root], ['background','foreground']+(['monochrome'] if v==33 else []))
                for e in root: self.assertEqual(e.get(A+'drawable'), '@drawable/ic_launcher_'+e.tag)
        app=ET.parse(ROOT/'app/src/main/AndroidManifest.xml').getroot().find('application')
        self.assertEqual(app.get(A+'icon'),'@mipmap/ic_launcher')
        self.assertEqual(app.get(A+'roundIcon'),'@mipmap/ic_launcher_round')
        build=(ROOT/'app/build.gradle.kts').read_text()
        self.assertIn('minSdk = 29',build)
        self.assertIn('useSupportLibrary = true',build)
    def test_wordmark_and_icons(self):
        f=ET.parse(RES/'drawable/ic_launcher_foreground.xml').getroot()
        m=ET.parse(RES/'drawable/ic_launcher_monochrome.xml').getroot()
        def named(root):return {p.get(A+'name'):p for p in root.iter('path') if p.get(A+'name')}
        fg,mono=named(f),named(m)
        self.assertTrue({'present_head','present_body','present_badge','absent_head','absent_body','absent_badge','alarm_clock','leave_umbrella','leave_plane','hero_check','ring_34','ring_74','arabic_wordmark'}<=set(fg))
        self.assertEqual(fg['arabic_wordmark'].get(A+'pathData'),mono['arabic_wordmark'].get(A+'pathData'))
        self.assertEqual(fg['arabic_wordmark'].get(A+'fillType'),'evenOdd')
        self.assertGreater(len(fg['arabic_wordmark'].get(A+'pathData')),1500)
        self.assertTrue(fg['hero_check'].find(AP+'attr').find('gradient') is not None)
    def test_fallback_assets_excluded_from_apk_resources(self):
        self.assertFalse(any(p.suffix.lower() in ('.png','.jpg','.webp') for p in RES.rglob('ic_launcher*')))
        for density,size in [('mdpi',48),('hdpi',72),('xhdpi',96),('xxhdpi',144),('xxxhdpi',192)]:
            for name in ('ic_launcher','ic_launcher_round'):
                p=ROOT/'icon-assets/legacy-res'/f'mipmap-{density}'/(name+'.png')
                self.assertEqual(struct.unpack('>II',p.read_bytes()[16:24]),(size,size))
        p=ROOT/'icon-assets/play-store-512.png'
        self.assertEqual(struct.unpack('>II',p.read_bytes()[16:24]),(512,512))

if __name__=='__main__': unittest.main()
