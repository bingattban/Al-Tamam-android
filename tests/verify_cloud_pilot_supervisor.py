"""Real local child processes; no cloud connection or credentials."""
import os
from pathlib import Path
import sys
import time
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))
from cloud_pilot_supervisor import supervise, HEARTBEAT_FD


class SupervisorTests(unittest.TestCase):
    def run_child(self, code, **options):
        config = dict(env={}, stop_requested=lambda:False, startup_ms=1500,
                      heartbeat_ms=200, shutdown_ms=200, kill_wait_ms=2000)
        config.update(options)
        return supervise([sys.executable,'-c',code],**config)

    def test_startup_timeout_kills_unresponsive_child(self):
        result=self.run_child('import time; time.sleep(10)',startup_ms=200)
        self.assertEqual(result.reason,'startup-timeout')
        self.assertTrue(result.forced)
        self.assertEqual(result.exit_code,-9)

    def test_heartbeat_timeout_after_valid_pulse(self):
        result=self.run_child("import os,time; os.write(int(os.environ['ALTAMAM_WATCHDOG_FD']),b'P'); time.sleep(10)")
        self.assertEqual(result.reason,'heartbeat-timeout')
        self.assertTrue(result.forced)
        self.assertEqual(result.exit_code,-9)

    def test_invalid_pulse_and_unexpected_exit_are_not_success(self):
        result=self.run_child("import os,time; os.write(int(os.environ['ALTAMAM_WATCHDOG_FD']),b'X'); time.sleep(10)")
        self.assertEqual(result.reason,'invalid-heartbeat')
        self.assertTrue(result.forced)
        result=self.run_child('raise SystemExit(0)')
        self.assertIn(result.reason,('unexpected-exit','watchdog-closed'))

    def test_requested_stop_with_pulses(self):
        start=time.monotonic()
        result=self.run_child(
            "import os,signal,time,sys\nsignal.signal(signal.SIGTERM,lambda *a:sys.exit(0))\n"
            "fd=int(os.environ['ALTAMAM_WATCHDOG_FD'])\nwhile True:\n os.write(fd,b'P'); time.sleep(.02)",
            stop_requested=lambda:time.monotonic()-start>=0.6,
            heartbeat_ms=1000,shutdown_ms=1000)
        self.assertEqual(result.reason,'stopped')
        self.assertEqual(result.exit_code,0)
        self.assertFalse(result.forced)

    def test_shutdown_timeout_not_extended_by_heartbeats(self):
        start=time.monotonic()
        result=self.run_child(
            "import os,signal,time\nsignal.signal(signal.SIGTERM,signal.SIG_IGN)\n"
            "fd=int(os.environ['ALTAMAM_WATCHDOG_FD'])\nwhile True:\n os.write(fd,b'P'); time.sleep(.02)",
            stop_requested=lambda:time.monotonic()-start>=0.6,
            heartbeat_ms=1000,shutdown_ms=200)
        self.assertEqual(result.reason,'shutdown-timeout')
        self.assertTrue(result.forced)
        self.assertEqual(result.exit_code,-9)

    def test_no_implicit_shell_or_inherited_watchdog(self):
        with self.assertRaises(ValueError):
            supervise(['python3'],env={},stop_requested=lambda:False)
        with self.assertRaises(ValueError):
            self.run_child('pass',env={HEARTBEAT_FD:'5'})


if __name__=='__main__':
    unittest.main()
