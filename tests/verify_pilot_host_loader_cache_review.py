"""Independent offline cache comparison regression fixtures."""
import hashlib
import struct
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
        raw = self.extended_cache(hwcap=1 << 62, hwcaps=True)
        with self.assertRaisesRegex(ValueError, 'variant'):
            review.inspect_targets(review.parse_cache(raw), self.targets, self.venv)

    def extended_cache(self, *, hwcap=0, hwcaps=False):
        raw = bytearray(cache([('lib.so', str(self.alias), hwcap)]))
        name_offset = len(raw)
        if hwcaps:
            raw.extend(b'x86-64-v3\0')
            fields = list(review.HEADER.unpack_from(raw))
            fields[2] += len(b'x86-64-v3\0')
            review.HEADER.pack_into(raw, 0, *fields)
        raw.extend(bytes((-len(raw)) % 4))
        ext = len(raw)
        fields = list(review.HEADER.unpack_from(raw))
        fields[5] = ext
        review.HEADER.pack_into(raw, 0, *fields)
        count = 2 if hwcaps else 1
        payload = ext + review.EXT_HEADER.size + count * review.EXT_SECTION.size
        generator = b'ldconfig test'
        raw.extend(review.EXT_HEADER.pack(review.EXT_MAGIC, count))
        raw.extend(review.EXT_SECTION.pack(0, 0, payload + (4 if hwcaps else 0), len(generator)))
        if hwcaps:
            raw.extend(review.EXT_SECTION.pack(1, 0, payload, 4))
            raw.extend(struct.pack('<I', name_offset))
        raw.extend(generator)
        return bytes(raw)

    def test_generator_extension(self):
        self.assertIn('lib.so', review.parse_cache(self.extended_cache()))

    def test_valid_hwcaps_extension(self):
        self.assertIn('lib.so', review.parse_cache(self.extended_cache(hwcaps=True)))

    def test_invalid_extension_magic_and_count(self):
        for field, value in ((0, 0), (1, 3)):
            raw = bytearray(self.extended_cache())
            offset = review.HEADER.unpack_from(raw)[5]
            raw[offset + 4*field:offset + 4*field + 4] = value.to_bytes(4, 'little')
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, 'directory'):
                review.parse_cache(bytes(raw))

    def test_invalid_extension_section(self):
        for field, value in ((0, 9), (1, 1), (2, 0), (3, 0xffffffff)):
            raw = bytearray(self.extended_cache())
            offset = review.HEADER.unpack_from(raw)[5] + review.EXT_HEADER.size + 4*field
            raw[offset:offset + 4] = value.to_bytes(4, 'little')
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, 'section'):
                review.parse_cache(bytes(raw))

    def test_duplicate_and_overlapping_extensions(self):
        for field in (0, 2):
            raw = bytearray(self.extended_cache(hwcaps=True))
            first = review.HEADER.unpack_from(raw)[5] + review.EXT_HEADER.size
            second = first + review.EXT_SECTION.size
            raw[second + 4*field:second + 4*field + 4] = raw[first + 4*field:first + 4*field + 4]
            with self.subTest(field=field), self.assertRaises(ValueError):
                review.parse_cache(bytes(raw))

    def test_invalid_hwcaps_reference(self):
        for raw in (cache([('lib.so', str(self.alias), 1 << 62)]),
                    self.extended_cache(hwcap=(1 << 62) | 1, hwcaps=True)):
            with self.assertRaisesRegex(ValueError, 'hwcaps reference'):
                review.parse_cache(raw)

    def test_invalid_hwcaps_string_index(self):
        raw = bytearray(self.extended_cache(hwcaps=True))
        second = review.HEADER.unpack_from(raw)[5] + review.EXT_HEADER.size + review.EXT_SECTION.size
        _, _, offset, _ = review.EXT_SECTION.unpack_from(raw, second)
        raw[offset:offset + 4] = bytes(4)
        with self.assertRaisesRegex(ValueError, 'string offset'):
            review.parse_cache(bytes(raw))

    def test_extension_trailing_data(self):
        with self.assertRaisesRegex(ValueError, 'trailing data'):
            review.parse_cache(self.extended_cache() + b'x')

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

    def ordered_cache(self, names):
        return review.parse_cache(cache([(name, str(self.alias), 0) for name in names]))

    def test_descending_numeric_name_order(self):
        names = ['libz.so.10', 'libz.so.9', 'libz.so.2', 'libz.so', 'liba.so']
        self.assertEqual(list(self.ordered_cache(names)), names)

    def test_lexical_order_is_not_numeric_order(self):
        with self.assertRaisesRegex(ValueError, 'lookup order'):
            self.ordered_cache(['libz.so.9', 'libz.so.10'])

    def test_noncontiguous_duplicate_name(self):
        with self.assertRaisesRegex(ValueError, 'lookup order'):
            self.ordered_cache(['libz.so', 'liba.so', 'libz.so'])

    def test_numeric_equivalent_different_spellings(self):
        with self.assertRaisesRegex(ValueError, 'ambiguous numeric'):
            self.ordered_cache(['libz.so.1', 'libz.so.01'])

    def test_numeric_component_bound(self):
        self.ordered_cache(['libz.so.2147483647'])
        for name in ('libz.so.2147483648', 'libz.so.99999999999999999999'):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'numeric component'):
                self.ordered_cache([name])

    def test_digit_sorts_above_non_digit(self):
        self.ordered_cache(['libz9.so', 'libzz.so'])
        with self.assertRaisesRegex(ValueError, 'lookup order'):
            self.ordered_cache(['libzz.so', 'libz9.so'])

    def test_exact_duplicate_names_allowed(self):
        self.assertEqual(len(self.ordered_cache(['libz.so', 'libz.so'])['libz.so']), 2)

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
