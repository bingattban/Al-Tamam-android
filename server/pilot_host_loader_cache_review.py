"""Offline glibc 1.1 cache entry comparison, not dynamic loader emulation."""
import argparse
import hashlib
import hmac
import os
from pathlib import Path
import re
import stat
import struct

import pilot_host_elf_direct_dependencies as direct
import pilot_host_elf_library_graph as graph
import pilot_host_external_preflight as preflight
import pilot_host_installed_files as installed
import pilot_host_interpreter_entrypoints as interpreter
import pilot_host_loader_review as loader
import pilot_host_loader_config_review as config
import pilot_host_native_mappings as mappings
from pilot_host_wheelhouse_review import fingerprint

# File layout reference: glibc sysdeps/generic/dl-cache.h.
HEADER = struct.Struct('<20sIIB3sI3I')
ENTRY = struct.Struct('<iIIIQ')
MAGIC = b'glibc-ld.so.cache1.1'
MAX_ENTRIES = 65536
EXT_HEADER = struct.Struct('<II')
EXT_SECTION = struct.Struct('<IIII')
EXT_MAGIC = (-358342284) & 0xffffffff
MAX_HWCAPS = 1024
# Strict native ELF64 glibc cache IDs, from sysdeps/generic/ldconfig.h.
CACHE_ABI_FLAGS = {62: 0x0303, 183: 0x0A03}
NAME_PARTS = re.compile(r'[0-9]+|[^0-9]')


def inspect_extensions(data, extension, string_end, read_string):
    """Validate known extension structure; do not evaluate CPU preferences."""
    if not extension:
        return 0
    if any(data[string_end:extension]) or extension - string_end > 3:
        raise ValueError('invalid cache extension padding')
    magic, count = EXT_HEADER.unpack_from(data, extension)
    table_end = extension + EXT_HEADER.size + count * EXT_SECTION.size
    if magic != EXT_MAGIC or not 1 <= count <= 2 or table_end > len(data):
        raise ValueError('invalid cache extension directory')
    sections = {}
    for tag, flags, offset, size in EXT_SECTION.iter_unpack(
            data[extension + EXT_HEADER.size:table_end]):
        if (tag not in (0, 1) or tag in sections or flags or not size or
                offset < table_end or offset + size > len(data)):
            raise ValueError('invalid cache extension section')
        sections[tag] = (offset, size)
    cursor = table_end
    for offset, size in sorted(sections.values()):
        if offset != cursor:
            raise ValueError('cache extension gap or overlap')
        cursor += size
    if cursor != len(data):
        raise ValueError('unexpected cache extension trailing data')
    if 0 in sections:
        offset, size = sections[0]
        if size > 4096 or any(b < 32 or b > 126 for b in data[offset:offset + size]):
            raise ValueError('invalid cache generator metadata')
    if 1 not in sections:
        return 0
    offset, size = sections[1]
    if offset % 4 or size % 4 or size // 4 > MAX_HWCAPS:
        raise ValueError('invalid cache hwcaps section')
    names = [read_string(index) for (index,) in
             struct.iter_unpack('<I', data[offset:offset + size])]
    if (any(not name or name in ('.', '..') or
            any(c not in 'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-.'
                for c in name) for name in names) or names != sorted(set(names))):
        raise ValueError('invalid cache hwcaps names')
    return len(names)


def library_order_key(name):
    """Bounded ASCII natural order used by glibc cache name lookup.

    Digits sort above non-digits and consecutive digits compare numerically.
    Refuse integer runs that cannot be represented by a signed C int.
    """
    result = []
    for part in NAME_PARTS.findall(name):
        if '0' <= part[0] <= '9':
            significant = part.lstrip('0') or '0'
            if len(significant) > 10 or int(significant) > 2147483647:
                raise ValueError('cache name numeric component exceeds limit')
            result.append((1, int(significant)))
        else:
            result.append((0, ord(part)))
    return tuple(result)


def parse_cache(data):
    if type(data) is not bytes or not HEADER.size <= len(data) <= config.MAX_CACHE:
        raise ValueError('invalid cache size')
    magic, count, strings, flags, pad, extension, *reserved = HEADER.unpack_from(data)
    if (magic != MAGIC or flags != 2 or pad != bytes(3) or any(reserved) or
            not 0 < count <= MAX_ENTRIES):
        raise ValueError('unsupported cache header')
    start = HEADER.size + count * ENTRY.size
    end = start + strings
    if not start < end <= len(data):
        raise ValueError('invalid cache string range')
    if extension:
        if extension % 4 or not end <= extension <= len(data) - 8:
            raise ValueError('invalid cache extension offset')
    elif end != len(data):
        raise ValueError('unexpected cache trailing data')

    def string(offset):
        if not start <= offset < end:
            raise ValueError('cache string offset outside table')
        stop = data.find(b'\0', offset, min(end, offset + 1025))
        if stop < 0:
            raise ValueError('unterminated cache string')
        return data[offset:stop].decode('ascii')

    hwcaps_count = inspect_extensions(data, extension, end, string)
    rows = {}
    previous_key = None
    previous_name = None
    for flag, key, value, osversion, hwcap in ENTRY.iter_unpack(data[HEADER.size:start]):
        # A recognized extension reference has bit 62 and optional ISA bits
        # 32..41 set; its lower 32 bits index the hwcaps section.
        if hwcap & (1 << 62):
            if hwcap & ~((1 << 62) | ((1 << 42) - 1)) or (hwcap & 0xffffffff) >= hwcaps_count:
                raise ValueError('invalid cache hwcaps reference')
        name, path = string(key), string(value)
        if not direct.library_name(name) or not mappings.canonical_path(path):
            raise ValueError('invalid cache name or path')
        order_key = library_order_key(name)
        if previous_key is not None:
            if order_key > previous_key:
                raise ValueError('cache names out of descending lookup order')
            if order_key == previous_key and name != previous_name:
                raise ValueError('ambiguous numeric cache names')
        previous_key, previous_name = order_key, name
        rows.setdefault(name, []).append((path, flag, osversion, hwcap))
    return rows


def required_targets(edges):
    result = {}
    for links in edges.values():
        for name, path in links:
            if name in result and result[name] != path:
                raise ValueError('conflicting approved cache targets')
            result[name] = path
    return result


def inspect_targets(rows, targets, venv):
    result = {}
    for name, expected in sorted(targets.items()):
        candidates = rows.get(name, [])
        if not candidates:
            raise ValueError('required cache name missing')
        for path, flags, osversion, hwcap in candidates:
            # This conservative profile does not select ABI/hwcaps variants.
            if hwcap or osversion or flags <= 0:
                raise ValueError('unsupported required cache variant')
            if Path(path).is_relative_to(venv):
                raise ValueError('cache alias inside candidate venv')
            alias = Path(path)
            before = alias.lstat()
            if (not (stat.S_ISLNK(before.st_mode) or stat.S_ISREG(before.st_mode)) or
                    str(alias.resolve(strict=True)) != expected):
                raise ValueError('approved cache target mismatch')
            target = Path(expected).lstat()
            if not stat.S_ISREG(target.st_mode) or target.st_nlink != 1:
                raise ValueError('invalid cache target file')
            if fingerprint(alias.lstat()) != fingerprint(before):
                raise ValueError('cache alias changed')
            result[(name, path)] = (fingerprint(before), fingerprint(target))
    return result


def inspect_abi(rows, targets, aliases):
    """Compare all required entries to the exact native ELF64 cache ID."""
    for name, expected in sorted(targets.items()):
        for path, flags, _, _ in rows[name]:
            machine = graph.machine(expected, aliases[(name, path)][1], executable=False)
            if CACHE_ABI_FLAGS.get(machine) != flags:
                raise ValueError('required cache ABI flag mismatch')


def read_cache(path, expected, observed):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
    try:
        info = os.fstat(fd)
        if (fingerprint(info) != observed or not stat.S_ISREG(info.st_mode) or
                info.st_size != expected['size'] or not 0 < info.st_size <= config.MAX_CACHE):
            raise ValueError('cache identity or size mismatch')
        with os.fdopen(fd, 'rb', closefd=False) as stream:
            data = stream.read(config.MAX_CACHE + 1)
        if (len(data) != info.st_size or
                not hmac.compare_digest(hashlib.sha256(data).hexdigest(), expected['sha256']) or
                fingerprint(os.fstat(fd)) != observed or fingerprint(path.lstat()) != observed):
            raise ValueError('cache digest or identity mismatch')
        return data
    finally:
        os.close(fd)


def verify(*, config_review_approval, config_review_sha256, **prior):
    venv = prior['venv']
    if not mappings.canonical_path(venv):
        raise ValueError('canonical candidate venv required')
    prefix = Path(venv)
    if prefix != prefix.resolve(strict=True) or not prefix.is_dir():
        raise ValueError('canonical candidate venv required')
    preflight.external_context(prefix)
    approved = interpreter.load_approval(prior['interpreter_approval'], prior['interpreter_sha256'],
                                         venv, prior['config_sha256'], prior['expected_sha256'])
    loaders = loader.load_approval(prior['loader_approval'], prior['loader_sha256'], venv,
                                   prior['stdlib_sha256'], approved['files'])
    roots = {**approved['files'], **loaders['loaders']}
    needed = direct.load_approval(prior['direct_approval'], prior['direct_sha256'],
                                  venv, prior['loader_sha256'], roots)
    doc = graph.load_approval(prior['graph_approval'], prior['graph_sha256'], venv,
                              prior['direct_sha256'], roots, approved['files'], needed)
    cfg = config.load_approval(config_review_approval, config_review_sha256, venv,
                               prior['graph_sha256'])
    etc = Path('/etc')
    observed = config.config_snapshot(etc, cfg['files'])
    rows = parse_cache(read_cache(etc / 'ld.so.cache', cfg['files']['ld.so.cache'],
                                  observed[1]['ld.so.cache']))
    targets = required_targets(doc['edges'])
    aliases = inspect_targets(rows, targets, venv)
    inspect_abi(rows, targets, aliases)
    count = config.verify(config_review_approval=config_review_approval,
                          config_review_sha256=config_review_sha256, **prior)
    if (config.config_snapshot(etc, cfg['files']) != observed or
            inspect_targets(rows, targets, venv) != aliases):
        raise ValueError('cache inventory changed during prior review')
    inspect_abi(rows, targets, aliases)
    return count


def main(argv=None):
    parser = argparse.ArgumentParser(description='Offline glibc cache entry review; no deployment')
    for name in ('venv', 'config-sha256', 'approval', 'expected-sha256', 'mappings-sha256',
                 'interpreter-approval', 'interpreter-sha256', 'stdlib-approval', 'stdlib-sha256',
                 'loader-approval', 'loader-sha256', 'direct-approval', 'direct-sha256',
                 'graph-approval', 'graph-sha256', 'config-review-approval', 'config-review-sha256'):
        parser.add_argument('--' + name, required=True)
    args = vars(parser.parse_args(argv))
    try:
        for name in ('approval', 'interpreter_approval', 'stdlib_approval', 'loader_approval',
                     'direct_approval', 'graph_approval', 'config_review_approval'):
            args[name] = installed.read_manifest(args[name])
        verify(**args)
    except Exception:
        print('PILOT_LOADER_CACHE_REJECTED')
        return 1
    print('PILOT_LOADER_CACHE_MATCH; ACTUAL_LOADER_SELECTION_AND_DEPLOYMENT_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
