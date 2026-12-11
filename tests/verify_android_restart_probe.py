import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]

class AndroidRestartProbe(unittest.TestCase):
    def test_gate_requires_both_invocations_and_process_stop(self):
        for mode in ("ok", "missing", "duplicate", "failure", "badcode", "contradictory", "wrongphase", "stop", "pid", "physical"):
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                adb = root / "adb"
                adb.write_text("""#!/bin/bash
set -eu
shift 2
printf '%s\\n' "$*" >> "$CALLS"
case "$*" in
  get-state) echo device ;;
  'shell getprop ro.kernel.qemu') if [[ "$MODE" == physical ]]; then echo 0; else echo 1; fi ;;
  'shell getprop sys.boot_completed') echo 1 ;;
  'shell am force-stop com.altamam.app.acceptance') [[ "$MODE" != stop ]] ;;
  'shell pidof com.altamam.app.acceptance || true') if [[ "$MODE" == pid ]]; then echo 123; fi ;;
  'shell am instrument -w -r -e acceptance_restart_phase '*)
    phase=$8
    if [[ "$phase" == verify && "$MODE" == missing ]]; then exit 0; fi
    echo "PASS_RESTART: $phase"
    if [[ "$phase" == verify && "$MODE" == duplicate ]]; then echo "PASS_RESTART: $phase"; fi
    if [[ "$phase" == verify && "$MODE" == failure ]]; then echo 'FAIL: synthetic'; fi
    if [[ "$phase" == verify && "$MODE" == contradictory ]]; then echo 'INSTRUMENTATION_CODE: 0'; fi
    if [[ "$phase" == verify && "$MODE" == wrongphase ]]; then echo 'PASS_RESTART: prepare'; fi
    if [[ "$phase" == verify && "$MODE" == badcode ]]; then echo 'INSTRUMENTATION_CODE: 0'; else echo 'INSTRUMENTATION_CODE: -1'; fi ;;
  *) exit 9 ;;
esac
""")
                adb.chmod(0o700)
                calls = root / "calls"
                run = subprocess.run(["bash", str(ROOT / "tests/run_android_restart_probe.sh"), "emulator-5554", str(root)],
                                     env=dict(os.environ, PATH=str(root)+os.pathsep+os.environ["PATH"], CALLS=str(calls), MODE=mode),
                                     capture_output=True, text=True, timeout=15)
                self.assertEqual(run.returncode == 0, mode == "ok", run.stdout+run.stderr)
                commands = calls.read_text()
                if mode == "ok":
                    self.assertLess(commands.index("acceptance_restart_phase prepare"),commands.index("am force-stop"))
                    self.assertLess(commands.index("am force-stop"),commands.index("acceptance_restart_phase verify"))
                if mode in ("stop","pid","physical"):
                    self.assertNotIn("acceptance_restart_phase verify", commands)

if __name__ == "__main__":
    unittest.main()
