"""Explicit staging database preflight; never starts a listener or deploys."""
import argparse
from pathlib import Path
import sys

# Support the reviewed isolated interpreter invocation (-I).
sys.path.insert(0, str(Path(__file__).resolve().parent))

from cloud_pilot_bootstrap import load_local, read_approval, password_provider
from cloud_pilot_connection import PilotConnectionFactory
from cloud_pilot_launch import check_launch
from cloud_pilot_plan import require, check_environment
from pilot_startup_review import review_connection


def verify(directory, project_ref, *, connector_provider):
    # No import of the live driver or network access before local checks.
    check_launch(directory, project_ref)
    check_environment()
    config, plan, _context = load_local(directory)
    require(config['project_ref'] == project_ref)
    approval = read_approval(directory, config)
    factory = PilotConnectionFactory(
        trusted_project_ref=project_ref,
        state_directory=directory,
        ca_sha256=plan['ca_sha256'],
        password_provider=password_provider(directory),
        connector=connector_provider(),
    )
    # Existing gate checks TLS and role, then exact privileges and catalog
    # in a read-only transaction; it rolls back and closes the connection.
    review_connection(factory, approval=approval, project_ref=project_ref)


def live_connector():
    import psycopg
    return psycopg.connect


def main(argv=None, *, connector_provider=live_connector):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--staging-project-ref', required=True)
    parser.add_argument('--private-directory', required=True)
    parser.add_argument('--confirm-live-read-only', action='store_true', required=True)
    args = parser.parse_args(argv)
    try:
        verify(args.private_directory, args.staging_project_ref,
               connector_provider=connector_provider)
    except Exception:
        print('PILOT_DATABASE_PREFLIGHT_REJECTED')
        return 1
    print('PILOT_DATABASE_PREFLIGHT_MATCH; AUTH_ANDROID_AND_DEPLOYMENT_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
