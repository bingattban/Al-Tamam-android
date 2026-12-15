"""Offline review of operator-reported, synthetic-account phone observations.

This validates a redacted checklist, not the authenticity of observations,
a device, APK signature, remote revocation, or production readiness.
"""
import argparse
import json
from pathlib import Path
import re
import sys

ROLES = ("super_admin", "admin", "supervisor")
CASES = (
    "login", "refresh", "revalidate", "scope", "roster", "daily", "logout",
    "offline_login_denied", "network_loss", "network_switch", "background_clear",
    "expiry", "cancel_login", "cancel_refresh", "cancel_read",
    "late_reply_discarded", "role_mismatch", "membership_disabled",
    "day_rollover_idle", "day_rollover_inflight",
)
STATES = ("pass", "fail", "not_run")
MAX_BYTES = 16384


def exact_keys(value, keys):
    if type(value) is not dict or set(value) != set(keys):
        raise ValueError("unexpected or missing checklist fields")


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("duplicate checklist key")
        result[key] = value
    return result


def review(raw, expected_source, expected_apk_digest):
    if (not re.fullmatch(r"[0-9a-f]{40}", expected_source)
            or not re.fullmatch(r"[0-9a-f]{64}", expected_apk_digest)):
        raise ValueError("invalid independent expected identity")
    if type(raw) is not bytes or not 0 < len(raw) <= MAX_BYTES:
        raise ValueError("invalid checklist size")
    report = json.loads(raw.decode("utf-8"), object_pairs_hook=unique_object)
    exact_keys(report, ("schema", "source_commit", "apk_sha256", "roles"))
    if (report["schema"] != "cloud-pilot-phone-observations-v1"
            or report["source_commit"] != expected_source
            or report["apk_sha256"] != expected_apk_digest):
        raise ValueError("checklist identity mismatch")
    exact_keys(report["roles"], ROLES)
    counts = {state: 0 for state in STATES}
    incomplete = []
    for role in ROLES:
        observations = report["roles"][role]
        exact_keys(observations, CASES)
        for case in CASES:
            state = observations[case]
            if type(state) is not str or state not in STATES:
                raise ValueError("invalid observation state")
            counts[state] += 1
            if state != "pass":
                incomplete.append({"role": role, "case": case, "state": state})
    return {
        "status": "operator_report_complete" if not incomplete else "operator_report_incomplete",
        "counts": counts, "incomplete": incomplete,
        "independent_evidence_verified": False,
        "field_approved": False,
    }


def template(source, apk_digest):
    # Validate caller-supplied identity with the same strict reviewer.
    report = {"schema": "cloud-pilot-phone-observations-v1", "source_commit": source,
              "apk_sha256": apk_digest,
              "roles": {role: {case: "not_run" for case in CASES} for role in ROLES}}
    review(json.dumps(report).encode("utf-8"), source, apk_digest)
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--expected-source", required=True)
    parser.add_argument("--expected-apk-sha256", required=True)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--template", action="store_true")
    group.add_argument("--report", type=Path)
    args = parser.parse_args(argv)
    try:
        if args.template:
            result = template(args.expected_source, args.expected_apk_sha256)
        else:
            with args.report.open("rb") as stream:
                result = review(stream.read(MAX_BYTES + 1), args.expected_source, args.expected_apk_sha256)
    except (ValueError, OSError, RecursionError):
        # Never echo untrusted report contents, filenames or credentials.
        print("Invalid phone checklist or expected identity.", file=sys.stderr)
        return 2
    print(json.dumps(result, sort_keys=True, indent=2))
    if args.template:
        return 0
    return 0 if result["status"] == "operator_report_complete" else 1


if __name__ == "__main__":
    raise SystemExit(main())
