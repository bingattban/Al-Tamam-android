"""Regression checks for independent workers, real prerequisites and early emulator boot."""
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]

class OverlapContract(unittest.TestCase):
    def test_workers_wait_for_both_and_fail_closed(self):
        source = (ROOT / "tests/run_f_phase_checks.sh").read_text()
        helper = source.split("finish_pair() {", 1)[1].split("\n}", 1)[0]
        with tempfile.TemporaryDirectory() as temp:
            for left, right in [(0,0), (7,0), (0,9), (7,9)]:
                with self.subTest(left=left, right=right):
                    root = Path(temp)
                    for name in ("left", "right"):
                        (root / f"pair-{name}.log").write_text(name + "\n")
                        (root / f"pair-{name}.completed").write_text(name + "\n")
                    complete = root / "completed"
                    complete.write_text("")
                    cmd = (
                        'set -euo pipefail\nTMP_DIR="$1"\ncompleted="$TMP_DIR/completed"\n'
                        + "finish_pair() {" + helper + "\n}\n"
                        + f"(exit {left}) &\na=$!\n(exit {right}) &\nb=$!\n"
                        + 'finish_pair "$a" "$b" pair\n'
                    )
                    result = subprocess.run(["bash", "-c", cmd, "fixture", temp],
                                            capture_output=True, text=True, timeout=10)
                    self.assertEqual(result.returncode == 0, left == right == 0)
                    self.assertIn("left", result.stdout)
                    self.assertIn("right", result.stdout)
                    self.assertEqual(complete.read_text(), "left\nright\n" if left == right == 0 else "")
        for prefix in ("foundation-suites", "standalone-suites"):
            self.assertIn(f'finish_pair "$left_pid" "$right_pid" {prefix}', source)

    def test_early_emulator_boot_does_not_weaken_build_or_device_gate(self):
        s = (ROOT / "tests/run_android_ci.sh").read_text()
        for before, after in (
            ("emulator -avd altamam-ci", "time bash tests/run_android_build_checks.sh debug"),
            ("trap cleanup_emulator EXIT", "time bash tests/run_android_build_checks.sh debug"),
            ("time bash tests/run_android_build_checks.sh debug", 'wait "$boot_pid"\nboot_pid='),
            ('wait "$boot_pid"\nboot_pid=', 'adb install "$app"'),
            ('apksigner" verify "$test"', 'adb install "$app"'),
            ('aapt" dump badging "$test"', 'adb install "$test"'),
            ('adb install "$test"', "timeout 600 adb shell am instrument"),
            ("INSTRUMENTATION_ABORTED", 'cp "$app" "$out/'),
        ):
            self.assertLess(s.index(before), s.index(after), (before,after))
        for token in ("-no-snapshot", "timeout 180 adb wait-for-device", "seq 1 90",
                      '[[ "$booted" == true ]]', 'kill "$emulator_pid"', "INSTRUMENTATION_CODE: -1"):
            self.assertIn(token, s)

    def test_cloud_reuses_only_verified_server_tools(self):
        s = (ROOT / ".github/workflows/cloud-acceptance.yml").read_text()
        for token in ("postgres initdb pg_ctl psql", "/usr/lib/postgresql/16/bin/$tool",
                      "import psycopg", "if pg_ready; then",
                      "apt-get install -y --no-install-recommends postgresql-16 python3-psycopg",
                      "bash tests/run_cloud_acceptance.sh /usr/bin/python3"):
            self.assertIn(token, s)
        self.assertLess(s.index("pg_ready()"), s.index("if pg_ready; then"))
        self.assertLess(s.index("apt-get install"), s.index("bash tests/run_cloud_acceptance.sh"))
