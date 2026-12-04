"""Independent offline configuration input regression fixtures."""
import hashlib
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))
import pilot_host_loader_config_review as review


class LoaderConfigTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        base = Path(temp.name).resolve()
        self.etc = base / 'etc'
        self.etc.mkdir()
        (self.etc / 'ld.so.conf.d').mkdir()
        self.lib = base / 'lib'
        self.lib.mkdir(mode=0o755)
        self.alias = base / 'alias'
        self.alias.symlink_to(self.lib)
        self.root = self.etc / 'ld.so.conf'
        self.root.write_text(review.INCLUDE + '\n', encoding='ascii')
        self.fragment = self.etc / 'ld.so.conf.d/base.conf'
        self.fragment.write_text(str(self.alias) + '\n', encoding='ascii')
        self.cache = self.etc / 'ld.so.cache'
        self.cache.write_bytes(b'independently pinned opaque cache')
        self.venv = str(base / 'venv')
        self.doc = dict(format=review.FORMAT, venv=self.venv, graph_sha256='a'*64,
                        files={name: self.record(self.etc / name) for name in
                               ('ld.so.conf', 'ld.so.cache', 'ld.so.conf.d/base.conf')},
                        directories={str(self.alias): str(self.lib)})

    @staticmethod
    def record(path):
        data = path.read_bytes()
        return dict(size=len(data), sha256=hashlib.sha256(data).hexdigest())

    def approve(self, digest=None, binding='a'*64):
        data = review.dependency.canonical(self.doc)
        return review.load_approval(data, digest or hashlib.sha256(data).hexdigest(),
                                    self.venv, binding)

    def check(self):
        doc = self.approve()
        observed = review.config_snapshot(self.etc, doc['files'])
        with patch('subprocess.Popen', side_effect=AssertionError('no execution')), \
                patch('socket.socket', side_effect=AssertionError('no network')):
            return review.inspect_config(self.etc, doc, observed)

    def test_exact_config_and_alias(self):
        self.assertEqual(set(self.check()), {str(self.alias)})

    def test_preload_file_or_dangling_link(self):
        preload = self.etc / 'ld.so.preload'
        preload.touch()
        with self.assertRaisesRegex(ValueError, 'preload'):
            self.check()
        preload.unlink()
        preload.symlink_to(self.etc / 'missing')
        with self.assertRaisesRegex(ValueError, 'preload'):
            self.check()

    def test_extra_or_missing_fragment(self):
        extra = self.fragment.with_name('extra.conf')
        extra.touch()
        with self.assertRaisesRegex(ValueError, 'inventory mismatch'):
            self.check()
        extra.unlink()
        self.fragment.unlink()
        with self.assertRaisesRegex(ValueError, 'inventory mismatch'):
            self.check()

    def test_cache_or_configuration_digest(self):
        for path in (self.cache, self.fragment):
            original = path.read_bytes()
            path.write_bytes(b'X' + original[1:])
            with self.assertRaisesRegex(ValueError, 'digest mismatch'):
                self.check()
            path.write_bytes(original)

    def test_config_directives(self):
        for data, root in ((b'include /tmp/*.conf\n', True),
                           (b'include /etc/ld.so.conf.d/*.conf\n', False),
                           (b'../lib\n', False), (b'/lib\x00\n', False),
                           (b'/lib\n', True),
                           ((review.INCLUDE + '\n') .encode() * 2, True)):
            with self.subTest(data=data), self.assertRaises(ValueError):
                review.parse_config(data, root=root)

    def test_search_directory_coverage_and_resolution(self):
        self.doc['directories'] = {}
        with self.assertRaisesRegex(ValueError, 'coverage mismatch'):
            self.check()
        self.doc['directories'] = {str(self.alias): str(self.etc)}
        with self.assertRaisesRegex(ValueError, 'resolution mismatch'):
            self.check()

    def test_unsafe_directory_and_fragment(self):
        self.lib.chmod(0o777)
        with self.assertRaisesRegex(ValueError, 'unsafe loader search directory'):
            self.check()
        self.lib.chmod(0o755)
        self.fragment.chmod(0o666)
        with self.assertRaisesRegex(ValueError, 'unsafe loader configuration'):
            self.check()

    def test_approval_binding_and_paths(self):
        with self.assertRaisesRegex(ValueError, 'digest'):
            self.approve(digest='0'*64)
        with self.assertRaisesRegex(ValueError, 'binding'):
            self.approve(binding='b'*64)
        self.doc['files']['../outside'] = self.record(self.cache)
        with self.assertRaisesRegex(ValueError, 'config path'):
            self.approve()

    def test_fragment_symbolic_link(self):
        self.fragment.unlink()
        self.fragment.symlink_to(self.root)
        with self.assertRaisesRegex(ValueError, 'unsafe loader configuration'):
            self.check()


if __name__ == '__main__':
    unittest.main()
