"""Keep real-time Android acceptance within a single official Yemen calendar day.

Never change device time, production DateUtils, credentials, or attendance policy.
Only the isolated CI emulator is permitted. The instrumentation timeout remains 600s.
"""
from datetime import datetime, time as midnight, timedelta
import os
import re
import subprocess
import sys
import time
from zoneinfo import ZoneInfo

ZONE = ZoneInfo("Asia/Aden")
INSTRUMENTATION_SECONDS = 600
SAFETY_SECONDS = 30
MIN_REMAINING = INSTRUMENTATION_SECONDS + SAFETY_SECONDS
WAIT_LIMIT = MIN_REMAINING + 45

def official_day(epoch):
    return datetime.fromtimestamp(epoch, ZONE).date().isoformat()

def seconds_until_midnight(epoch):
    current = datetime.fromtimestamp(epoch, ZONE)
    next_day = datetime.combine(current.date() + timedelta(days=1), midnight.min, ZONE)
    return next_day.timestamp() - epoch

def device_epoch():
    result = subprocess.run(["adb", "shell", "date", "+%s"],
                            capture_output=True, text=True, check=True, timeout=10)
    raw = result.stdout.strip()
    if not re.fullmatch(r"[0-9]{10}", raw):
        raise ValueError("invalid emulator epoch")
    epoch = int(raw)
    # A stale, frozen or grossly incorrect emulator clock is not a valid test environment.
    if abs(epoch - time.time()) > 30:
        raise ValueError("emulator clock differs from runner by more than 30 seconds")
    return epoch

def wait_for_window(now=device_epoch, clock=time.monotonic, sleep=time.sleep, max_poll=15):
    # Poll less frequently when well away from the boundary; every decision
    # still requires a new validated device epoch before instrumentation.
    if not isinstance(max_poll, int) or not 1 <= max_poll <= 60:
        raise ValueError("invalid date polling interval")
    deadline = clock() + WAIT_LIMIT
    while True:
        epoch = now()
        remaining = seconds_until_midnight(epoch)
        if remaining >= MIN_REMAINING:
            return official_day(epoch)
        available = deadline - clock()
        if available <= 0:
            raise TimeoutError("no stable Yemen date window within bounded wait")
        print(f"CI_DATE_GUARD: midnight in {remaining:.0f}s; waiting before all checks",
              file=sys.stderr, flush=True)
        # Preserve short polling near midnight and the original bounded deadline.
        interval = max_poll if remaining > 60 else min(15, max_poll)
        sleep(min(interval, remaining + 1, available))

def check_date(expected, epoch):
    if official_day(epoch) != expected:
        raise ValueError("official Yemen date changed during instrumentation; no acceptance")

def main():
    if (os.environ.get("CI") != "true" or os.environ.get("GITHUB_ACTIONS") != "true"
            or os.environ.get("ANDROID_SERIAL") != "emulator-5554"):
        raise ValueError("isolated CI emulator required")
    if sys.argv[1:] == ["wait"]:
        print(wait_for_window(max_poll=60))
    elif len(sys.argv) == 3 and sys.argv[1] == "check":
        check_date(sys.argv[2], device_epoch())
        print("PASS: official Yemen date stable throughout device acceptance")
    else:
        raise ValueError("invalid date guard command")

if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, OverflowError, subprocess.SubprocessError) as error:
        sys.exit(f"FAIL: CI date guard: {error}")
