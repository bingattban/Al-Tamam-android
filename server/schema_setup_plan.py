"""Offline, read-only inventory of the reviewed cloud foundation sources.

Not a migration runner: no database credentials, CLI, network or deployment.
Update the pinned hashes only after reviewing intentional SQL changes and
rerunning the full isolated database acceptance suite. A hash is not a signature.
"""
import hashlib
import json
from pathlib import Path
import stat
import sys
from dataclasses import dataclass

SOURCE = Path(__file__).resolve().parent
# Dependency order is deliberate, not alphabetical. Each row pins the schema
# and its isolated test fixture separately; fixtures must never be deployed.
LOCK = (
    ('',
     'b19f895fa5584442106075b5cd8a1494589355f0114c709a110e39caccf18bc4',
     'd05f6355fbfef9ef6d9a41d53327b8e4f8937bf1ec150a139586a493bff561ca'),
    ('_history',
     '40a31d90d270b94544091f4906bcedda5753380ecf86890a5e6a5ef6fc31e173',
     '1204330f1c3148353bc2242cf9341019819e0d954e2e00b4119d827b327d7d1f'),
    ('_sync',
     '8dd742edca7756c51cd03c6a2d45fe36295cb8b723c37af10d30a1f1fad34df5',
     '14653133412af6cde21080903b0da5cd0d842f8ec036cdbbf823ded4590436de'),
    ('_grant_sync',
     'bff44c929c609863241f7c4d1e92beac1bebea2e08b03fd97557c4286e1a62c2',
     'a322e05dbb39598b1fd79cf637bde32ec2b08b27b049c9898c464d80301e79df'),
    ('_correction_sync',
     '15b2557bdbb148e6c4f9b90d3f0a3989ec87b3f00215aafdea0076eee48f25c6',
     '4b3eb3f26317db80915a4b78f1415da73b15341091c7a022af1faefe818c6121'),
    ('_rollover_sync',
     '3581a00c4a7b976d1c1f776e57ba0e6f13820797cd527a1a33913dea6cc13865',
     '426c0677e3e09fcddbd54f948ed225d7507b7b37552edcde0aa1bc45da81eb61'),
    ('_pending_resolution',
     'ff3d32c3c11b6d79d52f355b042c8a7a88f834b8f9e11b2b6b181a2188f8e9d9',
     '9934b127449dbd088ab01652fc0bde79e7e3e30df4c2207b583e955447fc9556'),
    ('_access_gate',
     'cc8ae2cd13769bc2d42cdfa37b83b33132fc288b0f403c09d019becf76787385',
     'ef0900228b540c1c1bb6c93c155222fd849337e0a7cbf8af566d2cb708b638b5'),
    ('_session_dispatch',
     '6a64be3f7a5663b436a23e262ad6896d396de35f25b99ba77590bd5d5cef4f45',
     'b6cc7d300a93dc79add5914474b7476ba6a1471a589bb7f067075e2222a232ab'),
    ('_reminder_notes',
     'dbe24dfab4e65c7256b3b46647f41c90e5d5d699c0004b26ee0212f5aa3c6daf',
     '30f00ae572905041c966ae26280a30f69c1537e0be1ad6549a6a5b77f770f488'),
    ('_edit_conflict',
     '267ba19a9670e57020c7b3256ab960562c25e99bd91e81c656d0b130a6f63f40',
     'f88274dc97a6dcc5a2cc157f523ffb595800c9a1b8d014e4d010c731b9081ee3'),
)
SUFFIXES = tuple(row[0] for row in LOCK)


@dataclass(frozen=True)
class SourceFile:
    name: str
    sha256: str
    content: bytes


def checked_file(directory, name, expected):
    path = directory / name
    if not stat.S_ISREG(path.lstat().st_mode):
        raise RuntimeError(f'Not a regular SQL source: {name}')
    content = path.read_bytes()
    if hashlib.sha256(content).hexdigest() != expected:
        raise RuntimeError(f'SQL source differs from reviewed baseline: {name}')
    return SourceFile(name, expected, content)


def verify_plan(directory=SOURCE):
    """Return immutable, verified schema/fixture pairs in dependency order."""
    directory = Path(directory)
    if not stat.S_ISDIR(directory.lstat().st_mode):
        raise RuntimeError('SQL source directory must be a real directory')
    for prefix in ('schema', 'test_schema'):
        expected = {f'{prefix}{suffix}.sql' for suffix in SUFFIXES}
        actual = {p.name for p in directory.glob(prefix + '*.sql')}
        if actual != expected:
            raise RuntimeError(f'Unexpected {prefix} SQL inventory')
    return tuple((checked_file(directory, f'schema{suffix}.sql', schema_hash),
                  checked_file(directory, f'test_schema{suffix}.sql', fixture_hash))
                 for suffix, schema_hash, fixture_hash in LOCK)


def review_manifest(plan):
    return {
        'mode': 'offline-review-only',
        'target': 'disposable-empty-test-database-only',
        'deployment_authorized': False,
        'schema': [{'order': i, 'file': schema.name, 'sha256': schema.sha256}
                   for i, (schema, _) in enumerate(plan, 1)],
        'fixtures_never_deploy': [{'file': fixture.name, 'sha256': fixture.sha256}
                                  for _, fixture in plan],
    }


def main():
    if len(sys.argv) != 1:
        print('Usage: python3 server/schema_setup_plan.py (offline review only)', file=sys.stderr)
        return 2
    try:
        plan = verify_plan()
    except (OSError, RuntimeError) as exc:
        print(f'Schema review failed: {exc}', file=sys.stderr)
        return 1
    print(json.dumps(review_manifest(plan), indent=2))
    return 0


if __name__ == '__main__':
    sys.exit(main())
