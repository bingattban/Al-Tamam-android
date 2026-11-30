"""Offline phase 127/128 acceptance inventory. Never grants authorization.
Requirements can only be closed in a reviewed change with verified evidence.
"""
REQUIREMENTS = (
    (127, 'independent_authority', 'Verify independent witness, prepared-state storage and trusted current-key status outside the shared rollback domain.', 'Restore old authority, lose CAS response, restart and revoke keys on independent test infrastructure.'),
    (127, 'production_identity', 'Verify live administrative authentication, recent reauthentication, whole-reference recovery authorization and trusted key provisioning.', 'Reject wrong/disabled principals, expired sessions, revoked keys and replay; no secrets in APK.'),
    (127, 'recovery_operations', 'Approve and exercise maintenance, incident recovery and key lifecycle procedures.', 'Stop all workers, repair only the current witnessed state, resume one active generation; rehearse full-loss recovery or permanent lockout.'),
    (127, 'android_approval', 'Exercise actual Android Keystore and persistent approval on a device.', 'Build APK; run instrumentation, restart, loss of key/file, backup and restore cases.'),
    (128, 'operational_mapping', 'Resolve operational parity for grant receipts, attendance origin, pending confirmation, corrections and reminders; approve historical-only decisions.', 'Use representative source snapshots and compare independently expected destination behavior; no invented historical evidence.'),
    (128, 'live_auth_inventory', 'Verify independently read live Auth users, roles, disabled state, employee links and supervisor scope.', 'Compare exact IDs, usernames, roles and membership; exercise leave-related denial and session invalidation.'),
    (128, 'destination_acceptance', 'Verify schema, RLS, constraints and field conversion on isolated real PostgreSQL/Supabase staging.', 'Run tests/run_cloud_acceptance.sh on disposable unprivileged host; separately verify real Supabase Auth and staging field semantics.'),
    (128, 'integrated_acceptance', 'Review approved source snapshot, documented decisions and complete conversion evidence with owner.', 'Verify field inventory, preview tables, unresolved conflicts and actual device/staging results; no production import during this phase.'),
)


def acceptance_inventory(*, source_review_passed):
    return {
        'mode': 'offline-acceptance-inventory',
        'source_review_passed': source_review_passed is True,
        'phases': [{'phase': phase, 'closed': False,
                    'open_requirements': [{'id': key, 'requirement': detail,
                                           'required_evidence': evidence}
                                          for number, key, detail, evidence in REQUIREMENTS
                                          if number == phase]}
                   for phase in (127, 128)],
        'phase_129_allowed': False,
        'write_authorized': False,
        'deployment_authorized': False,
    }
