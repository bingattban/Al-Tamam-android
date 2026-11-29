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
