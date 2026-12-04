"""Independent regression suite; protected historical tests remain untouched."""
import hashlib
from pathlib import Path
import struct
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))
import pilot_host_dependency_review as dependency
import pilot_host_interpreter_entrypoints as interpreter
import pilot_host_loader_review as loader


def digest(data):
    return hashlib.sha256(data).hexdigest()


def file_record(path):
    data = path.read_bytes()
    return dict(size=len(data), sha256=digest(data))


def elf(requested=None, machine=62, duplicate=False):
    raw = b'' if requested is None else requested.encode('ascii') + b'\0'
    count = 2 if duplicate else 1
    ident = b'\x7fELF\x02\x01\x01' + bytes(9)
    header = struct.pack('<16sHHIQQQIHHHHHH', ident, 3, machine, 1, 0, 64, 0,
                         0, 64, 56, count, 0, 0, 0)
    ph = struct.pack('<IIQQQQQQ', 3 if requested is not None else 1, 4,
                     64 + count * 56, 0, 0, len(raw), len(raw), 1)
    return header + ph * count + raw


class LoaderReviewTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.base = Path(tmp.name).resolve()
        self.prefix = self.base / 'venv'
        self.bin = self.prefix / 'bin'
        self.bin.mkdir(parents=True)
        self.executable = self.base / 'python'
        self.actual = self.base / 'ld-reviewed.so'
        self.alias = self.base / 'ld.so'
        self.actual.write_bytes(elf())
        self.actual.chmod(0o755)
        self.alias.symlink_to(self.actual)
        self.executable.write_bytes(elf(str(self.alias)))
        self.executable.chmod(0o755)
        for name in interpreter.entrypoint_names():
            (self.bin / name).symlink_to(self.executable)
        self.doc = dict(format=loader.FORMAT, venv=str(self.prefix), stdlib_sha256='d'*64,
                        binaries={str(self.executable): dict(requested=str(self.alias),
                                                            resolved=str(self.actual))},
                        loaders={str(self.actual): file_record(self.actual)})

    def args(self):
        prior = dependency.canonical(dict(format=interpreter.FORMAT, venv=str(self.prefix),
            config_sha256='a'*64, installed_sha256='b'*64,
            entrypoints={name: dict(link=str(self.executable), resolved=str(self.executable))
                         for name in interpreter.entrypoint_names()},
            files={str(self.executable): file_record(self.executable)}))
        data = dependency.canonical(self.doc)
        return dict(venv=str(self.prefix), config_sha256='a'*64, approval=b'fixture',
                    expected_sha256='b'*64, mappings_sha256='c'*64,
                    interpreter_approval=prior, interpreter_sha256=digest(prior),
                    stdlib_approval=b'fixture', stdlib_sha256='d'*64,
                    loader_approval=data, loader_sha256=digest(data))

    def check(self, args=None, side_effect=None):
        with patch.object(loader.preflight, 'external_context'), \
                patch.object(loader.stdlib, 'verify', return_value=1, side_effect=side_effect), \
                patch('subprocess.Popen', side_effect=AssertionError('no execution')), \
                patch('socket.socket', side_effect=AssertionError('no network')):
            return loader.verify(**(self.args() if args is None else args))

    def test_exact_loader(self):
        self.assertEqual(self.check(), 1)

    def test_modified_loader(self):
        data = self.actual.read_bytes()
        self.actual.write_bytes(data[:-1] + b'X')
        with self.assertRaisesRegex(ValueError, 'digest mismatch'):
            self.check(side_effect=AssertionError('premature prior review'))

    def test_wrong_requested_loader(self):
        self.executable.write_bytes(elf(str(self.actual)))
        with self.assertRaisesRegex(ValueError, 'interpreter path mismatch'):
            self.check()

    def test_retargeted_alias(self):
        other = self.base / 'other'
        other.write_bytes(elf())
        other.chmod(0o755)
        self.alias.unlink()
        self.alias.symlink_to(other)
        with self.assertRaisesRegex(ValueError, 'resolution mismatch'):
            self.check()

    def test_invalid_elf_or_duplicate_interp(self):
        for data in (b'not an ELF', elf(str(self.alias), duplicate=True),
                     elf(str(self.alias))[:-1]):
            with self.subTest(size=len(data)):
                self.executable.write_bytes(data)
                with self.assertRaises(ValueError):
                    self.check()

    def test_loader_architecture_mismatch(self):
        self.actual.write_bytes(elf(machine=183))
        self.doc['loaders'][str(self.actual)] = file_record(self.actual)
        with self.assertRaisesRegex(ValueError, 'architecture mismatch'):
            self.check()

    def test_approval_digest_binding_and_coverage(self):
        args = self.args()
        args['loader_sha256'] = '0'*64
        with self.assertRaisesRegex(ValueError, 'approval digest'):
            self.check(args)
        self.doc['stdlib_sha256'] = 'e'*64
        with self.assertRaisesRegex(ValueError, 'stdlib binding'):
            self.check()
        self.doc['stdlib_sha256'] = 'd'*64
        self.doc['loaders']['/extra'] = file_record(self.actual)
        with self.assertRaisesRegex(ValueError, 'file coverage'):
            self.check()

    def test_change_during_prior_review(self):
        def change(**kwargs):
            self.actual.write_bytes(b'changed')
            return 1
        with self.assertRaisesRegex(ValueError, 'changed during prior review'):
            self.check(side_effect=change)


if __name__ == '__main__':
    unittest.main()
