"""Deterministic child control-loop tests, local pipes and mocked services."""
import os
from pathlib import Path
import signal
import sys
import threading
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'server'))
import cloud_pilot_child as child


class ChildLoopTests(unittest.TestCase):
    def setUp(self):
        self.runtime=Mock()
        self.listener=Mock(failed=False)
        self.listener.shutdown.return_value=True
        self.listener.workers_healthy.return_value=True
        self.stop=threading.Event()
        self.rd,self.wr=os.pipe2(os.O_NONBLOCK|os.O_CLOEXEC)
        self.addCleanup(os.close,self.rd)
        self.addCleanup(self.close_writer)
        self.now=0.0

    def close_writer(self):
        try:
            os.close(self.wr)
        except OSError:
            pass

    def run_loop(self, *, until=1.0, increment=0.5):
        def wait(_):
            self.now+=increment
            if self.now>=until:
                self.stop.set()
            return self.stop.is_set()
        with patch.object(child.time,'monotonic',side_effect=lambda:self.now), \
                patch.object(self.stop,'wait',side_effect=wait):
            return child.run_child(self.runtime,self.listener,watchdog_fd=self.wr,
                                   stop=self.stop,shutdown_ms=1000)

    def test_start_then_pulse_then_ordered_stop(self):
        events=[]
        self.runtime.refresh_keys.side_effect=lambda:events.append('refresh')
        self.listener.start.side_effect=lambda:events.append('start')
        self.listener.shutdown.side_effect=lambda **kw:events.append('shutdown') or True
        self.assertEqual(self.run_loop(),0)
        self.assertEqual(events,['refresh','start','shutdown'])
        self.assertEqual(os.read(self.rd,32),b'PP')
        self.listener.shutdown.assert_called_once_with(timeout_ms=1000)

    def test_refresh_cadence_and_no_retry_after_failure(self):
        self.runtime.refresh_keys.side_effect=[None,RuntimeError('private error')]
        self.assertEqual(self.run_loop(until=120,increment=30),1)
        self.assertEqual(self.runtime.refresh_keys.call_count,2)
        self.assertEqual(os.read(self.rd,32),b'PP')
        self.listener.shutdown.assert_called_once()

    def test_unhealthy_withholds_pulses_and_listener_failure_is_terminal(self):
        self.listener.workers_healthy.return_value=False
        def wait(_):
            self.listener.failed=True
            return False
        with patch.object(self.stop,'wait',side_effect=wait):
            self.assertEqual(child.run_child(self.runtime,self.listener,
                             watchdog_fd=self.wr,stop=self.stop),1)
        self.assertEqual(os.read(self.rd,32),b'')
        self.listener.shutdown.assert_called_once()

    def test_failed_start_and_incomplete_shutdown_are_not_success(self):
        self.runtime.refresh_keys.side_effect=RuntimeError('initial refresh failed')
        self.assertEqual(self.run_loop(),1)
        self.listener.start.assert_not_called()
        self.listener.shutdown.assert_called_once()
        self.assertEqual(os.read(self.rd,32),b'')

    def test_stop_before_start_never_refreshes_or_opens_listener(self):
        self.stop.set()
        self.assertEqual(self.run_loop(),1)
        self.runtime.refresh_keys.assert_not_called()
        self.listener.start.assert_not_called()
        self.listener.shutdown.assert_called_once()

    def test_shutdown_failure_returns_nonzero(self):
        self.listener.shutdown.return_value=False
        self.assertEqual(self.run_loop(),1)
        self.listener.shutdown.assert_called_once()

    def test_signal_flag_has_no_event_lock_and_wait_is_bounded(self):
        stop=child.SignalStop()
        with patch.object(child.time,'sleep',side_effect=lambda _:stop.request(signal.SIGTERM,None)) as sleep:
            self.assertTrue(stop.wait(child.TICK_SECONDS))
            sleep.assert_called_once_with(child.TICK_SECONDS)
            self.assertTrue(stop.wait(child.TICK_SECONDS))
            sleep.assert_called_once()

    def test_signal_wrapper_restores_handler(self):
        original=signal.getsignal(signal.SIGTERM)
        with patch.object(child,'run_child',return_value=1) as run:
            self.assertEqual(child.run_signal_child(self.runtime,self.listener,
                                  watchdog_fd=self.wr),1)
            stop=run.call_args.kwargs['stop']
            self.assertIsInstance(stop,child.SignalStop)
            self.assertFalse(stop.is_set())
            stop.request(signal.SIGTERM,None)
            self.assertTrue(stop.wait(0))
        self.assertEqual(signal.getsignal(signal.SIGTERM),original)


if __name__=='__main__':
    unittest.main()
