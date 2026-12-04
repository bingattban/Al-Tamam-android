"""Regression tests for explicit offline dependency graphs."""
import hashlib
from pathlib import Path
import struct
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))
import pilot_host_elf_library_graph as graph
from verify_pilot_host_elf_direct_dependencies import fixture


class LibraryGraphTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        base = Path(directory.name).resolve()
        self.venv = str(base / 'venv')
        self.python = str(base / 'python')
        self.loader = str(base / 'loader')
        self.lib = str(base / 'lib.so')
        self.extra = str(base / 'extra.so')
        for path, names in ((self.python, (b'lib.so',)), (self.loader, ()),
                            (self.lib, (b'ld.so',))):
            Path(path).write_bytes(fixture(names=names))
        self.roots = {path: self.record(path) for path in (self.python, self.loader)}
        self.needed = {self.python: ['lib.so'], self.loader: []}
        self.doc = dict(format=graph.FORMAT, venv=self.venv, direct_sha256='a'*64,
                        files={self.lib: self.record(self.lib)},
                        edges={self.python: [['lib.so', self.lib]], self.loader: [],
                               self.lib: [['ld.so', self.loader]]})

    @staticmethod
    def record(path):
        data = Path(path).read_bytes()
        return dict(size=len(data), sha256=hashlib.sha256(data).hexdigest())

    def approval(self, digest=None, binding='a'*64):
        data = graph.dependency.canonical(self.doc)
        return graph.load_approval(data, digest or hashlib.sha256(data).hexdigest(),
                                   self.venv, binding, self.roots, {self.python}, self.needed)

    def inspect(self, identities=None):
        doc = self.approval()
        records = {**self.roots, **doc['files']}
        observed = graph.snapshot(records) if identities is None else identities
        with patch('subprocess.Popen', side_effect=AssertionError('no execution')), \
                patch('socket.socket', side_effect=AssertionError('no network')):
            graph.inspect_graph(records, observed, doc['edges'], {self.python})

    def test_valid_transitive_graph(self):
        self.inspect()

    def test_cycle_between_libraries(self):
        Path(self.loader).write_bytes(fixture(names=(b'lib.so',)))
        self.roots[self.loader] = self.record(self.loader)
        self.needed[self.loader] = ['lib.so']
        self.doc['edges'][self.loader] = [['lib.so', self.lib]]
        self.inspect()

    def test_missing_and_unreachable_nodes(self):
        self.doc['edges'].pop(self.lib)
        with self.assertRaisesRegex(ValueError, 'coverage'):
            self.approval()
        self.doc['edges'][self.lib] = [['ld.so', self.loader]]
        self.doc['files'][self.extra] = self.record(self.lib)
        self.doc['edges'][self.extra] = []
        with self.assertRaisesRegex(ValueError, 'unreachable'):
            self.approval()

    def test_invalid_target_and_duplicate(self):
        for target in (self.python, self.extra, None):
            self.doc['edges'][self.lib] = [['ld.so', target]]
            with self.assertRaisesRegex(ValueError, 'target'):
                self.approval()
        self.doc['edges'][self.lib] = [['ld.so', self.loader], ['ld.so', self.loader]]
        with self.assertRaisesRegex(ValueError, 'duplicate'):
            self.approval()

    def test_root_names_and_binding(self):
        with self.assertRaisesRegex(ValueError, 'digest'):
            self.approval(digest='0'*64)
        with self.assertRaisesRegex(ValueError, 'binding'):
            self.approval(binding='b'*64)
        self.doc['edges'][self.python] = [['wrong.so', self.lib]]
        with self.assertRaisesRegex(ValueError, 'root dependency'):
            self.approval()

    def test_transitive_names_mismatch(self):
        self.doc['edges'][self.lib] = [['other.so', self.loader]]
        with self.assertRaisesRegex(ValueError, 'dependency mismatch'):
            self.inspect()

    def test_architecture_mismatch(self):
        data = bytearray(Path(self.lib).read_bytes())
        struct.pack_into('<H', data, 18, 183)
        Path(self.lib).write_bytes(data)
        self.doc['files'][self.lib] = self.record(self.lib)
        with self.assertRaisesRegex(ValueError, 'architecture mismatch'):
            self.inspect()

    def test_file_tampering_and_symlink(self):
        Path(self.lib).write_bytes(fixture(names=(b'xx.so',)))
        with self.assertRaisesRegex(ValueError, 'digest mismatch'):
            self.inspect()
        Path(self.lib).unlink()
        Path(self.lib).symlink_to(self.loader)
        with self.assertRaisesRegex(ValueError, 'noncanonical'):
            self.inspect()


if __name__ == '__main__':
    unittest.main()
