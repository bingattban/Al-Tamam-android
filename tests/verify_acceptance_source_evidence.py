import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from acceptance_source_evidence import FILES, DIRECTORIES, source_inventory


class AcceptanceSourceEvidenceTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        for name in DIRECTORIES:
            (self.root/name).mkdir(parents=True, exist_ok=True)
        for name in FILES:
            (self.root/name).parent.mkdir(parents=True, exist_ok=True)
            (self.root/name).write_text(name)
        (self.root/'tests/example.py').write_text('original')

    def test_stable_inventory_and_generated_build_exclusion(self):
        before = source_inventory(self.root)
        (self.root/'app/build').mkdir()
        (self.root/'app/build/example.apk').write_bytes(b'generated')
        (self.root/'tests/__pycache__').mkdir()
        (self.root/'tests/__pycache__/example.pyc').write_bytes(b'cache')
        (self.root/'local.properties').write_text('sdk.dir=local')
        self.assertEqual(before, source_inventory(self.root))
        rows = json.loads(before)['files']
        entry = next(row for row in rows if row['path']=='tests/example.py')
        self.assertEqual(entry['sha256'], hashlib.sha256(b'original').hexdigest())
        self.assertEqual(entry['size'], 8)

    def test_detect_modify_add_and_remove(self):
        before = source_inventory(self.root)
        path = self.root/'tests/example.py'
        path.write_text('modified')
        self.assertNotEqual(before, source_inventory(self.root))
        path.write_text('original')
        extra = self.root/'server/new.py'
        extra.write_text('new')
        self.assertNotEqual(before, source_inventory(self.root))
        extra.unlink()
        self.assertEqual(before, source_inventory(self.root))
        path.unlink()
        self.assertNotEqual(before, source_inventory(self.root))
        (self.root/'gradlew').unlink()
        with self.assertRaises(ValueError): source_inventory(self.root)

    def test_reject_symlink_and_private_input(self):
        path = self.root/'server/alias.py'
        path.symlink_to(self.root/'tests/example.py')
        with self.assertRaises(ValueError): source_inventory(self.root)
        path.unlink()
        (self.root/'server/private.key').write_text('placeholder')
        with self.assertRaises(ValueError): source_inventory(self.root)
