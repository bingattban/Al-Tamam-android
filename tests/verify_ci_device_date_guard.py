"""Regression cases for the real Yemen-midnight failure (2026-11-29/30)."""
from datetime import datetime, timedelta
from pathlib import Path
import subprocess
import unittest
from unittest.mock import patch
from ci_device_date_guard import (ZONE, MIN_REMAINING, WAIT_LIMIT, official_day,
    seconds_until_midnight, wait_for_window, check_date, device_epoch)

ROOT = Path(__file__).resolve().parents[1]

class DeviceDateGuard(unittest.TestCase):
    def test_observed_midnight_failure_and_month_year_boundaries(self):
        for year, month, day in [(2026,11,29),(2026,11,30),(2026,12,31),(2028,2,29)]:
            start = datetime(year,month,day,23,59,0,tzinfo=ZONE)
            next_date = (start.date()+timedelta(days=1)).isoformat()
            self.assertEqual(seconds_until_midnight(start.timestamp()),60)
            self.assertEqual(official_day(start.timestamp()+60),next_date)
            with self.assertRaises(ValueError):
                check_date(start.date().isoformat(),start.timestamp()+60)
            check_date(next_date,start.timestamp()+60)

    def test_safe_window_returns_without_sleep(self):
        for seconds in (MIN_REMAINING, MIN_REMAINING+1, 3600):
            midnight = datetime(2026,11,30,0,0,tzinfo=ZONE).timestamp()
            def no_sleep(_):
                self.fail("safe window must not wait")
            self.assertEqual(wait_for_window(lambda: midnight-seconds, lambda: 0, no_sleep),
                             "2026-11-29")

    def test_guard_waits_until_next_official_day(self):
        start = datetime(2026,11,29,23,49,31,tzinfo=ZONE).timestamp()
        elapsed = [0.0]
        def sleep(seconds):
            self.assertGreater(seconds,0)
            self.assertLessEqual(seconds,15)
            elapsed[0] += seconds
        day = wait_for_window(lambda: start+elapsed[0],lambda: elapsed[0],sleep)
        self.assertEqual(day,"2026-11-30")
        self.assertGreaterEqual(elapsed[0],629)
        self.assertLessEqual(elapsed[0],WAIT_LIMIT)

    def test_frozen_clock_fails_after_bounded_wait(self):
        start = datetime(2026,11,29,23,59,tzinfo=ZONE).timestamp()
        elapsed = [0.0]
        def sleep(seconds):
            elapsed[0] += seconds
        with self.assertRaises(TimeoutError):
            wait_for_window(lambda: start,lambda:elapsed[0],sleep)
        self.assertEqual(elapsed[0],WAIT_LIMIT)

    def test_device_clock_must_be_valid_and_near_runner(self):
        with patch("ci_device_date_guard.time.time",return_value=1795986000):
            for value, valid in [("1795986000\r\n",True),("1795986001\n",True),
                                 ("1795985000\n",False),("invalid",False)]:
                with self.subTest(value=value), patch("ci_device_date_guard.subprocess.run",
                    return_value=subprocess.CompletedProcess([],0,value,"")) as run:
                    if valid:
                        self.assertEqual(device_epoch(),int(value.strip()))
                    else:
                        with self.assertRaises(ValueError):
                            device_epoch()
                    self.assertEqual(run.call_args.args[0],["adb","shell","date","+%s"])

    def test_real_device_run_keeps_every_gate(self):
        source=(ROOT/"tests/run_android_ci.sh").read_text()
        order=['adb install "$test"','ci_device_date_guard.py wait',
               'timeout 600 adb shell am instrument','ci_device_date_guard.py check "$device_day"',
               'ci_parallel_evidence.py record','python3 tests/verify_device_completion.py',
               'cp "$app" "$out/']
        positions=[source.index(token) for token in order]
        self.assertEqual(positions,sorted(positions))
        self.assertIn("CI_TIMING official-date-guard",source)
        self.assertIn("INSTRUMENTATION_CODE: -1",source)
        self.assertIn("INSTRUMENTATION_ABORTED",source)
