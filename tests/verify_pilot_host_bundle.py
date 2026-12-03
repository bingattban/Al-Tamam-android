"""Offline hosting package tests; real source, no host or cloud access."""
import ast
import io
import json
from pathlib import Path
import stat
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'server'))
import pilot_host_bundle as bundle


class HostBundleTests(unittest.TestCase):
    def setUp(self):
        self.ref='x'*20
        self.data=bundle.build(self.ref)
        self.sha=bundle.digest(self.data)

    def test_deterministic_exact_members_and_manifest(self):
        self.assertEqual(self.data,bundle.build(self.ref))
        self.assertEqual(bundle.verify(self.data,expected_sha256=self.sha,project_ref=self.ref),self.sha)
        with zipfile.ZipFile(io.BytesIO(self.data)) as archive:
            self.assertEqual(sorted(archive.namelist()),sorted((*bundle.FILES,'manifest.json')))
            manifest=json.loads(archive.read('manifest.json'))
            self.assertFalse(manifest['deployment_authorized'])
            self.assertFalse(manifest['private_state_included'])
            self.assertFalse(manifest['dependencies_included'])
            self.assertEqual(len(manifest['files']),len(bundle.FILES))

    def test_local_import_closure_and_syntax(self):
        with zipfile.ZipFile(io.BytesIO(self.data)) as archive:
            for module in bundle.MODULES:
                source=archive.read('server/'+module+'.py')
                tree=ast.parse(source)
                compile(tree,module+'.py','exec')
                names=set()
                for node in ast.walk(tree):
                    if isinstance(node,ast.Import):
                        names.update(alias.name.split('.')[0] for alias in node.names)
                    elif isinstance(node,ast.ImportFrom):
                        self.assertEqual(node.level,0)
                        names.add(node.module.split('.')[0])
                self.assertFalse(names-set(bundle.MODULES)-sys.stdlib_module_names-
                                 {'jwt','cryptography','psycopg'},module)

    def test_wrong_digest_project_and_modified_source_rejected(self):
        with self.assertRaises(ValueError):
            bundle.verify(self.data,expected_sha256='0'*64,project_ref=self.ref)
        with self.assertRaises(ValueError):
            bundle.verify(self.data,expected_sha256=self.sha,project_ref='y'*20)
        out=io.BytesIO()
        with zipfile.ZipFile(io.BytesIO(self.data)) as original,zipfile.ZipFile(out,'w') as modified:
            for member in original.infolist():
                data=original.read(member)
                if member.filename=='server/fence_gateway.py':
                    data+=b'\n# changed'
                modified.writestr(member,data)
        changed=out.getvalue()
        with self.assertRaises(ValueError):
            bundle.verify(changed,expected_sha256=bundle.digest(changed),project_ref=self.ref)

    def test_extra_member_rejected_even_with_matching_archive_digest(self):
        out=io.BytesIO(self.data)
        with zipfile.ZipFile(out,'a') as archive:
            archive.writestr('database-password','synthetic-not-exportable')
        changed=out.getvalue()
        with self.assertRaises(ValueError):
            bundle.verify(changed,expected_sha256=bundle.digest(changed),project_ref=self.ref)

    def test_source_allowlist_and_symlink_denial(self):
        with tempfile.TemporaryDirectory() as directory:
            source=Path(directory)
            for name in bundle.MODULES:
                (source/(name+'.py')).write_bytes((bundle.SOURCE/(name+'.py')).read_bytes())
            (source/'database-password').write_text('synthetic-secret')
            self.assertEqual(bundle.build(self.ref,source=source),self.data)
            target=source/(bundle.MODULES[0]+'.py')
            target.unlink()
            target.symlink_to(bundle.SOURCE/target.name)
            with self.assertRaises(OSError):
                bundle.build(self.ref,source=source)

    def test_export_new_private_file_no_overwrite(self):
        with tempfile.TemporaryDirectory() as directory:
            target=Path(directory)/'pilot.zip'
            with patch('socket.socket',side_effect=AssertionError('offline')), \
                    patch('subprocess.Popen',side_effect=AssertionError('no subprocess')):
                self.assertEqual(bundle.export(target,project_ref=self.ref),self.sha)
                self.assertEqual(target.read_bytes(),self.data)
                self.assertEqual(stat.S_IMODE(target.stat().st_mode),0o600)
                with self.assertRaises(FileExistsError):
                    bundle.export(target,project_ref=self.ref)
            self.assertEqual(target.read_bytes(),self.data)


if __name__=='__main__':
    unittest.main()
