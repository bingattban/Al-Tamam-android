"""Offline readiness inventory, not a deployment tool or authorization proof.

The open requirements are deliberately maintained in source. A successful local
review never authorizes a cloud rollout. No input credentials or remote target.
"""
import argparse
import json
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET

from schema_setup_plan import verify_plan
from migration_phase_acceptance import acceptance_inventory

ROOT = Path(__file__).resolve().parents[1]
CODE = Path('app/src/main/java/com/altamam/app')
CONFIG = CODE / 'security/CloudProvisioningPolicy.kt'
ANDROID_NAME = '{http://schemas.android.com/apk/res/android}name'
# These are unresolved engineering/acceptance requirements, not user-editable
# booleans. Remove only in a reviewed change with evidence of completed work.
OPEN_REQUIREMENTS = (
    ('android_transport', 'Live HTTPS transport, session lifecycle and network-loss integration'),
    ('cloud_repository', 'Cloud-authoritative reads and writes; no local login fallback'),
    ('account_administration', 'Account administration, reviewed supervisor scopes and real Auth hooks'),
    ('gateway_host', 'HTTP host, verified PostgreSQL connection factory and request deadlines'),
    ('database_privileges', 'Exact service-role grants and runtime privilege/RLS audit'),
    ('migration_coverage', 'Employee and grant-member periods and excluded attendance storage drafted; imported audit events and deletion markers drafted; original active attendance evidence storage drafted; runtime integration, import, reconciliation and live attendance/audit metadata remain open'),
    ('migration_execution', 'Offline V8 source extraction, deterministic UUID identity plan and logical content reconciliation and selected membership/attendance integration checks drafted; encrypted write-once approval commitment and partial historical and operational field previews drafted (30 target preview tables including generated month inventory; all 50 unresolved primary fields have separate exact-source evidence rules; live semantics remain unresolved; offline explicit Auth/scope, per-note author and historical-only choices drafted, durably bound to a reviewed offline plan commitment, but not authenticated); single-installation offline Android Keystore approval slot drafted with independent scope parameter and fail-closed missing-state handling; offline signed one-use independent reference challenge and read-only recovery classification drafted, with no remote authority or recovery mutation; offline signed root-ticket review and exact independently observed Auth/membership inventory comparison drafted, with no trusted authority or live readback; local independent SQLite reference registry prototype with terminal revocation and transactional single-use review tickets, with offline RSA wire-compatible signing adapter and transactional audit/ticket consumption, with optional external CAS anchor contract and key pin for newly provisioned v2 registries; no live authentication, durable independent anchor backend, production key provisioning or deployed authority; sealed operational gap inventory for grant, attendance and reminder provenance, with conservative pending-origin candidate reconstruction, exact local audit candidate matching and re-evaluation of surviving automatic rows using local rules and member periods, not trusted provenance or full resolution; offline exact review-document byte digest checks and signed root decision challenge bound to the documented plan and reference key, with offline source/decision/document commitment rebuild and independent key fingerprint check, with a host-only bounded JVM worker bridge and configured signer integration, plus read-only anchored backup recovery assessment, encrypted host-only bundle repository with externally pinned exact content, and explicit globally authorized recovery staging to a new path, single-host guarded cutover with independent route CAS contract and generation fencing, plus offline pinned key-file validation on each operation; no production route backend, distributed fencing, KMS, live issuer, independently provisioned production repository or proof of document truth; actual device key provisioning, independently trusted lineage, full field conversion, rollback protection, Auth mapping, administrative entry point, transactional import and independent PostgreSQL readback remain open'),
    ('schema_deployment', 'Reviewed migrations and isolated Supabase staging acceptance'),
    ('android_acceptance', 'Actual APK builds, instrumentation, dependency vulnerability and device checks'),
    ('operational_acceptance', 'Backup/restore, key revocation recovery, concurrency and load validation'),
)


# Explicitly reviewed, debug-only pilot overlay. This is not a blanket
# exemption for a directory or a production network authorization.
PILOT_MANIFEST = Path('app/src/cloudPilot/AndroidManifest.xml')
ANDROID = '{http://schemas.android.com/apk/res/android}'
TOOLS = '{http://schemas.android.com/tools}'


def reviewed_pilot_manifest(manifest):
    root = ET.parse(manifest).getroot()
    if root.tag != 'manifest' or root.attrib:
        return False
    permissions = [node for node in root.iter()
                   if node.tag.rsplit('}', 1)[-1].startswith('uses-permission')]
    expected_permissions = ['android.permission.INTERNET', 'android.permission.ACCESS_NETWORK_STATE']
    if len(permissions) != len(expected_permissions) or any(
            node.tag != 'uses-permission' or node.attrib != {ANDROID_NAME: name}
            for node, name in zip(permissions, expected_permissions)):
        return False
    apps = root.findall('application')
    if len(apps) != 1 or len(root) != 3:
        return False
    app = apps[0]
    if app.attrib != {ANDROID_NAME: 'android.app.Application',
                      ANDROID + 'label': 'التمام - اختبار سحابي',
                      ANDROID + 'allowBackup': 'false',
                      ANDROID + 'usesCleartextTraffic': 'false',
                      TOOLS + 'replace': 'android:name,android:label'}:
        return False
    expected = {('activity', '.ui.LoginActivity'), ('service', '.util.DailyBackupJobService'),
                ('receiver', '.util.MidnightRolloverReceiver')}
    removed = set()
    launcher = None
    for node in app:
        name = node.get(ANDROID_NAME)
        if node.get(TOOLS + 'node') == 'remove':
            identity = (node.tag, name)
            if identity not in expected or identity in removed or len(node) or node.attrib != {ANDROID_NAME: name, TOOLS + 'node': 'remove'}:
                return False
            removed.add(identity)
        elif node.tag == 'activity' and name == '.pilot.CloudPilotActivity' and launcher is None:
            launcher = node
        else:
            return False
    if removed != expected or launcher is None or launcher.attrib != {
            ANDROID_NAME: '.pilot.CloudPilotActivity', ANDROID + 'exported': 'true',
            ANDROID + 'label': 'التمام - اختبار سحابي',
            ANDROID + 'windowSoftInputMode': 'adjustResize'}:
        return False
    filters = list(launcher)
    if len(filters) != 1 or filters[0].tag != 'intent-filter' or filters[0].attrib:
        return False
    return [(n.tag, n.attrib, len(n)) for n in filters[0]] == [
        ('action', {ANDROID_NAME: 'android.intent.action.MAIN'}, 0),
        ('category', {ANDROID_NAME: 'android.intent.category.LAUNCHER'}, 0)]


def local_isolation(root):
    """Conservative source checks only; not a merged-APK permission audit."""
    try:
        text = (root / CONFIG).read_text(encoding='utf-8')
        config = text.split('object CloudServerConfig {', 1)[1]
        for name, expected in (('DATA_SOURCE_MODE', 'LOCAL_SQLITE'),
                               ('PROJECT_REF', ''), ('PUBLISHABLE_KEY', '')):
            declarations = re.findall(r'\bconst\s+val\s+' + name + r'\s*=\s*([^\r\n]+)', config)
            if declarations != ['"' + expected + '"']:
                return False
        manifests = list((root / 'app/src').rglob('AndroidManifest.xml'))
        if root / 'app/src/main/AndroidManifest.xml' not in manifests:
            return False
        for manifest in manifests:
            if manifest.is_symlink():
                return False
            if manifest.relative_to(root) == PILOT_MANIFEST:
                if not reviewed_pilot_manifest(manifest):
                    return False
                continue
            for node in ET.parse(manifest).getroot().iter():
                if node.tag.rsplit('}', 1)[-1].startswith('uses-permission') and node.get(ANDROID_NAME) in ('android.permission.INTERNET', 'android.permission.ACCESS_NETWORK_STATE'):
                    return False
        code = root / CODE
        adapter = code / 'security/CloudAuthAdapter.kt'
        if not adapter.is_file():
            return False
        for path in code.rglob('*.kt'):
            if path != adapter and re.search(r'\bCloudAuthAdapter\b', path.read_text(encoding='utf-8')):
                return False
        return True
    except (OSError, UnicodeError, IndexError, ET.ParseError):
        return False


def review(root=ROOT):
    root = Path(root)
    try:
        plan = verify_plan(root / 'server')
        schema_ok = True
        count = len(plan)
    except (OSError, RuntimeError):
        schema_ok = False
        count = 0
    isolation_ok = local_isolation(root)
    return {
        'mode': 'offline-review-only',
        'source_review_passed': schema_ok and isolation_ok,
        'schema_integrity_passed': schema_ok,
        'verified_schema_count': count,
        'verified_fixture_count': count,
        'local_source_isolation_passed': isolation_ok,
        'cloud_ready': False,
        'deployment_authorized': False,
        'migration_phase_acceptance': acceptance_inventory(source_review_passed=schema_ok and isolation_ok),
        'open_requirements': [{'id': key, 'requirement': detail} for key, detail in OPEN_REQUIREMENTS],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--require-ready', action='store_true',
                        help='Fail while any rollout requirement is open; never deploy.')
    args = parser.parse_args()
    result = review()
    print(json.dumps(result, indent=2))
    if not result['source_review_passed']:
        return 1
    if args.require_ready and not result['cloud_ready']:
        return 3
    return 0


if __name__ == '__main__':
    sys.exit(main())
