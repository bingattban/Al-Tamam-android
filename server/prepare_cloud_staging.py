"""Prepare reviewed SQL for manual staging review; optionally probe public Auth keys.

No credentials, SQL execution, user login, database writes or rollout authority.
The caller must independently identify a dedicated synthetic-data staging project.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sys

from schema_setup_plan import SOURCE, verify_plan

ROOT = SOURCE.parent


def prepare(output, *, source=SOURCE):
    plan = verify_plan(source)
    target = Path(output)
    # Only a fresh directory outside the source tree; never replace existing files.
    if not target.is_absolute() or target.name in ('', '.', '..'):
        raise ValueError('absolute fresh output directory required')
    parent = target.parent.resolve(strict=True)
    target = parent / target.name
    repo = Path(source).resolve().parent
    if target == repo or repo in target.parents:
        raise ValueError('output must be outside source tree')
    target.mkdir(mode=0o700, exist_ok=False)
    try:
        files = []
        for order, (schema, _) in enumerate(plan, 1):
            name = f'{order:02d}_{schema.name}'
            path = target / name
            with path.open('xb') as stream:
                stream.write(schema.content)
            path.chmod(0o600)
            if hashlib.sha256(path.read_bytes()).hexdigest() != schema.sha256:
                raise ValueError('export integrity failure')
            files.append({'order': order, 'file': name, 'sha256': schema.sha256})
        manifest = {'format': 'altamam-reviewed-staging-sql-v1', 'files': files,
                    'deployment_authorized': False, 'fixtures_exported': False}
        manifest_path = target / 'manifest.json'
        with manifest_path.open('x', encoding='utf-8') as stream:
            json.dump(manifest, stream, indent=2)
            stream.write('\n')
        manifest_path.chmod(0o600)
        return manifest
    except BaseException:
        # Only the directory created by this invocation is removed.
        shutil.rmtree(target)
        raise


def probe_auth_keys(project_ref, *, source_factory=None):
    if type(project_ref) is not str or not re.fullmatch(r'[a-z0-9]{20}', project_ref):
        raise ValueError('invalid hosted project reference')
    # Lazy imports keep offline export independent of PyJWT and cryptography.
    from jwks_https import HttpsJwksSource
    from jwt_verifier import RotatingJwtVerifier
    issuer = f'https://{project_ref}.supabase.co/auth/v1'
    factory = HttpsJwksSource if source_factory is None else source_factory
    verifier = RotatingJwtVerifier(issuer)
    verifier.refresh(factory(issuer, timeout_seconds=8))
    # Successful refresh verifies all published keys against the actual gateway
    # contract. It does not prove which key signs a live session or validate Auth.
    return True


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True,
                        help='fresh absolute output directory outside source')
    parser.add_argument('--staging-project-ref',
                        help='optional, independently confirmed staging project; public HTTPS GET only')
    args = parser.parse_args(argv)
    try:
        # Verify before any network operation; export is not deployment.
        verify_plan()
        public_keys = None
        if args.staging_project_ref is not None:
            public_keys = probe_auth_keys(args.staging_project_ref)
        manifest = prepare(args.output)
    except Exception:
        # No remote response, project credentials or local path in logs.
        print('BLOCKED: staging preparation failed; check source, destination or public Auth keys.', file=sys.stderr)
        return 1
    print(json.dumps({'mode': 'staging-preparation-only', 'schema_count': len(manifest['files']),
                      'fixtures_exported': False, 'public_auth_keys_compatible': public_keys,
                      'cloud_ready': False, 'write_authorized': False,
                      'deployment_authorized': False}, indent=2))
    return 0


if __name__ == '__main__':
    sys.exit(main())
