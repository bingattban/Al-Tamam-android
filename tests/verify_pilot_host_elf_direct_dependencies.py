"""Offline synthetic ELF regression fixtures; no candidate process or network."""
import hashlib
import os
from pathlib import Path
import struct
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))
import pilot_host_elf_direct_dependencies as review


def fixture(names=(b'libpython3.so', b'libc.so.6'), extra=(), terminate=True,
            string_address=None):
    strings = b'\0'
    tags = []
    for name in names:
        tags.append((1, len(strings)))
        strings += name + b'\0'
    dynamic_offset = 64 + 2 * 56
    count = len(tags) + len(extra) + 2 + int(terminate)
    dynamic_size = count * 16
    string_offset = dynamic_offset + dynamic_size
    tags += [(5, 0x1000 + string_offset if string_address is None else string_address),
             (10, len(strings))]
    tags += list(extra)
    if terminate:
        tags.append((0, 0))
    end = string_offset + len(strings)
    header = struct.pack('<16sHHIQQQIHHHHHH', b'\x7fELF\x02\x01\x01' + bytes(9),
                         3, 62, 1, 0, 64, 0, 0, 64, 56, 2, 0, 0, 0)
    load = struct.pack('<IIQQQQQQ', 1, 4, 0, 0x1000, 0, end, end, 1)
    dynamic = struct.pack('<IIQQQQQQ', 2, 4, dynamic_offset, 0x1000 + dynamic_offset,
                          0, dynamic_size, dynamic_size, 1)
    return header + load + dynamic + b''.join(struct.pack('<qQ', *tag) for tag in tags) + strings


class DirectDependencyTests(unittest.TestCase):
    def inspect(self, data):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'binary'
            path.write_bytes(data)
            return review.inspect_needed(path, review.fingerprint(os.stat(path)))

    def test_ordered_direct_names(self):
        self.assertEqual(self.inspect(fixture()), ['libpython3.so', 'libc.so.6'])

    def test_empty_direct_names(self):
        self.assertEqual(self.inspect(fixture(names=())), [])

    def test_invalid_names(self):
        for name in (b'../lib.so', b'/lib.so', b'', b'bad name', b'\xff'):
            with self.subTest(name=name), self.assertRaises((ValueError, UnicodeError)):
                self.inspect(fixture(names=(name,)))

    def test_duplicate_name(self):
        with self.assertRaises(ValueError):
            self.inspect(fixture(names=(b'libc.so', b'libc.so')))

    def test_search_directives(self):
        for tag in (15, 29, 0x7fffffff, 0x7ffffffd, 0x6ffffefb, 0x6ffffefc):
            with self.subTest(tag=tag), self.assertRaisesRegex(ValueError, 'directive'):
                self.inspect(fixture(extra=((tag, 1),)))

    def test_dynamic_bounds(self):
        for data in (fixture(terminate=False), fixture()[:-1],
                     fixture(string_address=0xffffffffff), fixture(extra=((5, 0),))):
            with self.subTest(size=len(data)), self.assertRaises(ValueError):
                self.inspect(data)

    def test_independent_approval(self):
        doc = dict(format=review.FORMAT, venv='/venv', loader_sha256='a'*64,
                   needed={'/python': ['libc.so.6'], '/loader': []})
        def check(paths=('/python', '/loader'), binding='a'*64, digest=None):
            data = review.dependency.canonical(doc)
            return review.load_approval(data, digest or hashlib.sha256(data).hexdigest(),
                                        '/venv', binding, paths)
        self.assertEqual(check(), doc['needed'])
        with self.assertRaisesRegex(ValueError, 'coverage'):
            check(paths=('/python',))
        with self.assertRaisesRegex(ValueError, 'binding'):
            check(binding='b'*64)
        with self.assertRaisesRegex(ValueError, 'digest'):
            check(digest='0'*64)
        doc['needed']['/python'] = ['../lib.so']
        with self.assertRaisesRegex(ValueError, 'names'):
            check()


if __name__ == '__main__':
    unittest.main()
