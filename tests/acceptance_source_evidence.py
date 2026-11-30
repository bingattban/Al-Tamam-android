#!/usr/bin/env python3
"""Bind local acceptance logs to a deterministic source inventory, not authorization.

Only project inputs are hashed; local SDK settings, caches, generated APKs and
credentials are deliberately not collected. This is not a signed attestation.
"""
import hashlib
import json
import os
from pathlib import Path
import stat
import sys

ROOT = Path(__file__).resolve().parents[1]
FILES = ('.gitignore', 'README.md', 'DEVELOPMENT_HISTORY.txt', 'build.gradle.kts',
         'settings.gradle.kts', 'gradle.properties', 'gradlew', 'release.properties.example',
         'app/.gitignore', 'app/build.gradle.kts', 'app/proguard-rules.pro')
DIRECTORIES = ('.github', 'app/src', 'gradle', 'icon-assets', 'server', 'tests', 'tools')
FORBIDDEN_SUFFIXES = {'.key', '.pem', '.p12', '.pfx', '.jks', '.keystore', '.db', '.sqlite', '.sqlite3', '.apk', '.zip'}


def source_inventory(root):
    root = Path(root)
    rows = []
    def visit(path):
        relative = path.relative_to(root).as_posix()
        mode = path.lstat().st_mode
        if stat.S_ISLNK(mode):
            raise ValueError('symbolic link in source inventory')
        if stat.S_ISDIR(mode):
            if path.name == '__pycache__':
                return
            for entry in sorted(path.iterdir(), key=lambda p: p.name):
                visit(entry)
            return
        if not stat.S_ISREG(mode):
            raise ValueError('nonregular source input')
        if path.name in ('release.properties', 'local.properties', 'google-services.json') or path.name.startswith('.env') or path.suffix.lower() in FORBIDDEN_SUFFIXES:
            raise ValueError('private or generated input in source inventory')
        if path.suffix == '.pyc':
            return
        digest = hashlib.sha256()
        size = 0
        with path.open('rb') as f:
            before = os.fstat(f.fileno())
            for block in iter(lambda: f.read(1024 * 1024), b''):
                digest.update(block)
                size += len(block)
            after = os.fstat(f.fileno())
        if (before.st_dev, before.st_ino, before.st_size, before.st_mtime_ns, before.st_ctime_ns) != (after.st_dev, after.st_ino, after.st_size, after.st_mtime_ns, after.st_ctime_ns) or size != before.st_size:
            raise ValueError('source changed while hashing')
        rows.append({'path': relative, 'size': size, 'sha256': digest.hexdigest()})
    for relative in FILES + DIRECTORIES:
        path = root / relative
        # Also reject symlinks in intermediate components (e.g. app/).
        for parent in path.parents:
            if parent == root:
                break
            if parent.is_symlink():
                raise ValueError('symbolic link in source directory')
        if relative in FILES and not path.is_file():
            raise ValueError('required source file missing')
        if relative in DIRECTORIES and not path.is_dir():
            raise ValueError('required source directory missing')
        visit(path)
    rows.sort(key=lambda row: row['path'])
    return (json.dumps({'format': 'altamam-acceptance-source-v1', 'files': rows}, ensure_ascii=True,
                       sort_keys=True, separators=(',', ':')) + '\n').encode('ascii')


def main():
    if len(sys.argv) != 3 or sys.argv[1] not in ('capture', 'verify'):
        return 2
    try:
        manifest = Path(sys.argv[2])
        contents = source_inventory(ROOT)
        if sys.argv[1] == 'capture':
            with manifest.open('xb') as f:
                f.write(contents)
        elif manifest.is_symlink() or manifest.read_bytes() != contents:
            raise ValueError('source inventory changed')
        print('Source inventory SHA-256: ' + hashlib.sha256(contents).hexdigest())
        return 0
    except (OSError, ValueError):
        print('FAIL: acceptance source inventory missing, unsafe or changed', file=sys.stderr)
        return 1


if __name__ == '__main__':
    sys.exit(main())
