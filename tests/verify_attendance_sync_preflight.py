import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
CODE = ROOT / 'app/src/main/java/com/altamam/app'

class AttendanceSyncIsolation(unittest.TestCase):
    def test_policy_is_disconnected(self):
        policy = CODE / 'security/AttendanceSyncPreflight.kt'
        self.assertTrue(policy.is_file())
        for path in CODE.rglob('*.kt'):
            if path not in (CODE / 'security/AttendanceMutationSession.kt', CODE / 'security/AttendanceFenceWire.kt', CODE / 'security/AttendanceEditClient.kt', policy, CODE / 'security/AttendanceSyncQueue.kt', CODE / 'security/SyncQueueCheckpoint.kt', CODE / 'security/AttendanceOverridePreflight.kt', CODE / 'security/ConfirmedOverrideJournal.kt', CODE / 'security/OverrideJournalKeyStore.kt'):
                self.assertNotIn('AttendanceSyncPreflight', path.read_text(), str(path))
        for forbidden in ('android.', 'java.net', 'CloudAuthTransport', 'AlTamamRepository', 'SharedPreferences'):
            self.assertNotIn(forbidden, policy.read_text())

    def test_edit_client_is_still_isolated(self):
        client = CODE / 'security/AttendanceEditClient.kt'
        self.assertTrue(client.is_file())
        for path in (ROOT / 'app/src').rglob('*.kt'):
            if path not in (client, CODE / 'security/CloudAuthAdapter.kt'):
                self.assertNotIn('AttendanceEditClient', path.read_text(), str(path))
        adapter = (CODE / 'security/CloudAuthAdapter.kt').read_text()
        for required in ('private var editBinding', 'editBinding = null', 'begin(preserveEdit = true)',
                         'ticket.previous === binding.candidate', 'CloudSessionPreflight.parseEmployeeVisibility',
                         'fun prepareAttendanceEdit', 'open: ((java.net.URL) -> javax.net.ssl.HttpsURLConnection)? = null'):
            self.assertIn(required, adapter)
        source = client.read_text()
        for forbidden in ('AlTamamRepository', 'SharedPreferences', 'openConnection()', 'setHostnameVerifier', 'setSSLSocketFactory'):
            self.assertNotIn(forbidden, source)
        self.assertIn('open: ((URL) -> HttpsURLConnection)? = null', source)
        self.assertIn('compareAndSet(false, true)', source)
        self.assertTrue((ROOT / 'tests/verify_attendance_edit_client.kt').is_file())

    def test_local_natural_key_and_host_suite_remain(self):
        schema = (CODE / 'data/local/AlTamamDbHelper.kt').read_text()
        self.assertIn('UNIQUE(employee_id, attendance_date)', schema)
        self.assertTrue((ROOT / 'tests/verify_attendance_sync_preflight.kt').is_file())
        runner = (ROOT / 'tests/run_f_phase_checks.sh').read_text()
        self.assertIn('tests/verify_*.kt', runner)
        self.assertIn('"$D"/security/*.kt', runner)

    def test_queue_remains_disconnected(self):
        queue = CODE / 'security/AttendanceSyncQueue.kt'
        self.assertTrue(queue.is_file())
        for path in CODE.rglob('*.kt'):
            if path not in (CODE / 'security/AttendanceMutationSession.kt', CODE / 'security/AttendanceFenceWire.kt', queue, CODE / 'security/SyncQueueCheckpoint.kt', CODE / 'security/SyncQueueKeyStore.kt', CODE / 'security/AttendanceOverridePreflight.kt', CODE / 'security/ConfirmedOverrideJournal.kt', CODE / 'security/OverrideJournalKeyStore.kt'):
                self.assertNotIn('AttendanceSyncQueue', path.read_text(), str(path))
        for forbidden in ('android.', 'java.net', 'CloudAuthTransport', 'AlTamamRepository', 'SharedPreferences'):
            self.assertNotIn(forbidden, queue.read_text())
        self.assertTrue((ROOT / 'tests/verify_attendance_sync_queue.kt').is_file())
        self.assertNotIn('android.permission.INTERNET', (ROOT / 'app/src/main/AndroidManifest.xml').read_text())

    def test_checkpoint_is_disconnected(self):
        store = CODE / 'security/SyncQueueCheckpoint.kt'
        self.assertTrue(store.is_file())
        for path in CODE.rglob('*.kt'):
            if path not in (store, CODE / 'security/AttendanceSyncQueue.kt'):
                self.assertNotIn('SyncQueueCheckpoint', path.read_text(), str(path))
        self.assertTrue((ROOT / 'tests/verify_sync_queue_checkpoint.kt').is_file())

    def test_queue_requires_scoped_write_context(self):
        policy = (CODE / 'security/AttendanceSyncPreflight.kt').read_text()
        queue = (CODE / 'security/AttendanceSyncQueue.kt').read_text()
        self.assertIn('isWithinStandardCorrectionWindow(key.officialDate, officialToday)', policy)
        self.assertIn('context.key != key || context.operationId != operationId', policy)
        self.assertIn('context: Policy.WriteContext?', queue)
        self.assertIn('Policy.writeDecision(local.key, e.operationId, context, officialToday)', queue)
        self.assertNotIn('permitted: Boolean', queue)
        self.assertTrue((ROOT / 'tests/verify_sync_write_preflight.kt').is_file())

    def test_key_store_is_disconnected(self):
        factory = CODE / 'security/SyncQueueKeyStore.kt'
        source = factory.read_text()
        for path in CODE.rglob('*.kt'):
            if path not in (factory, CODE / 'security/OverrideJournalKeyStore.kt', CODE / 'security/AttendanceMutationSession.kt'):
                self.assertNotIn('SyncQueueKeyStore', path.read_text(), str(path))
        self.assertIn('context.noBackupFilesDir', source)
        self.assertIn('AttendanceSyncQueue.encryptedDurable', source)
        self.assertNotIn('AttendanceSyncQueue.durable(', source)
        self.assertNotIn('deleteEntry', source)
        self.assertIn('AndroidKeyStore', source)

    def test_override_contract_is_disconnected(self):
        source = CODE / 'security/AttendanceOverridePreflight.kt'
        self.assertTrue(source.is_file())
        for path in CODE.rglob('*.kt'):
            if path not in (CODE / 'security/AttendanceMutationSession.kt', source, CODE / 'security/ConfirmedOverrideJournal.kt', CODE / 'security/OverrideJournalKeyStore.kt'):
                self.assertNotIn('AttendanceOverridePreflight', path.read_text(), str(path))
        for forbidden in ('android.', 'java.net', 'CloudAuthTransport', 'AlTamamRepository', 'SharedPreferences', 'enqueue('):
            self.assertNotIn(forbidden, source.read_text())
        self.assertTrue((ROOT / 'tests/verify_attendance_override_preflight.kt').is_file())

    def test_override_journal_is_disconnected(self):
        source = CODE / 'security/ConfirmedOverrideJournal.kt'
        for path in CODE.rglob('*.kt'):
            if path not in (source, CODE / 'security/OverrideJournalKeyStore.kt', CODE / 'security/AttendanceMutationSession.kt', CODE / 'security/AttendanceFenceWire.kt'):
                self.assertNotIn('ConfirmedOverrideJournal', path.read_text(), str(path))
        for forbidden in ('android.', 'java.net', 'CloudAuthTransport', 'AlTamamRepository', 'SharedPreferences', 'enqueue('):
            self.assertNotIn(forbidden, source.read_text())
        self.assertTrue((ROOT / 'tests/verify_confirmed_override_journal.kt').is_file())

    def test_override_key_factory_is_disconnected(self):
        factory = CODE / 'security/OverrideJournalKeyStore.kt'
        source = factory.read_text()
        for path in CODE.rglob('*.kt'):
            if path not in (factory, CODE / 'security/AttendanceMutationSession.kt'):
                self.assertNotIn('OverrideJournalKeyStore', path.read_text(), str(path))
        for required in ('context.noBackupFilesDir', 'SyncQueueKeyStore.AndroidKeys', 'closeSession()', 'tryLock()', 'Files.isSymbolicLink', 'altamam_override_journal_v1_'):
            self.assertIn(required, source)
        for forbidden in ('deleteEntry', 'java.net', 'SharedPreferences', 'AlTamamRepository'):
            self.assertNotIn(forbidden, source)
        self.assertTrue((ROOT / 'tests/verify_override_journal_key_store.kt').is_file())

    def test_combined_session_is_disconnected(self):
        source = CODE / 'security/AttendanceMutationSession.kt'
        for path in CODE.rglob('*.kt'):
            if path != source:
                self.assertNotIn('AttendanceMutationSession', path.read_text(), str(path))
        body = source.read_text()
        for required in ('owner.active === this', 'active = null', 'queues.closeAccount()', 'overrides.closeSession()', 'createQueue', 'createJournal', 'private val queue', 'private val journal'):
            self.assertIn(required, body)
        for forbidden in ('java.net', 'CloudAuthTransport', 'AlTamamRepository', 'SharedPreferences', 'deleteEntry'):
            self.assertNotIn(forbidden, body)
        self.assertTrue((ROOT / 'tests/verify_attendance_mutation_session.kt').is_file())

    def test_fence_wire_stays_disconnected(self):
        wire = CODE / 'security/AttendanceFenceWire.kt'
        session = CODE / 'security/AttendanceMutationSession.kt'
        for path in CODE.rglob('*.kt'):
            if path not in (wire, session):
                self.assertNotIn('AttendanceFenceWire', path.read_text(), str(path))
        for forbidden in ('android.', 'java.net', 'CloudAuthTransport', 'AlTamamRepository', 'SharedPreferences', 'openConnection'):
            self.assertNotIn(forbidden, wire.read_text())
        self.assertIn('AttendanceFenceWire.decode', session.read_text())
        self.assertNotIn('android.permission.INTERNET', (ROOT / 'app/src/main/AndroidManifest.xml').read_text())

    def test_override_wire_ticket_identity_and_commit_path(self):
        wire = (CODE / 'security/AttendanceFenceWire.kt').read_text()
        session = (CODE / 'security/AttendanceMutationSession.kt').read_text()
        journal = (CODE / 'security/ConfirmedOverrideJournal.kt').read_text()
        for field in ('attendance-override-fence-v1', 'original_session_id', 'ticket_id', 'status_id', 'base_revision', 'expected_revision', 'channel.matches(a.nonce, snapshot)', 'channel.consume()'):
            self.assertIn(field, wire)
        self.assertIn('AttendanceFenceWire.decodeOverride', session)
        self.assertIn('journal.reconcileFenceCommitted(attempt,context,reply.receipt,settlement)', session)
        self.assertIn('return reconcile(lookup,receipt,context.read,sessionId,settlement)', journal)
