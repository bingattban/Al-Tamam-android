"""Compare independently approved platform metadata to a trusted real host.

Run from reviewed source with independently trusted CPython and packaging on
the actual pilot host, not from a candidate wheel or untrusted venv.
This is not a native library, installed-package or operational acceptance test.
"""
import argparse
from datetime import datetime, timezone

from pilot_host_dependency_review import read_approval
import pilot_host_dependency_closure as closure
import pilot_host_wheel_target_review as target
import pilot_host_vulnerability_evidence as vulnerability


def snapshot():
    from packaging.markers import default_environment
    from packaging.tags import sys_tags

    env = default_environment()
    tags = set()
    for tag in sys_tags():
        tags.add(str(tag))
        if len(tags) > target.MAX_TAGS:
            raise ValueError('host tag budget exceeded')
    return env, sorted(tags)


def compare(approved_closure, approved_target, observed):
    environment, tags = observed
    if environment != approved_closure['environment']:
        raise ValueError('actual host marker environment mismatch')
    if tags != approved_target['tags']:
        raise ValueError('actual host compatibility tags mismatch')


def verify(path, *, wheel_approval, wheel_sha256, target_approval, target_sha256,
           closure_approval, closure_sha256, report, report_sha256, now):
    expected_target = target.parse_target(target_approval, target_sha256)
    expected_closure = closure.load_review(closure_approval, closure_sha256)
    compare(expected_closure, expected_target, snapshot())
    # Preserve the whole prior offline chain. A platform match alone is insufficient.
    return vulnerability.verify(path, wheel_approval=wheel_approval,
                                wheel_sha256=wheel_sha256,
                                target_approval=target_approval,
                                target_sha256=target_sha256,
                                closure_approval=closure_approval,
                                closure_sha256=closure_sha256,
                                report=report, report_sha256=report_sha256, now=now)


def main(argv=None):
    parser = argparse.ArgumentParser(description='Actual pilot host platform comparison; no installation')
    parser.add_argument('--wheelhouse', required=True)
    for name in ('wheel', 'target', 'closure'):
        parser.add_argument('--'+name+'-approval', required=True)
        parser.add_argument('--'+name+'-sha256', required=True)
    parser.add_argument('--report', required=True)
    parser.add_argument('--report-sha256', required=True)
    args = parser.parse_args(argv)
    try:
        verify(args.wheelhouse, wheel_approval=read_approval(args.wheel_approval),
               wheel_sha256=args.wheel_sha256, target_approval=read_approval(args.target_approval),
               target_sha256=args.target_sha256, closure_approval=read_approval(args.closure_approval),
               closure_sha256=args.closure_sha256, report=read_approval(args.report),
               report_sha256=args.report_sha256, now=datetime.now(timezone.utc))
    except Exception:
        print('PILOT_HOST_PLATFORM_REJECTED')
        return 1
    print('PILOT_HOST_PLATFORM_MATCH; NATIVE_LIBRARIES_INSTALLATION_AND_DEPLOYMENT_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
