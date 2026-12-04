"""Offline SONAME regressions using synthetic ELF files."""
import hashlib
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))
import pilot_host_elf_soname_review as review
from verify_pilot_host_elf_direct_dependencies import fixture


def named(soname, needed=()):
    # The existing fixture places DT_NEEDED names at the start of its string table.
    # Reuse a needed name as a SONAME string, then change its dynamic tag to 14.
    import struct
    data = bytearray(fixture(names=(soname,) + tuple(needed)))
    struct.pack_into('<q', data, 64 + 2 * 56, 14)
    return bytes(data)


class SonameTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        base = Path(directory.name).resolve()
        self.python = str(base / 'python')
        self.loader = str(base / 'loader')
        self.lib = str(base / 'library-file.so')
        Path(self.python).write_bytes(fixture(names=(b'lib.so.1',)))
        Path(self.loader).write_bytes(named(b'ld.so.1'))
        Path(self.lib).write_bytes(named(b'lib.so.1', (b'ld.so.1',)))
        self.edges = {self.python: [['lib.so.1', self.lib]], self.loader: [],
                      self.lib: [['ld.so.1', self.loader]]}

    def check(self):
        records, identities = {}, {}
        for path in self.edges:
            data = Path(path).read_bytes()
            records[path] = dict(size=len(data), sha256=hashlib.sha256(data).hexdigest())
            identities[path] = review.fingerprint(os.stat(path))
        with patch('subprocess.Popen', side_effect=AssertionError('no execution')), \
                patch('socket.socket', side_effect=AssertionError('no network')):
            review.inspect_bindings(records, identities, self.edges, {self.python})

    def test_exact_soname_different_from_filename(self):
        self.check()

    def test_missing_soname(self):
        Path(self.lib).write_bytes(fixture(names=(b'ld.so.1',)))
        with self.assertRaisesRegex(ValueError, 'missing library SONAME'):
            self.check()

    def test_wrong_soname(self):
        Path(self.lib).write_bytes(named(b'other.so', (b'ld.so.1',)))
        with self.assertRaisesRegex(ValueError, 'target mismatch'):
            self.check()

    def test_duplicate_soname_across_files(self):
        Path(self.lib).write_bytes(named(b'ld.so.1', (b'ld.so.1',)))
        with self.assertRaisesRegex(ValueError, 'ambiguous library SONAME'):
            self.check()

    def test_interpreter_soname(self):
        Path(self.python).write_bytes(named(b'python', (b'lib.so.1',)))
        with self.assertRaisesRegex(ValueError, 'unexpected interpreter SONAME'):
            self.check()

    def test_bad_soname_and_offset(self):
        for raw in (named(b'../lib.so'), fixture(names=(), extra=((14, 999),)),
                    fixture(names=(), extra=((14, 0), (14, 0)))):
            Path(self.lib).write_bytes(raw)
            with self.subTest(raw=raw), self.assertRaises(ValueError):
                review.inspect_identity(self.lib, review.fingerprint(os.stat(self.lib)))

    def test_wrong_dependency_target(self):
        self.edges[self.python] = [['lib.so.1', self.loader]]
        with self.assertRaisesRegex(ValueError, 'target mismatch'):
            self.check()

    def test_dependency_mismatch(self):
        self.edges[self.lib] = []
        with self.assertRaisesRegex(ValueError, 'dependency mismatch'):
            self.check()


if __name__ == '__main__':
    unittest.main()
