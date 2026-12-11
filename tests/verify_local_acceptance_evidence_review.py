import hashlib
import json
import tempfile
from pathlib import Path
import unittest
from unittest.mock import patch
from acceptance_source_evidence import FILES, DIRECTORIES, source_inventory
from check_instrumentation_result import STAGES
from review_local_acceptance_evidence import review, BUILD_MARKERS, DB_MARKERS, APK_PATHS, cloud_logs_pass, MIGRATION_MARKERS, MIGRATION_TRUE, MIGRATION_FALSE, migration_logs_pass


class EvidenceReviewTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name) / 'source'; self.root.mkdir()
        self.evidence = Path(tmp.name) / 'evidence'; self.evidence.mkdir()
        for name in DIRECTORIES:
            (self.root / name).mkdir(parents=True, exist_ok=True)
        for name in FILES:
            (self.root / name).parent.mkdir(parents=True, exist_ok=True)
            (self.root / name).write_text(name)
        (self.evidence / 'source.json').write_bytes(source_inventory(self.root))
        self.put('exit-code.txt', '0\n')

    def put(self, name, value):
        (self.evidence / name).write_text(value)

    def db(self):
        for name in ('host.log', 'jwt.log'):
            self.put(name, 'Ran 10 tests in 1.0s\n\nOK\nG workload: buffered diagnostics\n')
        self.put('postgresql.log', '\n'.join(DB_MARKERS))

    def android(self):
        self.put('build.log', '\n'.join(BUILD_MARKERS))
        self.put('permissions.txt', "package: com.altamam.app.acceptance\nuses-permission: name='android.permission.RECEIVE_BOOT_COMPLETED'\n")
        self.put('test-permissions.txt', 'package: com.altamam.app.acceptance.test\n')
        self.put('SHA256SUMS.txt', '\n'.join('a'*64+'  '+p for p in APK_PATHS))
        self.put('instrumentation.log', '\n'.join([*('INSTRUMENTATION_STATUS: altamam_stage='+s for s in STAGES), *('PASS_STAGE: '+s for s in STAGES), 'PASS: fresh V8, corruption preservation', 'INSTRUMENTATION_CODE: -1']))

        for phase in ('prepare', 'verify'):
            self.put('restart-'+phase+'.log', 'PASS_RESTART: '+phase+'\nINSTRUMENTATION_CODE: -1\n')

    def test_restart_evidence_is_required_and_hashed(self):
        self.android()
        report = review(self.root, self.evidence, 'android')
        for phase in ('prepare', 'verify'):
            name = 'restart-'+phase+'.log'
            self.assertEqual(report['evidence_sha256'][name], hashlib.sha256((self.evidence/name).read_bytes()).hexdigest())
        self.assertFalse(report['independently_verified'])
        self.assertFalse(report['phase_closed'])
        for phase in ('prepare', 'verify'):
            for bad in ('', 'PASS_RESTART: prepare\nINSTRUMENTATION_CODE: 0\n',
                        'PASS_RESTART: '+phase+'\nPASS_RESTART: '+phase+'\nINSTRUMENTATION_CODE: -1\n',
                        'PASS_RESTART: '+phase+'\nINSTRUMENTATION_CODE: -1\nINSTRUMENTATION_CODE: 0\n',
                        'PASS_RESTART: '+phase+'\nINSTRUMENTATION_CODE: -1\nFAIL: later\n',
                        'PASS_RESTART: '+phase+'\nINSTRUMENTATION_CODE: -1\nINSTRUMENTATION_ABORTED\n'):
                with self.subTest(phase=phase, bad=bad):
                    self.android()
                    self.put('restart-'+phase+'.log', bad)
                    with self.assertRaises(ValueError):
                        review(self.root, self.evidence, 'android')
            self.android()
            (self.evidence/('restart-'+phase+'.log')).unlink()
            with self.assertRaises(OSError):
                review(self.root, self.evidence, 'android')

    def test_complete_unsigned_reports_never_authorize(self):
        for mode, setup in [('android', self.android), ('postgresql', self.db)]:
            setup()
            report = review(self.root, self.evidence, mode)
            self.assertTrue(report['unsigned_evidence_consistent'])
            for key in ('independently_verified', 'phase_closed', 'phase_129_allowed', 'write_authorized', 'deployment_authorized'):
                self.assertFalse(report[key])

    def migration(self):
        (self.root/'tests/verify_migration_example.kt').write_text('// synthetic test')
        (self.root/'tests/verify_cloud_migration_preflight.kt').write_text('// synthetic test')
        (self.evidence/'source.json').write_bytes(source_inventory(self.root))
        report = dict(mode='isolated-postgres-rehearsal', plan_sha256='a'*64, runs=2, table_count=30,
                      **{k: True for k in MIGRATION_TRUE}, **{k: False for k in MIGRATION_FALSE})
        prefix = '\n'.join([*MIGRATION_MARKERS, 'RUN verify_migration_example', 'RUN verify_cloud_migration_preflight'])+'\n'
        self.put('migration.log', prefix+json.dumps(report)+'\n')
        return prefix, report

    def test_migration_evidence_matches_source_and_never_authorizes(self):
        self.migration()
        result = review(self.root, self.evidence, 'migration')
        self.assertTrue(result['unsigned_evidence_consistent'])
        for flag in ('phase_closed', 'write_authorized', 'deployment_authorized', 'independently_verified'):
            self.assertFalse(result[flag])
        self.put('exit-code.txt', '1\n')
        with self.assertRaises(ValueError): review(self.root, self.evidence, 'migration')
        self.put('exit-code.txt', '0\n')
        (self.root/'tests/verify_migration_example.kt').write_text('changed')
        with self.assertRaises(ValueError): review(self.root, self.evidence, 'migration')

    def test_migration_rejects_false_flags_and_wrong_types(self):
        prefix, report = self.migration()
        for changes in ({'runs': True}, {'table_count': 29}, {'plan_sha256': 'bad'},
                        {'committed': True}, *({k: False} for k in MIGRATION_TRUE),
                        *({k: True} for k in MIGRATION_FALSE)):
            with self.subTest(changes=changes):
                self.assertFalse(migration_logs_pass(prefix+json.dumps(dict(report, **changes)), self.root))

    def test_migration_rejects_missing_duplicate_or_contradictory_lines(self):
        prefix, report = self.migration()
        data = json.dumps(report)
        good = prefix+data
        for bad in (good.replace(MIGRATION_MARKERS[0], ''), good.replace('RUN verify_migration_example', ''),
                    good.replace('RUN verify_migration_example', 'RUN verify_cloud_migration_preflight'),
                    prefix+'FAIL: later\n'+data, prefix+data+'\n'+data,
                    prefix+data[:-1]+', "runs": 2}', good+'\nextra', prefix+'Exception in thread main\n'+data):
            with self.subTest(bad=bad[-80:]):
                self.assertFalse(migration_logs_pass(bad, self.root))

    def test_old_source_and_nonzero_exit_rejected(self):
        self.db()
        self.put('exit-code.txt', '1\n')
        with self.assertRaises(ValueError): review(self.root, self.evidence, 'postgresql')
        self.put('exit-code.txt', '0\n')
        (self.root/'gradlew').write_text('modified')
        with self.assertRaises(ValueError): review(self.root, self.evidence, 'postgresql')

    def test_missing_or_duplicate_sql_markers_and_failed_host(self):
        self.db()
        for markers in (DB_MARKERS[:-1], DB_MARKERS+(DB_MARKERS[0],)):
            self.put('postgresql.log', '\n'.join(markers))
            with self.assertRaises(ValueError): review(self.root, self.evidence, 'postgresql')
        self.db(); self.put('host.log', 'Ran 10 tests in 1.0s\nFAILED (failures=1)\n')
        with self.assertRaises(ValueError): review(self.root, self.evidence, 'postgresql')

    def test_android_permissions_and_incomplete_instrumentation_rejected(self):
        self.android()
        self.put('test-permissions.txt', "package: com.altamam.app.acceptance.test\nuses-permission: name='android.permission.INTERNET'\n")
        with self.assertRaises(ValueError): review(self.root, self.evidence, 'android')
        self.android(); self.put('instrumentation.log', 'INSTRUMENTATION_CODE: -1\n')
        with self.assertRaises(ValueError): review(self.root, self.evidence, 'android')

    def test_missing_and_symlink_evidence_rejected(self):
        self.db(); p = self.evidence/'jwt.log'; p.unlink()
        with self.assertRaises(OSError): review(self.root, self.evidence, 'postgresql')
        p.symlink_to(self.evidence/'host.log')
        with self.assertRaises(OSError): review(self.root, self.evidence, 'postgresql')

    def actual_apks(self):
        self.android()
        rows = []
        for name in APK_PATHS:
            p = self.root / name
            p.parent.mkdir(parents=True, exist_ok=True)
            data = name.encode()
            p.write_bytes(data)
            rows.append(hashlib.sha256(data).hexdigest() + '  ' + name)
        self.put('SHA256SUMS.txt', '\n'.join(rows))

    def test_actual_apk_bytes_and_default_report(self):
        self.actual_apks()
        self.assertFalse(review(self.root, self.evidence, 'android')['apk_bytes_matched'])
        result = review(self.root, self.evidence, 'android', verify_apks=True)
        self.assertTrue(result['apk_bytes_matched'])
        self.assertFalse(result['apk_signatures_and_permissions_checked'])
        self.assertFalse(result['phase_129_allowed'])
        (self.root / APK_PATHS[0]).write_bytes(b'modified')
        with self.assertRaises(ValueError): review(self.root, self.evidence, 'android', verify_apks=True)

    def test_missing_and_linked_apk_rejected(self):
        self.actual_apks()
        p = self.root / APK_PATHS[0]
        p.unlink()
        with self.assertRaises(OSError): review(self.root, self.evidence, 'android', verify_apks=True)
        p.symlink_to(self.root / APK_PATHS[1])
        with self.assertRaises(ValueError): review(self.root, self.evidence, 'android', verify_apks=True)

    def test_sdk_recheck_and_rehash(self):
        self.actual_apks()
        with patch('review_local_acceptance_evidence.check_apk_tools') as check:
            report = review(self.root, self.evidence, 'android', android_sdk='/trusted/sdk')
            check.assert_called_once_with(self.root, '/trusted/sdk')
            self.assertTrue(report['apk_signatures_and_permissions_checked'])
            check.side_effect = lambda *_: (self.root / APK_PATHS[0]).write_bytes(b'modified')
            with self.assertRaises(ValueError): review(self.root, self.evidence, 'android', android_sdk='/trusted/sdk')

    def test_sdk_rejects_simulated_manifest_failure(self):
        self.actual_apks()
        sdk = self.root.parent / 'sdk'; tools = sdk / 'build-tools/36.0.0'; tools.mkdir(parents=True)
        signer = tools / 'apksigner'; signer.write_text('#!/bin/sh\nprintf \"Signer #1 certificate SHA-256 digest: %064d\\n\" 1\n'); signer.chmod(0o700)
        aapt = tools / 'aapt'; aapt.write_text("#!/bin/sh\ncase \"$3\" in *androidTest*) echo 'package: com.altamam.app.acceptance.test';; *) echo 'package: com.altamam.app.acceptance'; echo \"uses-permission: name='android.permission.RECEIVE_BOOT_COMPLETED'\";; esac\n"); aapt.chmod(0o700)
        self.assertTrue(review(self.root, self.evidence, 'android', android_sdk=sdk)['apk_signatures_and_permissions_checked'])
        aapt.write_text("#!/bin/sh\necho 'package: com.altamam.app.acceptance'\necho \"uses-permission: name='android.permission.INTERNET'\"\n")
        with self.assertRaises(ValueError): review(self.root, self.evidence, 'android', android_sdk=sdk)
        signer.write_text('#!/bin/sh\nexit 1\n')
        with self.assertRaises(ValueError): review(self.root, self.evidence, 'android', android_sdk=sdk)

    def test_cloud_logs_reject_contradictory_zero_exit(self):
        ok = 'Ran 10 tests in 1.0s\nOK\n'
        database = '\n'.join(DB_MARKERS)
        self.assertTrue(cloud_logs_pass(ok, ok, database))
        for failure in ('FAIL: later', '  ERROR: later', 'BLOCKED: unavailable'):
            self.assertFalse(cloud_logs_pass(ok, ok, database + '\n' + failure))
            self.assertFalse(cloud_logs_pass(ok + failure, ok, database))
        self.assertFalse(cloud_logs_pass('OK', ok, database))
        self.assertFalse(cloud_logs_pass(ok, 'Ran 10 tests in 1.0s\nOK (skipped=1)', database))

    def test_apk_options_rejected_for_database(self):
        self.db()
        with self.assertRaises(ValueError): review(self.root, self.evidence, 'postgresql', verify_apks=True)
