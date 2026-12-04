"""Independent offline cache comparison regression fixtures."""
import hashlib
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))
import pilot_host_loader_cache_review as review


def cache(rows, *, flags=2):
    start = review.HEADER.size + len(rows) * review.ENTRY.size
    strings = bytearray()
    entries = []
    for name, path, hwcap in rows:
        key = start + len(strings)
        strings.extend(name.encode('ascii') + b'\0')
        value = start + len(strings)
        strings.extend(path.encode('ascii') + b'\0')
        entries.append(review.ENTRY.pack(0x303, key, value, 0, hwcap))
    return (review.HEADER.pack(review.MAGIC, len(rows), len(strings), flags,
                               bytes(3), 0, 0, 0, 0) + b''.join(entries) + bytes(strings))


class LoaderCacheTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        base = Path(temp.name).resolve()
        self.target = base / 'real.so'
        self.target.write_bytes(b'reviewed')
        self.alias = base / 'lib.so'
        self.alias.symlink_to(self.target)
        self.venv = str(base / 'venv')
        self.rows = [('lib.so', str(self.alias), 0)]
        self.targets = {'lib.so': str(self.target)}

    def check(self, rows=None):
        with patch('subprocess.Popen', side_effect=AssertionError('no execution')), \
                patch('socket.socket', side_effect=AssertionError('no network')):
            return review.inspect_targets(review.parse_cache(cache(self.rows if rows is None else rows)),
                                          self.targets, self.venv)

    def test_matching_alias(self):
        self.assertIn(('lib.so', str(self.alias)), self.check())

    def test_conflicting_alias(self):
        other = self.target.with_name('other.so')
        other.write_bytes(b'other')
        with self.assertRaisesRegex(ValueError, 'target mismatch'):
            self.check(self.rows + [('lib.so', str(other), 0)])

    def test_missing_required_name(self):
        with self.assertRaisesRegex(ValueError, 'missing'):
            self.check([('different.so', str(self.alias), 0)])

    def test_required_hwcaps_variant(self):
        with self.assertRaisesRegex(ValueError, 'variant'):
            self.check([('lib.so', str(self.alias), 1 << 62)])

    def test_header_and_truncation(self):
        raw = cache(self.rows)
        for data in (raw[:-1], raw + b'x', cache(self.rows, flags=3), b'old cache'):
            with self.subTest(data=data), self.assertRaises(ValueError):
                review.parse_cache(data)

    def test_invalid_string_offset(self):
        raw = bytearray(cache(self.rows))
        raw[review.HEADER.size + 4:review.HEADER.size + 8] = bytes(4)
        with self.assertRaisesRegex(ValueError, 'offset'):
            review.parse_cache(bytes(raw))

    def test_invalid_name_and_path(self):
        for row in (('../lib.so', str(self.alias), 0), ('lib.so', 'relative.so', 0)):
            with self.subTest(row=row), self.assertRaises(ValueError):
                review.parse_cache(cache([row]))

    def test_conflicting_graph(self):
        with self.assertRaisesRegex(ValueError, 'conflicting'):
            review.required_targets({'/a': [['lib.so', '/b']], '/c': [['lib.so', '/d']]})

    def check_abi(self, machine, flags):
        # Minimal ELF64 header: graph.machine verifies class, endian, type,
        # architecture and stable file identity without loading the library.
        ident = b'\x7fELF\x02\x01\x01' + bytes(9)
        self.target.write_bytes(review.loader.ELF_HEADER.pack(
            ident, 3, machine, 1, 0, 0, 0, 0, 64, 56, 0, 0, 0, 0))
        rows = {'lib.so': [(str(self.alias), flag, 0, 0) for flag in flags]}
        aliases = review.inspect_targets(rows, self.targets, self.venv)
        with patch('subprocess.Popen', side_effect=AssertionError('no execution')), \
                patch('socket.socket', side_effect=AssertionError('no network')):
            review.inspect_abi(rows, self.targets, aliases)

    def test_x86_64_native_cache_flag(self):
        self.check_abi(62, [0x0303])

    def test_aarch64_native_cache_flag(self):
        self.check_abi(183, [0x0A03])

    def test_cross_architecture_cache_flags(self):
        for machine, flag in ((62, 0x0A03), (183, 0x0303)):
            with self.subTest(machine=machine), self.assertRaisesRegex(ValueError, 'ABI flag'):
                self.check_abi(machine, [flag])

    def test_generic_and_unknown_cache_flags(self):
        for flag in (0x0003, 0x0803, 0x0301, 0x10303):
            with self.subTest(flag=flag), self.assertRaisesRegex(ValueError, 'ABI flag'):
                self.check_abi(62, [flag])

    def test_conflicting_duplicate_abi_flags(self):
        with self.assertRaisesRegex(ValueError, 'ABI flag'):
            self.check_abi(62, [0x0303, 0x0A03])

    def test_unsupported_elf_machine(self):
        with self.assertRaisesRegex(ValueError, 'architecture'):
            self.check_abi(40, [0x0303])

    def test_cache_digest(self):
        path = self.target.with_name('ld.so.cache')
        raw = cache(self.rows)
        path.write_bytes(raw)
        observed = review.fingerprint(path.stat())
        expected = dict(size=len(raw), sha256=hashlib.sha256(raw).hexdigest())
        self.assertEqual(review.read_cache(path, expected, observed), raw)
        expected['sha256'] = '0'*64
        with self.assertRaisesRegex(ValueError, 'digest'):
            review.read_cache(path, expected, observed)


if __name__ == '__main__':
    unittest.main()
