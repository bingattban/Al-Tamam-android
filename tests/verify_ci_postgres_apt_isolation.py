"""Keep external vendor APT failures outside the real PostgreSQL acceptance gate."""
from pathlib import Path
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[1]
WORKFLOW = ROOT / ".github/workflows/cloud-acceptance.yml"


class PostgresAptIsolation(unittest.TestCase):
    def setUp(self):
        self.source = WORKFLOW.read_text(encoding="utf-8")
        step = self.source.split("      - name: Isolate signed APT sources for PostgreSQL acceptance\n", 1)[1]
        step = step.split("      - name:", 1)[0].split("        run: |\n", 1)[1]
        self.block = "\n".join(line[10:] for line in step.splitlines())

    def fixture(self, signed=0, copy=0):
        # No host APT settings changed; execute the actual setup block with fake privileged commands.
        stub = f"""
set -euo pipefail
test() {{ [[ "$1" == -s ]]; }}
grep() {{ echo SIGNED_SOURCE_CHECK; return {signed}; }}
sudo() {{
    echo "SUDO:$*"
    if [[ "$1" == install && "$2" == -m ]]; then return {copy}; fi
    if [[ "$1" == tee ]]; then cat; fi
}}
"""
        return subprocess.run(["bash", "-c", stub + self.block],
                              capture_output=True, text=True, timeout=10)

    def test_scope_only_ubuntu_sources_and_separate_index_directory(self):
        result = self.fixture()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("SIGNED_SOURCE_CHECK", result.stdout)
        self.assertIn("CI_PREREQUISITES: isolated signed Ubuntu sources", result.stdout)
        for marker in (
            'Dir::Etc::sourcelist "/dev/null";',
            'Dir::Etc::sourceparts "/etc/apt/altamam-acceptance-sources.d";',
            'Dir::State::lists "/var/lib/apt/altamam-acceptance-lists";',
            'APT::Update::Error-Mode "any";',
            "Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg",
            "/etc/apt/sources.list.d/ubuntu.sources /etc/apt/altamam-acceptance-sources.d/ubuntu.sources",
        ):
            self.assertIn(marker, self.block)
        self.assertIn("/etc/apt/apt.conf.d/99-altamam-acceptance-sources", self.block)

    def test_untrusted_source_or_failed_copy_stops_setup(self):
        for options in ({"signed": 1}, {"copy": 1}):
            with self.subTest(options=options):
                result = self.fixture(**options)
                self.assertNotEqual(result.returncode, 0)
                self.assertNotIn("SUDO:tee", result.stdout)
                self.assertNotIn("CI_PREREQUISITES: isolated signed Ubuntu sources", result.stdout)

    def test_signed_pg17_fallback_and_full_acceptance_remain_mandatory(self):
        self.assertIn("https://apt.postgresql.org/pub/repos/apt noble-pgdg main", self.source)
        self.assertIn("signed-by=/etc/apt/keyrings/altamam-pgdg.asc", self.source)
        self.assertIn("B97B0AFCAA1A47F044F244A07FCC7D46ACCC4CF8", self.source)
        self.assertIn("sudo tee /etc/apt/altamam-acceptance-sources.d/altamam-pgdg.list", self.source)
        self.assertEqual(self.source.count("bash tests/run_cloud_acceptance.sh /usr/bin/python3 --parallel"), 2)
        self.assertEqual(self.source.count("bash tests/run_local_migration_acceptance.sh"), 2)
        for forbidden in ("--allow-unauthenticated", "trusted=yes", "AllowInsecureRepositories",
                          "continue-on-error"):
            self.assertNotIn(forbidden, self.source)


if __name__ == "__main__":
    unittest.main()
