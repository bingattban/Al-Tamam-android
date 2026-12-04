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
