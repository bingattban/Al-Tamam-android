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
PREFLIGHT = ROOT / "server/cloud_pilot_auth_inventory_preflight.sql"
MANUAL_ROOT = ROOT / "server/cloud_pilot_bind_manual_root.sql"
REMAINING_ROLES = ROOT / "server/cloud_pilot_bind_remaining_roles.sql"


def pinned_fixture_seed(seed):
    """Only for the disposable cluster: reconstruct the reviewed staging fixture."""
    seed = seed.replace("at_organizations(name) values ('ALTAMAM-PILOT-PRIMARY')",
        "at_organizations(id,name) values ('b6b6027f-2dcf-4d22-a148-3580042c2594','ALTAMAM-PILOT-PRIMARY')")
    seed = seed.replace("at_organizations(name) values ('ALTAMAM-PILOT-FOREIGN')",
        "at_organizations(id,name) values ('e429d37c-7fa6-4eef-9ef7-4ce7c62b01e8','ALTAMAM-PILOT-FOREIGN')")
    seed = seed.replace("at_employees(organization_id,employee_code", "at_employees(organization_id,id,employee_code")
    for org, code, identity in (
        ('primary_org','PILOT-SUP','c819ef6c-3d26-4ceb-9a40-5d1c3cb1611f'),
        ('primary_org','PILOT-ALLOW','1d716dd8-65d1-4f1d-a1a3-c0d2e5fc1d19'),
        ('primary_org','PILOT-DENY','3f8203fc-d892-4898-88a9-d4cb829323fc'),
        ('foreign_org','PILOT-FOREIGN','c95134c9-07b1-4f9b-a263-554b7f95c763'),
    ):
        seed = seed.replace(f"({org},'{code}',", f"({org},'{identity}','{code}',")
    return seed


class SyntheticAuthBinding(unittest.TestCase):
    def test_scope_and_no_auth_writes(self):
        seed, bind = SEED.read_text(), BIND.read_text()
        for source in (seed, bind, MANUAL_ROOT.read_text(), REMAINING_ROLES.read_text()):
            self.assertIn("begin;", source)
            self.assertTrue(source.strip().endswith("commit;"))
            self.assertNotRegex(source.lower(), r"\b(?:insert\s+into|update|delete\s+from)\s+auth\.")
            self.assertNotRegex(source.lower(), r"(?m)^\s*(?:grant|revoke|alter|drop|truncate|create)\b")
        self.assertIn("set transaction isolation level serializable;", bind)
        self.assertEqual(bind.count("email_confirmed_at is not null"), 3)
        self.assertIn("values(primary_org,supervisor_id,allowed_employee)", bind)
        preflight = PREFLIGHT.read_text().lower()
        self.assertIn("repeatable read read only", preflight)
        self.assertTrue(preflight.strip().endswith("rollback;"))
        self.assertNotRegex(preflight, r"(?m)^\s*(?:insert|update|delete|commit|grant|revoke|alter|drop|truncate|create)\b")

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
            database = "postgres"
            def sql(source, success=True):
                result = run("psql", "-X", "-w", "-qAt", "-h", sock, "-p", "55439",
                             "-U", "altamam_test", "-d", database, "-v", "ON_ERROR_STOP=1",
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
                sql(pinned_fixture_seed(seed))
                preflight = PREFLIGHT.read_text()
                self.assertEqual(sql(preflight), "BLOCK_MISSING_PILOT_AUTH|0|0|0|0|0|0")
                manual_template = MANUAL_ROOT.read_text()
                manual = manual_template.replace("REPLACE_WITH_APPROVED_TEST_EMAIL", "manualpilot@bingattban.com")
                sql(manual, success=False)
                sql("insert into auth.users(id,email,email_confirmed_at) values (gen_random_uuid(),'manualpilot@bingattban.com',null);")
                sql(manual, success=False)
                sql("update auth.users set email_confirmed_at=now() where email='manualpilot@bingattban.com';")
                sql(manual_template, success=False)
                sql(manual.replace("manualpilot@bingattban.com", "wrongpilot@bingattban.com"), success=False)
                sql(manual.replace("1d716dd8-65d1-4f1d-a1a3-c0d2e5fc1d19", "00000000-0000-4000-8000-000000000099"), success=False)
                self.assertEqual(sql("select count(*) from public.at_memberships;"), "0")
                sql("insert into auth.users(id,email,email_confirmed_at) values (gen_random_uuid(),'extra@bingattban.com',now());")
                sql(manual, success=False)
                sql("delete from auth.users where email='extra@bingattban.com';")
                self.assertEqual(sql("select count(*) from public.at_memberships;"), "0")
                rehearsal = manual.replace("commit;", "select role from public.at_memberships; rollback;")
                self.assertEqual(sql(rehearsal), "super_admin")
                self.assertEqual(sql("select count(*) from public.at_memberships;"), "0")
                sql("delete from auth.users where email='manualpilot@bingattban.com';")
                sql("insert into auth.users(id,email,email_confirmed_at) values (gen_random_uuid(),'outside@bingattban.com',now());")
                self.assertEqual(sql(preflight), "BLOCK_UNEXPECTED_AUTH|1|0|1|0|0|0")
                sql(bind, success=False)
                self.assertEqual(sql("select count(*) from public.at_memberships;"), "0")
                sql("delete from auth.users where email='outside@bingattban.com';")
                sql(seed, success=False)
                sql(bind, success=False)
                self.assertEqual(sql("select count(*) from public.at_memberships;"), "0")
                sql("""insert into auth.users(id,email,email_confirmed_at) values
                    (gen_random_uuid(),'pilotroot@bingattban.com',now()),
                    (gen_random_uuid(),'pilotadmin@bingattban.com',now()),
                    (gen_random_uuid(),'pilotsupervisor@bingattban.com',null);""")
                sql(bind, success=False)
                self.assertEqual(sql("select count(*) from public.at_memberships;"), "0")
                self.assertEqual(sql(preflight), "BLOCK_INELIGIBLE_AUTH|3|3|0|1|0|0")
                sql("update auth.users set email_confirmed_at=now() where email_confirmed_at is null;")
                self.assertEqual(sql(preflight), "AUTH_INVENTORY_READY_ONLY|3|3|0|0|0|0")
                sql("insert into auth.users(id,email,email_confirmed_at) values (gen_random_uuid(),'outside@bingattban.com',now());")
                self.assertEqual(sql(preflight), "BLOCK_UNEXPECTED_AUTH|4|3|1|0|0|0")
                sql(bind, success=False)
                self.assertEqual(sql("select count(*) from public.at_memberships;"), "0")
                sql("delete from auth.users where email='outside@bingattban.com';")
                # Test a wrong-but-matching-name
                # fixture by altering only the guard's expected allowed UUID.
                # This simulates a mismatched deployment binding without rewriting
                # employee identifiers protected by immutable history.
                wrong = bind.replace('1d716dd8-65d1-4f1d-a1a3-c0d2e5fc1d19',
                                     '00000000-0000-4000-8000-000000000099')
                self.assertNotEqual(wrong, bind)
                sql(wrong, success=False)
                self.assertEqual(sql("select count(*) from public.at_memberships;"), "0")
                sql(bind)
                self.assertEqual(sql("select string_agg(role,',' order by role) from public.at_memberships;"),
                                 "admin,super_admin,supervisor")
                self.assertEqual(sql("""select e.employee_code from public.at_supervisor_scope s
                    join public.at_employees e on e.organization_id=s.organization_id and e.id=s.employee_id;"""),
                                 "PILOT-ALLOW")
                sql(bind, success=False)
                self.assertEqual(sql("select count(*) from public.at_memberships;"), "3")
                self.assertEqual(sql(preflight), "BLOCK_EXISTING_BINDINGS|3|3|0|0|3|1")
                sql(manual, success=False)
                self.assertEqual(sql("select count(*) from public.at_memberships;"), "3")

                # Separate disposable database: the owner has already bound the manual root.
                sql("create database altamam_supplemental;")
                database = "altamam_supplemental"
                # PostgreSQL roles are cluster-wide; reuse the four shim roles.
                # All schema objects and default ACLs are database-local.
                sql(BOOTSTRAP[BOOTSTRAP.index("create schema auth;"):])
                sql("alter table auth.users add column email text unique, add column email_confirmed_at timestamptz;")
                for schema, _ in plan:
                    sql(schema.content.decode("utf-8"))
                sql(pinned_fixture_seed(seed))
                supplemental = REMAINING_ROLES.read_text().replace(
                    "REPLACE_WITH_APPROVED_TEST_EMAIL", "manualpilot@bingattban.com").replace(
                    "REPLACE_WITH_APPROVED_ADMIN_EMAIL", "manualpilot1@bingattban.com").replace(
                    "REPLACE_WITH_APPROVED_SUPERVISOR_EMAIL", "manualpilot2@bingattban.com")
                sql("insert into auth.users(id,email,email_confirmed_at) values (gen_random_uuid(),'manualpilot@bingattban.com',now());")
                sql(manual)
                root_query = "select row_to_json(m)::text from public.at_memberships m where role='super_admin';"
                original_root = sql(root_query)
                def unchanged_root_only():
                    self.assertEqual(sql(root_query), original_root)
                    self.assertEqual(sql("select count(*) from public.at_memberships;"), "1")
                    self.assertEqual(sql("select count(*) from public.at_supervisor_scope;"), "0")
                sql(supplemental, success=False)
                unchanged_root_only()
                sql("""insert into auth.users(id,email,email_confirmed_at) values
                    (gen_random_uuid(),'manualpilot1@bingattban.com',now()),
                    (gen_random_uuid(),'manualpilot2@bingattban.com',null);""")
                sql(supplemental, success=False)
                unchanged_root_only()
                sql("update auth.users set email_confirmed_at=now() where email='manualpilot2@bingattban.com';")
                sql(supplemental.replace("manualpilot@bingattban.com", "manualpilot1@bingattban.com"), success=False)
                sql(supplemental.replace("manualpilot1@bingattban.com", "manualpilot2@bingattban.com"), success=False)
                sql(supplemental.replace("manualpilot1@bingattban.com", "absent1@bingattban.com"), success=False)
                sql(supplemental.replace("manualpilot1@bingattban.com", "manualpilot1@example.com"), success=False)
                sql(supplemental.replace("manualpilot1@bingattban.com", "REPLACE_WITH_APPROVED_ADMIN_EMAIL"), success=False)
                sql(supplemental.replace("manualpilot2@bingattban.com", "REPLACE_WITH_APPROVED_SUPERVISOR_EMAIL"), success=False)
                sql(supplemental.replace("1d716dd8-65d1-4f1d-a1a3-c0d2e5fc1d19", "00000000-0000-4000-8000-000000000099"), success=False)
                sql(REMAINING_ROLES.read_text(), success=False)
                unchanged_root_only()
                sql("insert into auth.users(id,email,email_confirmed_at) values (gen_random_uuid(),'extra@bingattban.com',now());")
                sql(supplemental, success=False)
                sql("delete from auth.users where email='extra@bingattban.com';")
                unchanged_root_only()
                rehearsal = supplemental.replace("commit;", "select count(*) from public.at_memberships; rollback;")
                self.assertEqual(sql(rehearsal), "3")
                unchanged_root_only()
                sql(supplemental)
                self.assertEqual(sql(root_query), original_root)
                self.assertEqual(sql("select string_agg(role,',' order by role) from public.at_memberships;"),
                                 "admin,super_admin,supervisor")
                self.assertEqual(sql("""select string_agg(u.email || ':' || m.role, ',' order by u.email)
                    from public.at_memberships m join auth.users u on u.id=m.user_id;"""),
                    "manualpilot1@bingattban.com:admin,manualpilot2@bingattban.com:supervisor,manualpilot@bingattban.com:super_admin")
                self.assertEqual(sql("""select e.employee_code from public.at_supervisor_scope s
                    join public.at_employees e on e.organization_id=s.organization_id and e.id=s.employee_id;"""),
                                 "PILOT-ALLOW")
                sql(supplemental, success=False)
                self.assertEqual(sql(root_query), original_root)
                self.assertEqual(sql("select count(*) from public.at_memberships;"), "3")
                # Extend the disposable pilot database, not the protected schema fixtures.
                # Resolve actors before switching to the intentionally restricted Auth role.
                actor_snapshot = sql("select string_agg(role || '=' || user_id::text, ',' order by role) from public.at_memberships;")
                self.assertEqual(len(actor_snapshot.split(",")), 3)
                self.assertEqual(sql("""
begin;
do $actors$ begin
    perform set_config('altamam.test_hook_actors',
        (select jsonb_object_agg(role,user_id)::text from public.at_memberships), true);
end $actors$;
set local role supabase_auth_admin;
do $before$ declare actor record; method text; claims jsonb; event jsonb; begin
    for actor in select * from jsonb_each_text(current_setting('altamam.test_hook_actors')::jsonb) loop
        foreach method in array array['password','token_refresh'] loop
            claims := jsonb_build_object('role','authenticated','sub',actor.value,'probe','synthetic');
            event := jsonb_build_object('user_id',actor.value,'claims',claims,'authentication_method',method);
            if at_access.block_supervisor_leave_token(event) is distinct from jsonb_build_object('claims',claims) then
                raise exception 'eligible pilot claims changed or rejected';
            end if;
        end loop;
    end loop;
end $before$;
reset role;
insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date)
 values('b6b6027f-2dcf-4d22-a148-3580042c2594','ab000000-0000-4000-8000-000000000001','leave','individual',
 (statement_timestamp() at time zone 'Asia/Aden')::date,(statement_timestamp() at time zone 'Asia/Aden')::date);
insert into public.at_leave_permission_members values
 ('b6b6027f-2dcf-4d22-a148-3580042c2594','ab000000-0000-4000-8000-000000000001','c819ef6c-3d26-4ceb-9a40-5d1c3cb1611f');
update public.at_leave_permission_grants set is_frozen=true
 where organization_id='b6b6027f-2dcf-4d22-a148-3580042c2594' and id='ab000000-0000-4000-8000-000000000001';
set local role supabase_auth_admin;
do $after$ declare actor record; method text; claims jsonb; event jsonb; response jsonb; begin
    for actor in select * from jsonb_each_text(current_setting('altamam.test_hook_actors')::jsonb) loop
        foreach method in array array['password','token_refresh'] loop
            claims := jsonb_build_object('role','authenticated','sub',actor.value,'probe','synthetic');
            event := jsonb_build_object('user_id',actor.value,'claims',claims,'authentication_method',method);
            response := at_access.block_supervisor_leave_token(event);
            if actor.key='supervisor' then
                if (response->'error'->>'http_code') is distinct from '403' or response ? 'claims' then
                    raise exception 'supervisor on leave accepted by hook';
                end if;
            elsif response is distinct from jsonb_build_object('claims',claims) then
                raise exception 'administrator claims changed or rejected';
            end if;
        end loop;
    end loop;
end $after$;
reset role;
select 'PILOT_HOOK_12_CASES_PASS';
rollback;
"""), "PILOT_HOOK_12_CASES_PASS")
                self.assertEqual(sql("select count(*) from public.at_leave_permission_grants;"), "0")
                self.assertEqual(sql("select count(*) from public.at_leave_permission_members;"), "0")
                self.assertEqual(sql("select string_agg(role || '=' || user_id::text, ',' order by role) from public.at_memberships;"), actor_snapshot)
                # Run the exact hosted rehearsal on the disposable staging-shaped database.
                # It must refuse fixture drift and must never persist grants.
                hosted = (ROOT / "server/cloud_pilot_hook_leave_rehearsal.sql").read_text()
                self.assertTrue(hosted.strip().endswith("rollback;"))
                self.assertNotRegex(hosted.lower(), r"(?m)^\s*(?:commit|grant|revoke|alter|drop|truncate|create)\b")
                self.assertNotRegex(hosted.lower(), r"\b(?:insert\s+into|update|delete\s+from)\s+auth\.")
                self.assertEqual(sql(hosted), "PILOT_HOOK_LEAVE_REHEARSAL_PASS|30")
                self.assertEqual(sql("select count(*) from public.at_leave_permission_grants;"), "0")
                self.assertEqual(sql("select count(*) from public.at_leave_permission_members;"), "0")
                self.assertEqual(sql("select string_agg(role || '=' || user_id::text, ',' order by role) from public.at_memberships;"), actor_snapshot)
                sql(hosted.replace("c95134c9-07b1-4f9b-a263-554b7f95c763", "00000000-0000-4000-8000-000000000099"), success=False)
                sql("insert into auth.users(id,email,email_confirmed_at) values (gen_random_uuid(),'extra@bingattban.com',now());")
                sql(hosted, success=False)
                sql("delete from auth.users where email='extra@bingattban.com';")
                self.assertEqual(sql("select count(*) from public.at_leave_permission_grants;"), "0")
                self.assertEqual(sql("select count(*) from public.at_leave_permission_members;"), "0")
                self.assertEqual(sql("select string_agg(role || '=' || user_id::text, ',' order by role) from public.at_memberships;"), actor_snapshot)
                # Read-only gateway readiness on the bound fixture. No runtime deployment.
                from pilot_execution_candidate import MANAGED_AUTH_PREFLIGHT, MANAGED_CREATOR_PREFLIGHT
                gateway = (ROOT / "server/cloud_pilot_bound_gateway_preflight.sql").read_text()
                self.assertIn(MANAGED_AUTH_PREFLIGHT.strip(), gateway)
                self.assertIn(MANAGED_CREATOR_PREFLIGHT.strip(), gateway)
                self.assertIn("repeatable read read only", gateway.lower())
                self.assertTrue(gateway.strip().endswith("rollback;"))
                self.assertNotRegex(gateway.lower(), r"(?m)^\s*(?:commit|grant|revoke|alter|drop|truncate|create|insert|update|delete)\b")
                self.assertEqual(sql(gateway), "BOUND_GATEWAY_PREFLIGHT_PASS_ONLY|3|1|34")
                sql(gateway.replace("c95134c9-07b1-4f9b-a263-554b7f95c763", "00000000-0000-4000-8000-000000000099"), success=False)
                sql("insert into auth.users(id,email,email_confirmed_at) values (gen_random_uuid(),'extra@bingattban.com',now());")
                sql(gateway, success=False)
                sql("delete from auth.users where email='extra@bingattban.com';")
                sql("create role altamam_fence_gateway nologin;")
                sql(gateway, success=False)
                sql("drop role altamam_fence_gateway;")
                sql("alter function at_private.require_session_binding(uuid,uuid) security definer;")
                sql(gateway, success=False)
                sql("alter function at_private.require_session_binding(uuid,uuid) security invoker;")
                self.assertEqual(sql(gateway), "BOUND_GATEWAY_PREFLIGHT_PASS_ONLY|3|1|34")
                self.assertEqual(sql("select string_agg(role || '=' || user_id::text, ',' order by role) from public.at_memberships;"), actor_snapshot)
                # Rehearse the reviewed candidate after all three roles are bound.
                from cloud_pilot_bound_gateway_rehearsal import rehearsal_sql, PROJECT_REF
                bound_rehearsal = rehearsal_sql(PROJECT_REF)
                def gateway_baseline():
                    self.assertEqual(sql(gateway), "BOUND_GATEWAY_PREFLIGHT_PASS_ONLY|3|1|34")
                    self.assertEqual(sql("select count(*) from pg_catalog.pg_roles where rolname in ('altamam_fence_gateway','altamam_fence_executor');"), "0")
                    self.assertEqual(sql("select to_regnamespace('at_pilot_exec') is null;"), "t")
                    self.assertEqual(sql("select prosecdef from pg_proc where oid='at_private.require_session_binding(uuid,uuid)'::regprocedure;"), "f")
                    self.assertEqual(sql("select string_agg(role || '=' || user_id::text, ',' order by role) from public.at_memberships;"), actor_snapshot)
                # Exact staging-shaped rehearsal of the new leave policy, including
                # independent restoration checks after a deliberately failed probe.
                from cloud_pilot_admin_leave_rehearsal import rehearsal_sql as leave_rehearsal_sql
                with self.assertRaises(ValueError):
                    leave_rehearsal_sql("wrong-project")
                leave_rehearsal = leave_rehearsal_sql(PROJECT_REF)
                self.assertTrue(leave_rehearsal.strip().endswith("rollback;"))
                self.assertNotRegex(leave_rehearsal.lower(), r"(?m)^\s*commit\b")
                definitions = """select string_agg(pg_get_functiondef(oid), E'\\n' order by oid)
                    from pg_proc where oid in ('at_access.active_membership(uuid)'::regprocedure,
                    'at_access.block_supervisor_leave_token(jsonb)'::regprocedure,
                    'at_private.require_active_role(uuid,uuid,uuid)'::regprocedure);"""
                original_definitions = sql(definitions)
                def leave_baseline():
                    gateway_baseline()
                    self.assertEqual(sql(definitions), original_definitions)
                    self.assertEqual(sql("select count(*) from public.at_memberships where role='admin' and linked_employee_id is null;"), "1")
                    self.assertEqual(sql("select count(*) from public.at_leave_permission_grants;"), "0")
                    self.assertEqual(sql("select count(*) from public.at_leave_permission_members;"), "0")
                # Review an explicitly selected account and employee without modifying the fixture.
                from cloud_pilot_admin_binding_review import review_sql
                admin_actor = sql("select user_id from public.at_memberships where role='admin';")
                other_actor = sql("select user_id from public.at_memberships where role='supervisor';")
                with self.assertRaises(ValueError):
                    review_sql("wrong-project", admin_actor, "PILOT-ALLOW")
                with self.assertRaises(ValueError):
                    review_sql(PROJECT_REF, admin_actor, "PILOT-SUP")
                with self.assertRaises(ValueError):
                    review_sql(PROJECT_REF, "invalid-uuid", "PILOT-ALLOW")
                for code in ("PILOT-ALLOW", "PILOT-DENY"):
                    selection = review_sql(PROJECT_REF, admin_actor, code)
                    self.assertIn("repeatable read read only", selection)
                    self.assertTrue(selection.strip().endswith("rollback;"))
                    self.assertNotRegex(selection.lower(), r"(?m)^\s*(?:insert|update|delete|commit|grant|revoke|alter|drop|truncate|create)\b")
                    self.assertEqual(sql(selection), "PILOT_ADMIN_SELECTION_REVIEW_ONLY|" + code)
                    leave_baseline()
                    sql(review_sql(PROJECT_REF, other_actor, code), success=False)
                    leave_baseline()
                    # Drift only in the selection guard, not the shared fixture guard.
                    sql(selection.replace("and employee_code='" + code + "'", "and employee_code='PILOT-FOREIGN'"), success=False)
                    leave_baseline()
                # Exercise the exact reviewed selection under the temporary policy;
                # both candidate employees must pass and restore the original fixture.
                from cloud_pilot_admin_leave_rehearsal import selected_rehearsal_sql
                with self.assertRaises(ValueError):
                    selected_rehearsal_sql(PROJECT_REF, admin_actor, "PILOT-SUP")
                with self.assertRaises(ValueError):
                    selected_rehearsal_sql(PROJECT_REF, "invalid-uuid", "PILOT-ALLOW")
                with self.assertRaises(ValueError):
                    selected_rehearsal_sql("wrong-project", admin_actor, "PILOT-ALLOW")
                for code in ("PILOT-ALLOW", "PILOT-DENY"):
                    selected = selected_rehearsal_sql(PROJECT_REF, admin_actor, code)
                    self.assertTrue(selected.strip().endswith("rollback;"))
                    self.assertNotRegex(selected.lower(), r"(?m)^\s*commit\b")
                    self.assertEqual(sql(selected), "PILOT_ADMIN_LEAVE_REHEARSAL_PASS_ROLLBACK_ONLY|60")
                    leave_baseline()
                    sql(selected_rehearsal_sql(PROJECT_REF, other_actor, code), success=False)
                    leave_baseline()
                    sql(selected.replace("savepoint both_case;", "select 1/0; savepoint both_case;"), success=False)
                    leave_baseline()
                    sql(selected.replace("and employee_code='" + code + "'", "and employee_code='PILOT-FOREIGN'"), success=False)
                    leave_baseline()
                self.assertEqual(sql(leave_rehearsal), "PILOT_ADMIN_LEAVE_REHEARSAL_PASS_ROLLBACK_ONLY|60")
                leave_baseline()
                sql(leave_rehearsal.replace("savepoint admin_case;", "select 1/0; savepoint admin_case;"), success=False)
                leave_baseline()
                sql(leave_rehearsal.replace("c95134c9-07b1-4f9b-a263-554b7f95c763", "00000000-0000-4000-8000-000000000099"), success=False)
                leave_baseline()
                # Candidate installation is exercised permanently only in this disposable DB.
                from cloud_pilot_admin_leave_recovery_plan import recovery_plan
                with self.assertRaises(ValueError):
                    recovery_plan("wrong-project", admin_actor, "PILOT-ALLOW")
                with self.assertRaises(ValueError):
                    recovery_plan(PROJECT_REF, admin_actor, "PILOT-SUP")
                with self.assertRaises(ValueError):
                    recovery_plan(PROJECT_REF, "invalid-uuid", "PILOT-ALLOW")
                from cloud_pilot_admin_leave_install_plan import install_plan, definitions as reviewed_definitions, BASELINE, FUNCTIONS
                with self.assertRaises(ValueError):
                    install_plan("wrong-project", admin_actor, "PILOT-ALLOW")
                with self.assertRaises(ValueError):
                    install_plan(PROJECT_REF, admin_actor, "PILOT-SUP")
                with self.assertRaises(ValueError):
                    install_plan(PROJECT_REF, "invalid-uuid", "PILOT-ALLOW")
                from cloud_pilot_installed_leave_review import review_sql as installed_review
                from cloud_pilot_managed_leave_review import managed_sql, OPERATIONS, OWNER_GUARD
                for operation, (_, count, status, terminal) in OPERATIONS.items():
                    source = managed_sql(operation, PROJECT_REF, admin_actor, "PILOT-ALLOW")
                    self.assertTrue(source.strip().endswith(terminal))
                    self.assertEqual(source.count(OWNER_GUARD), count)
                    self.assertNotIn("set local role supabase_auth_admin;", source)
                    self.assertIn("'" + status + "_OWNER_ONLY'", source)
                    with self.assertRaises(ValueError):
                        managed_sql(operation, "wrong-project", admin_actor, "PILOT-ALLOW")
                with self.assertRaises(ValueError):
                    managed_sql("unknown", PROJECT_REF, admin_actor, "PILOT-ALLOW")
                for code in ("PILOT-ALLOW", "PILOT-DENY"):
                    review = installed_review(PROJECT_REF, admin_actor, code)
                    self.assertIn("repeatable read read only", review)
                    self.assertTrue(review.strip().endswith("rollback;"))
                    self.assertNotRegex(review.lower(), r"(?m)^\s*(?:commit|insert|update|delete|create|alter|drop|grant|revoke)\b")
                    sql(review, success=False)
                    leave_baseline()
                    def managed(operation):
                        return managed_sql(operation, PROJECT_REF, admin_actor, code)
                    self.assertEqual(sql(managed("rehearse-leave")),
                                     "PILOT_ADMIN_LEAVE_REHEARSAL_PASS_ROLLBACK_ONLY_OWNER_ONLY|60")
                    leave_baseline()
                    self.assertEqual(sql(managed("install-leave").replace("commit;", "rollback;")),
                                     "PILOT_ADMIN_LEAVE_INSTALL_PLAN_PASS_OWNER_ONLY")
                    leave_baseline()
                    install = install_plan(PROJECT_REF, admin_actor, code)
                    self.assertTrue(install.strip().endswith("commit;"))
                    self.assertEqual(sql(install.replace("commit;", "rollback;")), "PILOT_ADMIN_LEAVE_INSTALL_PLAN_PASS")
                    leave_baseline()
                    sql(install_plan(PROJECT_REF, other_actor, code), success=False)
                    leave_baseline()
                    sql(install.replace("select 'PILOT_ADMIN_LEAVE_INSTALL_PLAN_PASS'", "select 1/0; select 'PILOT_ADMIN_LEAVE_INSTALL_PLAN_PASS'"), success=False)
                    leave_baseline()
                    # Reject an incorrect original function body even with unchanged ACL and identity.
                    original = reviewed_definitions(BASELINE)["at_access.block_supervisor_leave_token"][0]
                    restore = original.replace("create function", "create or replace function", 1)
                    drift = restore.replace("لا يمكن تسجيل الدخول خلال الإجازة المعتمدة", "synthetic drift")
                    self.assertNotEqual(drift, restore)
                    sql(drift)
                    sql(install, success=False)
                    sql(restore)
                    leave_baseline()
                    self.assertEqual(sql(install), "PILOT_ADMIN_LEAVE_INSTALL_PLAN_PASS")
                    self.assertEqual(sql("select e.employee_code from public.at_memberships m join public.at_employees e on e.organization_id=m.organization_id and e.id=m.linked_employee_id where m.role='admin';"), code)
                    self.assertNotEqual(sql(definitions), original_definitions)
                    sql(install, success=False)
                    # Recover the exact committed disposable fixture; refuse drift and wrong selection.
                    recovery = recovery_plan(PROJECT_REF, admin_actor, code)
                    self.assertTrue(recovery.strip().endswith("commit;"))
                    installed_defs = sql(definitions)
                    installed_members = sql("select jsonb_agg(to_jsonb(m) order by user_id)::text from public.at_memberships m;")
                    def still_installed():
                        self.assertEqual(sql(definitions), installed_defs)
                        self.assertEqual(sql("select jsonb_agg(to_jsonb(m) order by user_id)::text from public.at_memberships m;"), installed_members)
                    self.assertEqual(sql(managed("review-leave")), "PILOT_INSTALLED_LEAVE_REVIEW_PASS_ONLY_OWNER_ONLY|6")
                    self.assertEqual(sql(managed("recover-leave").replace("commit;", "rollback;")),
                                     "PILOT_ADMIN_LEAVE_RECOVERY_PLAN_PASS_OWNER_ONLY")
                    still_installed()
                    sql("grant execute on function at_access.block_supervisor_leave_token(jsonb) to authenticated;")
                    sql(managed("review-leave"), success=False)
                    # Exercise the owner guard independently of the preflight.
                    sql(OWNER_GUARD, success=False)
                    sql("revoke execute on function at_access.block_supervisor_leave_token(jsonb) from authenticated;")
                    still_installed()
                    # Independently review installed state and reject actual metadata drift.
                    self.assertEqual(sql(review), "PILOT_INSTALLED_LEAVE_REVIEW_PASS_ONLY|6")
                    still_installed()
                    sql(installed_review(PROJECT_REF, other_actor, code), success=False)
                    still_installed()
                    wrong = "PILOT-DENY" if code == "PILOT-ALLOW" else "PILOT-ALLOW"
                    sql(installed_review(PROJECT_REF, admin_actor, wrong), success=False)
                    still_installed()
                    for change, undo in (
                        ("alter function at_access.active_membership(uuid) security invoker;",
                         "alter function at_access.active_membership(uuid) security definer;"),
                        ("alter function at_access.active_membership(uuid) volatile;",
                         "alter function at_access.active_membership(uuid) stable;"),
                        ("grant execute on function at_private.require_active_role(uuid,uuid,uuid) to authenticated;",
                         "revoke execute on function at_private.require_active_role(uuid,uuid,uuid) from authenticated;"),
                    ):
                        sql(change)
                        sql(review, success=False)
                        sql(undo)
                        self.assertEqual(sql(review), "PILOT_INSTALLED_LEAVE_REVIEW_PASS_ONLY|6")
                        still_installed()
                    # The gateway's original guard expects an unlinked admin; the combined
                    # rehearsal must instead accept only the exact installed leave policy.
                    from cloud_pilot_leave_gateway_rehearsal import rehearsal_sql as combined_rehearsal
                    combined = combined_rehearsal(PROJECT_REF, admin_actor, code)
                    self.assertTrue(combined.strip().endswith("rollback;"))
                    self.assertNotRegex(combined.lower(), r"(?m)^\s*commit\b")
                    def combined_restored():
                        still_installed()
                        self.assertEqual(sql("select count(*) from pg_roles where rolname in ('altamam_fence_gateway','altamam_fence_executor');"), "0")
                        self.assertEqual(sql("select to_regnamespace('at_pilot_exec') is null;"), "t")
                        self.assertEqual(sql("select prosecdef from pg_proc where oid='at_private.require_session_binding(uuid,uuid)'::regprocedure;"), "f")
                        self.assertEqual(sql("select count(*) from at_private.attendance_operation_fences;"), "0")
                    self.assertEqual(sql(managed("rehearse-gateway")), "PILOT_LEAVE_DISABLED_GATEWAY_REHEARSAL_PASS_ROLLBACK_ONLY_OWNER_ONLY|18")
                    combined_restored()
                    self.assertEqual(sql(managed("install-disabled-gateway").replace("commit;", "rollback;")),
                                     "PILOT_LEAVE_GATEWAY_INSTALL_PLAN_PASS_OWNER_ONLY")
                    combined_restored()
                    self.assertEqual(sql(combined), "PILOT_LEAVE_DISABLED_GATEWAY_REHEARSAL_PASS_ROLLBACK_ONLY|18")
                    combined_restored()
                    sql(combined_rehearsal(PROJECT_REF, other_actor, code), success=False)
                    combined_restored()
                    sql(combined.replace("create schema at_pilot_exec;", "create schema at_pilot_exec; select 1/0;"), success=False)
                    combined_restored()
                    sql(combined.replace("drop schema at_pilot_exec restrict;", "select 1/0; drop schema at_pilot_exec restrict;"), success=False)
                    combined_restored()
                    # Exercise persistent disabled gateway install and recovery only in this fixture.
                    from cloud_pilot_leave_gateway_plan import plan as combined_plan
                    gateway_install = combined_plan(PROJECT_REF, admin_actor, code)
                    gateway_recover = combined_plan(PROJECT_REF, admin_actor, code, recover=True)
                    self.assertEqual(sql(gateway_install.replace("commit;", "rollback;")), "PILOT_LEAVE_GATEWAY_INSTALL_PLAN_PASS")
                    combined_restored()
                    sql(gateway_recover, success=False)
                    combined_restored()
                    sql(gateway_install.replace("select 'PILOT_LEAVE_GATEWAY_INSTALL_PLAN_PASS'", "select 1/0; select 'PILOT_LEAVE_GATEWAY_INSTALL_PLAN_PASS'"), success=False)
                    combined_restored()
                    self.assertEqual(sql(gateway_install), "PILOT_LEAVE_GATEWAY_INSTALL_PLAN_PASS")
                    def gateway_still_disabled():
                        still_installed()
                        self.assertEqual(sql("select count(*) from pg_roles where rolname in ('altamam_fence_gateway','altamam_fence_executor') and not rolcanlogin;"), "2")
                        self.assertEqual(sql("select count(*) from pg_authid where rolname in ('altamam_fence_gateway','altamam_fence_executor') and rolpassword is null;"), "2")
                        self.assertEqual(sql("select count(*) from at_private.attendance_operation_fences;"), "0")
                    gateway_still_disabled()
                    self.assertEqual(sql(managed("recover-disabled-gateway").replace("commit;", "rollback;")),
                                     "PILOT_LEAVE_GATEWAY_RECOVERY_PLAN_PASS_OWNER_ONLY")
                    gateway_still_disabled()
                    sql(review, success=False)
                    gateway_still_disabled()
                    sql(gateway_install, success=False)
                    gateway_still_disabled()
                    sql(recovery, success=False)
                    gateway_still_disabled()
                    sql(combined_plan(PROJECT_REF, other_actor, code, recover=True), success=False)
                    gateway_still_disabled()
                    sql(gateway_recover.replace("select 'PILOT_LEAVE_GATEWAY_RECOVERY_PLAN_PASS'", "select 1/0; select 'PILOT_LEAVE_GATEWAY_RECOVERY_PLAN_PASS'"), success=False)
                    gateway_still_disabled()
                    self.assertEqual(sql(gateway_recover.replace("commit;", "rollback;")), "PILOT_LEAVE_GATEWAY_RECOVERY_PLAN_PASS")
                    gateway_still_disabled()
                    self.assertEqual(sql(gateway_recover), "PILOT_LEAVE_GATEWAY_RECOVERY_PLAN_PASS")
                    combined_restored()
                    self.assertEqual(sql(review), "PILOT_INSTALLED_LEAVE_REVIEW_PASS_ONLY|6")
                    sql(gateway_recover, success=False)
                    combined_restored()
                    self.assertEqual(sql(recovery.replace("commit;", "rollback;")), "PILOT_ADMIN_LEAVE_RECOVERY_PLAN_PASS")
                    still_installed()
                    sql(recovery_plan(PROJECT_REF, other_actor, code), success=False)
                    still_installed()
                    wrong_code = "PILOT-DENY" if code == "PILOT-ALLOW" else "PILOT-ALLOW"
                    sql(recovery_plan(PROJECT_REF, admin_actor, wrong_code), success=False)
                    still_installed()
                    sql(recovery.replace("select 'PILOT_ADMIN_LEAVE_RECOVERY_PLAN_PASS'", "select 1/0; select 'PILOT_ADMIN_LEAVE_RECOVERY_PLAN_PASS'"), success=False)
                    still_installed()
                    sql(recovery.replace("c95134c9-07b1-4f9b-a263-554b7f95c763", "00000000-0000-4000-8000-000000000099"), success=False)
                    still_installed()
                    self.assertEqual(sql(recovery), "PILOT_ADMIN_LEAVE_RECOVERY_PLAN_PASS")
                    leave_baseline()
                    sql(recovery, success=False)
                    leave_baseline()
                    sql(combined, success=False)
                    leave_baseline()
                self.assertEqual(sql(bound_rehearsal), "BOUND_GATEWAY_REHEARSAL_PASS_ROLLBACK_ONLY|3")
                gateway_baseline()
                sql(bound_rehearsal.replace("c95134c9-07b1-4f9b-a263-554b7f95c763", "00000000-0000-4000-8000-000000000099"), success=False)
                gateway_baseline()
                # Force failure after the candidate is created; session close must roll back DDL.
                sql(bound_rehearsal.replace("select 'BOUND_GATEWAY_REHEARSAL_PASS_ROLLBACK_ONLY'", "select 1/0; select 'BOUND_GATEWAY_REHEARSAL_PASS_ROLLBACK_ONLY'"), success=False)
                gateway_baseline()
                # The following installation is permitted only inside this disposable cluster.
                from cloud_pilot_disabled_gateway_install_plan import disabled_install_plan
                disabled = disabled_install_plan(PROJECT_REF)
                sql(disabled.replace("select 'DISABLED_GATEWAY_INSTALL_PLAN_POSTFLIGHT_PASS'", "select 1/0; select 'DISABLED_GATEWAY_INSTALL_PLAN_POSTFLIGHT_PASS'"), success=False)
                gateway_baseline()
                self.assertEqual(sql(disabled), "DISABLED_GATEWAY_INSTALL_PLAN_POSTFLIGHT_PASS")
                self.assertEqual(sql("select count(*) from pg_roles where rolname in ('altamam_fence_gateway','altamam_fence_executor') and not rolcanlogin;"), "2")
                self.assertEqual(sql("select to_regnamespace('at_pilot_exec') is not null;"), "t")
                self.assertEqual(sql("select count(*) from pg_authid where rolname in ('altamam_fence_gateway','altamam_fence_executor') and rolpassword is null;"), "2")
                self.assertEqual(sql("select pg_has_role('altamam_fence_gateway','altamam_fence_executor','MEMBER');"), "f")
                self.assertEqual(sql("select string_agg(role || '=' || user_id::text, ',' order by role) from public.at_memberships;"), actor_snapshot)
                blocked_login = run("psql", "-X", "-w", "-qAt", "-h", sock, "-p", "55439",
                                    "-U", "altamam_fence_gateway", "-d", database,
                                    "-c", "select 1")
                self.assertNotEqual(blocked_login.returncode, 0)
                self.assertIn("not permitted to log in", blocked_login.stderr)
                sql(disabled, success=False)
                self.assertEqual(sql("select count(*) from pg_roles where rolname in ('altamam_fence_gateway','altamam_fence_executor') and not rolcanlogin;"), "2")
                from cloud_pilot_disabled_gateway_review import review_sql
                review = review_sql(PROJECT_REF)
                self.assertEqual(sql(review), "DISABLED_GATEWAY_REVIEW_PASS_ONLY")
                # Deliberate drift in disposable cluster only, independently restore each case.
                for change, restore in (
                    ("alter role altamam_fence_gateway login;", "alter role altamam_fence_gateway nologin;"),
                    ("grant usage on schema at_pilot_exec to authenticated;", "revoke usage on schema at_pilot_exec from authenticated;"),
                    ("grant select on public.at_employees to altamam_fence_gateway;", "revoke select on public.at_employees from altamam_fence_gateway;"),
                    ("alter policy pilot_executor_no_update on public.at_employees with check (true);",
                     "alter policy pilot_executor_no_update on public.at_employees with check (false);"),
                ):
                    with self.subTest(drift=change):
                        sql(change)
                        try:
                            sql(review, success=False)
                        finally:
                            sql(restore)
                        self.assertEqual(sql(review), "DISABLED_GATEWAY_REVIEW_PASS_ONLY")
                self.assertEqual(sql("select string_agg(role || '=' || user_id::text, ',' order by role) from public.at_memberships;"), actor_snapshot)
                # Reverse plan is exercised only in the disposable cluster.
                from cloud_pilot_disabled_gateway_recovery_plan import recovery_plan
                recovery = recovery_plan(PROJECT_REF)
                # An unexpected object must block DROP SCHEMA RESTRICT and roll back the entire plan.
                sql("create table at_pilot_exec.unexpected_dependency(id integer);")
                sql(recovery, success=False)
                self.assertEqual(sql(review), "DISABLED_GATEWAY_REVIEW_PASS_ONLY")
                self.assertEqual(sql("select to_regclass('at_pilot_exec.unexpected_dependency') is not null;"), "t")
                sql("drop table at_pilot_exec.unexpected_dependency;")
                # Extra privileges outside the reviewed candidate must not be silently removed.
                sql("create table public.recovery_unexpected_dependency(id integer);")
                sql("grant select on public.recovery_unexpected_dependency to altamam_fence_executor;")
                sql(recovery, success=False)
                self.assertEqual(sql(review), "DISABLED_GATEWAY_REVIEW_PASS_ONLY")
                self.assertEqual(sql("select has_table_privilege('altamam_fence_executor','public.recovery_unexpected_dependency','SELECT');"), "t")
                sql("revoke select on public.recovery_unexpected_dependency from altamam_fence_executor;")
                sql("drop table public.recovery_unexpected_dependency;")
                sql(recovery.replace("select 'DISABLED_GATEWAY_RECOVERY_PLAN_POSTFLIGHT_PASS'", "select 1/0; select 'DISABLED_GATEWAY_RECOVERY_PLAN_POSTFLIGHT_PASS'"), success=False)
                self.assertEqual(sql(review), "DISABLED_GATEWAY_REVIEW_PASS_ONLY")
                self.assertEqual(sql(recovery), "DISABLED_GATEWAY_RECOVERY_PLAN_POSTFLIGHT_PASS")
                gateway_baseline()
                sql(recovery, success=False)
                gateway_baseline()
                self.assertEqual(sql(disabled), "DISABLED_GATEWAY_INSTALL_PLAN_POSTFLIGHT_PASS")
                self.assertEqual(sql(review), "DISABLED_GATEWAY_REVIEW_PASS_ONLY")
                self.assertEqual(sql(recovery), "DISABLED_GATEWAY_RECOVERY_PLAN_POSTFLIGHT_PASS")
                gateway_baseline()
            finally:
                if (data / "postmaster.pid").exists():
                    stopped = run("pg_ctl", "-D", data, "-m", "immediate", "-w", "-t", "30", "stop")
                    self.assertEqual(stopped.returncode, 0, stopped.stderr)


if __name__ == "__main__":
    unittest.main()
