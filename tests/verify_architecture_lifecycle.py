from pathlib import Path
import unittest

P = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app'

class ArchitectureLifecycle(unittest.TestCase):
    def test_queue_closed_on_destroy_and_redirect(self):
        source = (P / 'ui/BaseAuthActivity.kt').read_text()
        self.assertIn('private val worker = LifecycleTaskQueue()', source)
        self.assertIn('worker.submit(action)', source)
        for marker in ('override fun onDestroy()', 'protected fun redirectToLogin('):
            self.assertIn('worker.close()', source.split(marker,1)[1].split('\n    }',1)[0])
        self.assertNotIn('shutdownNow()', source)

    def test_session_still_checked_at_execution_and_delivery(self):
        source = (P / 'ui/BaseAuthActivity.kt').read_text().split('internal fun <T> runAuthorizedTask',1)[1].split('private val expiryCheck',1)[0]
        self.assertLess(source.index('repo.requireActiveSession()'), source.index('task()'))
        self.assertIn('current.sessionOwnerId != expected.sessionOwnerId || current.authVersion != expected.authVersion', source)
        self.assertIn('!verifySessionOrRedirect()', source)
        self.assertIn('current.sessionOwnerId == expected.sessionOwnerId && current.authVersion == expected.authVersion', source)

    def test_latest_read_delivery_is_one_shot_and_revoked(self):
        base = (P / 'ui/BaseAuthActivity.kt').read_text()
        run = base.split('internal fun <T> runAuthorizedTask', 1)[1].split('private val expiryCheck', 1)[0]
        self.assertIn('latestKey?.let { latestResults.issue(it) ?: return }', run)
        self.assertLess(run.index('!latestResults.take(delivery)'), run.index('onResult(result)'))
        self.assertIn('if (!accepted && delivery != null) latestResults.take(delivery)', run)
        self.assertLess(run.index('latestResults.cancel(key)'), run.index('worker.cancelLatest(key)'))
        for marker in ('override fun onDestroy()', 'protected fun redirectToLogin('):
            body = base.split(marker, 1)[1].split('\n    }', 1)[0]
            self.assertLess(body.index('latestResults.close()'), body.index('worker.close()'))
