"""Synthetic account binding: exercise only a new local disposable PostgreSQL cluster."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from run_cloud_sql_checks import BOOTSTRAP, clean_environment, find_bins
from schema_setup_plan import verify_plan

ROOT = Path(__file__).resolve().parents[1]
SEED = ROOT / "server/cloud_pilot_seed_synthetic.sql"
BIND = ROOT / "server/cloud_pilot_bind_synthetic_accounts.sql"


class SyntheticAuthBinding(unittest.TestCase):
    def test_scope_and_no_auth_writes(self):
        seed, bind = SEED.read_text(), BIND.read_text()
        for source in (seed, bind):
            self.assertIn("begin;", source)
            self.assertTrue(source.strip().endswith("commit;"))
            self.assertNotRegex(source.lower(), r"\b(?:insert\s+into|update|delete\s+from)\s+auth\.")
            self.assertNotRegex(source.lower(), r"(?m)^\s*(?:grant|revoke|alter|drop|truncate|create)\b")
        self.assertIn("set transaction isolation level serializable;", bind)
        self.assertEqual(bind.count("email_confirmed_at is not null"), 3)
        self.assertIn("values(primary_org,supervisor_id,allowed_employee)", bind)

    def test_disposable_postgres(self):
        env = clean_environment()
        if not hasattr(os, "geteuid") or os.geteuid() == 0:
            self.skipTest("unprivileged local PostgreSQL required")
        try:
            bins = find_bins(env)
        except RuntimeError:
            self.skipTest("local PostgreSQL binaries unavailable")
        plan = verify_plan()
        with tempfile.TemporaryDirectory(prefix="altamam-auth-bind-", dir="/tmp") as tmp:
            root = Path(tmp)
            data, sock = root / "data", root / "socket"
            sock.mkdir(mode=0o700)
            def run(name, *args, **kwargs):
                return subprocess.run([bins[name], *map(str, args)], env=env,
                                      capture_output=True, text=True, timeout=90, **kwargs)
            def sql(source, success=True):
                result = run("psql", "-X", "-w", "-qAt", "-h", sock, "-p", "55439",
                             "-U", "altamam_test", "-d", "postgres", "-v", "ON_ERROR_STOP=1",
                             input=source)
                if success:
                    self.assertEqual(result.returncode, 0, result.stderr)
                else:
                    self.assertNotEqual(result.returncode, 0)
                return result.stdout.strip()
            self.assertEqual(run("initdb", "-D", data, "--auth=trust", "--username=altamam_test",
                                 "--encoding=UTF8", "--no-locale").returncode, 0)
            try:
                started = run("pg_ctl", "-D", data, "-l", root / "postgres.log", "-o",
                              f"-h '' -k {sock} -p 55439", "-w", "-t", "30", "start")
                self.assertEqual(started.returncode, 0, started.stderr)
                sql(BOOTSTRAP)
                sql("alter table auth.users add column email text unique, add column email_confirmed_at timestamptz;")
                for schema, _ in plan:
                    sql(schema.content.decode("utf-8"))
                seed, bind = SEED.read_text(), BIND.read_text()
                sql(seed)
                sql(seed, success=False)
                sql(bind, success=False)
                self.assertEqual(sql("select count(*) from public.at_memberships;"), "0")
                sql("""insert into auth.users(id,email,email_confirmed_at) values
                    (gen_random_uuid(),'pilotroot@bingattban.com',now()),
                    (gen_random_uuid(),'pilotadmin@bingattban.com',now()),
                    (gen_random_uuid(),'pilotsupervisor@bingattban.com',null);""")
                sql(bind, success=False)
                self.assertEqual(sql("select count(*) from public.at_memberships;"), "0")
                sql("update auth.users set email_confirmed_at=now() where email_confirmed_at is null;")
                sql(bind)
                self.assertEqual(sql("select string_agg(role,',' order by role) from public.at_memberships;"),
                                 "admin,super_admin,supervisor")
                self.assertEqual(sql("""select e.employee_code from public.at_supervisor_scope s
                    join public.at_employees e on e.organization_id=s.organization_id and e.id=s.employee_id;"""),
                                 "PILOT-ALLOW")
                sql(bind, success=False)
                self.assertEqual(sql("select count(*) from public.at_memberships;"), "3")
            finally:
                if (data / "postmaster.pid").exists():
                    stopped = run("pg_ctl", "-D", data, "-m", "immediate", "-w", "-t", "30", "stop")
                    self.assertEqual(stopped.returncode, 0, stopped.stderr)


if __name__ == "__main__":
    unittest.main()
