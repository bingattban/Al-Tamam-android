"""Phase 132: offline consistency review; never authorizes production."""
import json
from pathlib import Path
from migration_destination_contract import COLUMNS
from migration_destination_read import require
from migration_destination_write import parse_plan, unique_pairs


def audit_report(raw, pinned_sha256, report):
    plan = parse_plan(raw, pinned_sha256)
    require(type(report) is dict and report.keys() == {
        'mode', 'counts', 'write_authorized', 'committed', 'plan_sha256',
        'readback_verified', 'rollback_verified', 'attempts',
    })
    require(report['mode'] == 'rollback-only-rehearsal' and
            report['plan_sha256'] == pinned_sha256 and
            report['write_authorized'] is False and report['committed'] is False and
            report['readback_verified'] is True and report['rollback_verified'] is True)
    require(type(report['attempts']) is int and 1 <= report['attempts'] <= 3)
    counts = report['counts']
    require(type(counts) is dict and counts.keys() == COLUMNS.keys())
    require(all(type(counts[t]) is int and counts[t] == len(plan['tables'][t]) for t in COLUMNS))
    return {'mode': 'offline-rehearsal-report-review', 'plan_sha256': pinned_sha256,
            'table_count': len(COLUMNS), 'row_count': sum(counts.values()),
            'attempts': report['attempts'], 'report_consistent': True,
            'independently_authenticated': False, 'phase_closed': False,
            'write_authorized': False, 'deployment_authorized': False}


def main():
    import argparse
    import sys
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--plan', type=Path, required=True)
    parser.add_argument('--sha256', required=True)
    parser.add_argument('--report', type=Path, required=True)
    args = parser.parse_args()
    try:
        with args.plan.open('rb') as f:
            raw = f.read(96*1024*1024+1)
        with args.report.open('rb') as f:
            data = f.read(64*1024+1)
        require(0 < len(data) <= 64*1024)
        report = json.loads(data, object_pairs_hook=unique_pairs)
        print(json.dumps(audit_report(raw, args.sha256, report), sort_keys=True))
        return 0
    except Exception:
        print('FAIL: rehearsal report rejected', file=sys.stderr)
        return 2


if __name__ == '__main__':
    raise SystemExit(main())
