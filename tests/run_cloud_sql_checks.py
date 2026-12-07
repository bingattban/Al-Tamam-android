#!/usr/bin/env python3
"""Run the cloud schema and fixtures in a disposable local PostgreSQL cluster."""
import argparse
import importlib.util
import os
import re
import select
import time
from contextlib import contextmanager
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'server'))
from schema_setup_plan import SUFFIXES, verify_plan
BINARIES = ('initdb', 'pg_ctl', 'psql')
# Phase 132: exact reviewed access-boundary policy inventory, not a learned count.
EXPECTED_POLICY_COUNT = 34
# Minimal Auth compatibility shim; this is NOT a full Supabase Auth instance.
BOOTSTRAP = """
create role anon nologin;
create role authenticated nologin;
create role service_role nologin bypassrls;
create role supabase_auth_admin nologin;
create schema auth;
create table auth.users(id uuid primary key, banned_until timestamptz, deleted_at timestamptz,
    is_anonymous boolean not null default false);
create table auth.sessions(id uuid primary key, user_id uuid not null references auth.users(id),
    not_after timestamptz);
create function auth.uid() returns uuid language sql stable set search_path = '' as $$
    select coalesce(nullif(current_setting('request.jwt.claim.sub',true),''),
        nullif(current_setting('request.jwt.claims',true),'')::jsonb->>'sub')::uuid;
$$;
create function auth.jwt() returns jsonb language sql stable set search_path = '' as $$
    select nullif(current_setting('request.jwt.claims',true),'')::jsonb;
$$;
grant execute on function auth.jwt() to anon,authenticated,service_role;
grant usage on schema auth to anon,authenticated,service_role;
grant execute on function auth.uid() to anon,authenticated,service_role;
-- Simulate permissive hosted default ACLs so the final gate tests actual revocations.
alter default privileges grant all on tables to anon,authenticated,service_role;
alter default privileges grant execute on functions to anon,authenticated,service_role;
-- Stress the Auth hook role too; only its hook must remain callable after final schema.
alter default privileges grant all on tables to supabase_auth_admin;
alter default privileges grant execute on functions to supabase_auth_admin;
"""
EMPTY_CHECK = """
do $$ declare r record; n bigint; begin
    for r in select schemaname,tablename from pg_catalog.pg_tables
        where schemaname in ('public','at_private','at_access','auth') loop
        execute format('select count(*) from %I.%I',r.schemaname,r.tablename) into n;
        if n<>0 then raise exception 'fixture leaked rows into %.%',r.schemaname,r.tablename; end if;
    end loop;
end $$;
"""

def clean_environment():
    # Never inherit PGHOST, PGDATABASE, PGSERVICE, credentials, or PGOPTIONS.
    return {k: v for k, v in os.environ.items() if not k.upper().startswith('PG')}


def find_bins(env):
    candidates = []
    # Prefer an explicitly selected complete PostgreSQL toolchain on PATH.
    init = shutil.which('initdb')
    if init:
        candidates.append(Path(init).resolve().parent)
    config = shutil.which('pg_config')
    if config:
        result = subprocess.run([config, '--bindir'], env=env, capture_output=True, text=True, check=False)
        if result.returncode == 0:
            candidates.append(Path(result.stdout.strip()))
    for directory in candidates:
        if all((directory / name).is_file() and os.access(directory / name, os.X_OK) for name in BINARIES):
            return {name: str(directory / name) for name in BINARIES}
    raise RuntimeError('PostgreSQL server tools (initdb, pg_ctl, psql) are required')


def check_service_role_baseline(sql):
    """Probe only the disposable cluster; never grant a real gateway role."""
    path = ROOT / 'tests' / 'service_role_preflight.sql'
    role = 'altamam_runtime_probe'
    def check(candidate, expected_reason=None):
        try:
            result = sql('-v', f'candidate_role={candidate}', '-f', path,
                         capture_output=True, text=True)
        except subprocess.CalledProcessError as exc:
            if (expected_reason is None or exc.returncode != 3
                    or 'service role preflight rejected' not in (exc.stderr or '')
                    or expected_reason not in (exc.stdout or '')):
                raise
        else:
            if expected_reason is not None or 'PASS: isolated role baseline only' not in result.stdout:
                raise RuntimeError('Unexpected service role preflight result')
    # PUBLIC has TEMP by default. Harden only this disposable database;
    # never run this fixture on a hosted/shared database.
    sql(input='revoke temporary on database postgres from public;', text=True)
    sql(input=f'create role {role} login noinherit nosuperuser nocreaterole nocreatedb noreplication nobypassrls;', text=True)
    check(role)
    check('altamam_runtime_missing', 'candidate missing')
    check('altamam_test', 'unsafe role attributes')
    probes = (
        (f'grant temporary on database postgres to {role};',
         f'revoke temporary on database postgres from {role};', 'database temporary access'),
        (f'alter role {role} set search_path to public;',
         f'alter role {role} reset search_path;', 'role startup settings'),
        (f'alter role {role} in database postgres set statement_timeout to 0;',
         f'alter role {role} in database postgres reset statement_timeout;', 'role startup settings'),
        (f'create table public.runtime_probe_data(id integer); grant select on public.runtime_probe_data to {role};',
         'drop table public.runtime_probe_data;', 'table or column access'),
        (f'create sequence public.runtime_probe_seq; grant usage on sequence public.runtime_probe_seq to {role};',
         'drop sequence public.runtime_probe_seq;', 'sequence access'),
        ('create function public.runtime_probe_fn() returns integer language sql as $$ select 1 $$;',
         'drop function public.runtime_probe_fn();', 'application function access'),
        (f'grant select (full_name) on public.at_employees to {role};',
         f'revoke select (full_name) on public.at_employees from {role};', 'table or column access'),
        (f'grant execute on function at_private.require_verified_context(uuid,jsonb,text) to {role};',
         f'revoke execute on function at_private.require_verified_context(uuid,jsonb,text) from {role};', 'application function access'),
        (f'grant usage on schema at_private to {role};',
         f'revoke usage on schema at_private from {role};', 'private schema access'),
        (f'grant authenticated to {role};', f'revoke authenticated from {role};', 'role membership'),
        (f'grant {role} to authenticated;', f'revoke {role} from authenticated;', 'role membership'),
        (f'alter role {role} bypassrls;', f'alter role {role} nobypassrls;', 'unsafe role attributes'),
        (f'create schema altamam_role_probe authorization {role};', 'drop schema altamam_role_probe;', 'object ownership'),
    )
    for introduce, remove, reason in probes:
        sql(input=introduce, text=True)
        try:
            check(role, reason)
        finally:
            sql(input=remove, text=True)
        check(role)
    sql(input=f'drop role {role};', text=True)
    sql(input='grant temporary on database postgres to public;', text=True)
    print('PASS: isolated service role baseline and negative probes', flush=True)



def check_schema_shape(sql):
    """Positive and negative schema checks on the disposable cluster only."""
    path = ROOT / 'tests' / 'schema_shape_preflight.sql'
    def check(reject=False):
        try:
            result = sql('-f', path, capture_output=True, text=True)
        except subprocess.CalledProcessError as exc:
            if not reject or exc.returncode != 3 or 'schema shape preflight: target mismatch' not in (exc.stderr or ''):
                raise
        else:
            if reject or 'PASS: selected target schema shape only' not in (result.stderr or ''):
                raise RuntimeError('Unexpected schema shape preflight result')
    check()
    probes = (
        ('alter table at_private.attendance_receipts alter column audit_id drop not null;',
         'alter table at_private.attendance_receipts alter column audit_id set not null;'),
        ('alter table at_private.grant_receipt_members disable row level security;',
         'alter table at_private.grant_receipt_members enable row level security;'),
        ('drop index public.at_attendance_org_date;',
         'create index at_attendance_org_date on public.at_attendance(organization_id, official_date);'),
        ('alter table at_private.grant_receipt_members drop constraint grant_receipt_members_organization_id_audit_id_fkey;',
         'alter table at_private.grant_receipt_members add constraint grant_receipt_members_organization_id_audit_id_fkey foreign key (organization_id,audit_id) references public.at_audit_logs(organization_id,id);'),
        ('alter table public.at_audit_logs disable trigger at_audit_immutable;',
         'alter table public.at_audit_logs enable trigger at_audit_immutable;'),
        ('alter table at_private.attendance_receipts enable replica trigger at_receipt_immutable;',
         'alter table at_private.attendance_receipts enable trigger at_receipt_immutable;'),
        ('alter table public.at_attendance drop constraint at_attendance_revision_check;',
         'alter table public.at_attendance add constraint at_attendance_revision_check check (revision > 0);'),
        ('alter table public.at_attendance drop constraint at_attendance_revision_check; alter table public.at_attendance add constraint at_attendance_revision_check check (revision >= 0);',
         'alter table public.at_attendance drop constraint at_attendance_revision_check; alter table public.at_attendance add constraint at_attendance_revision_check check (revision > 0);'),
        ('alter table public.at_leave_permission_grants alter column is_frozen set default true;',
         'alter table public.at_leave_permission_grants alter column is_frozen set default false;'),
        ('alter table public.at_attendance alter column revision set default 1;',
         'alter table public.at_attendance alter column revision drop default;'),
        ("do $$ declare trg text; begin select t.tgname into strict trg from pg_catalog.pg_trigger t join pg_catalog.pg_constraint c on c.oid=t.tgconstraint join pg_catalog.pg_proc p on p.oid=t.tgfoid where c.conrelid='at_private.grant_receipt_members'::regclass and c.conname='grant_receipt_members_organization_id_audit_id_fkey' and p.proname='RI_FKey_check_ins'; execute format('alter table at_private.grant_receipt_members disable trigger %I',trg); end $$;",
         "do $$ declare trg text; begin select t.tgname into strict trg from pg_catalog.pg_trigger t join pg_catalog.pg_constraint c on c.oid=t.tgconstraint join pg_catalog.pg_proc p on p.oid=t.tgfoid where c.conrelid='at_private.grant_receipt_members'::regclass and c.conname='grant_receipt_members_organization_id_audit_id_fkey' and p.proname='RI_FKey_check_ins'; execute format('alter table at_private.grant_receipt_members enable trigger %I',trg); end $$;"),
        ("create or replace function public.at_reject_immutable_change() returns trigger language plpgsql security invoker set search_path = '' as $$ begin return old; end; $$;",
         "create or replace function public.at_reject_immutable_change() returns trigger\nlanguage plpgsql security invoker set search_path = '' as $$\nbegin\n    raise exception 'immutable history' using errcode = '23514';\nend;\n$$;"),
    )
    for introduce, restore in probes:
        sql(input=introduce, text=True)
        try:
            check(reject=True)
        finally:
            sql(input=restore, text=True)
        check()
    print('PASS: target schema shape and twelve negative probes', flush=True)


def check_access_boundary(sql):
    """Exercise ACL drift on the disposable database; never a live service."""
    path = ROOT / 'tests' / 'access_boundary_preflight.sql'
    def check(reject=False):
        try:
            result = sql('-f', path, capture_output=True, text=True)
        except subprocess.CalledProcessError as exc:
            if not reject or exc.returncode != 3 or 'access boundary preflight: target mismatch' not in (exc.stderr or ''):
                raise
        else:
            if reject or 'PASS: isolated access boundary shape only' not in (result.stderr or ''):
                raise RuntimeError('Unexpected access boundary preflight result')
    check()
    probes = (
        ('create policy at_probe_open on public.at_attendance for select to authenticated using (true);',
         'drop policy at_probe_open on public.at_attendance;'),
        ('drop policy at_membership_live_guard on public.at_memberships;',
         'create policy at_membership_live_guard on public.at_memberships as restrictive for select to authenticated using (at_access.active_membership(organization_id));'),
        ('grant update (revision) on public.at_attendance to authenticated;',
         'revoke update (revision) on public.at_attendance from authenticated;'),
        ('grant select on public.at_attendance to public;',
         'revoke select on public.at_attendance from public;'),
        ('grant execute on function at_private.require_verified_context(uuid,jsonb,text) to anon;',
         'revoke execute on function at_private.require_verified_context(uuid,jsonb,text) from anon;'),
        ('grant execute on function at_access.active_membership(uuid) to authenticated with grant option;',
         'revoke grant option for execute on function at_access.active_membership(uuid) from authenticated;'),
        ('grant usage on schema at_private to service_role;',
         'revoke usage on schema at_private from service_role;'),
        ('alter role authenticated bypassrls;', 'alter role authenticated nobypassrls;'),
        ('alter function at_private.conflict_override_allowed(text,text) volatile;',
         'alter function at_private.conflict_override_allowed(text,text) immutable;'),
        ('create role at_owner_probe nologin; alter schema at_private owner to at_owner_probe;',
         'alter schema at_private owner to altamam_test; drop role at_owner_probe;'),
        ('create role at_owner_probe nologin; alter table public.at_attendance owner to at_owner_probe;',
         'alter table public.at_attendance owner to altamam_test; drop role at_owner_probe;'),
        ('create role at_owner_probe nologin; alter function at_access.active_membership(uuid) owner to at_owner_probe;',
         'alter function at_access.active_membership(uuid) owner to altamam_test; drop role at_owner_probe;'),
        ('create role at_owner_probe nologin; grant altamam_test to at_owner_probe;',
         'revoke altamam_test from at_owner_probe; drop role at_owner_probe;'),
    )
    for introduce, restore in probes:
        sql(input=introduce, text=True)
        try:
            check(reject=True)
        finally:
            sql(input=restore, text=True)
        check()
    print('PASS: access boundary and thirteen negative probes', flush=True)


def policy_fingerprint(sql):
    """Read canonical expressions from the isolated cluster, fail closed on malformed output."""
    result = sql('-qAt', '-f', ROOT / 'tests' / 'policy_predicate_fingerprint.sql',
                 capture_output=True, text=True)
    value = result.stdout.strip()
    if not re.fullmatch(rf'{EXPECTED_POLICY_COUNT}\|[0-9a-f]{{32}}', value):
        raise RuntimeError('Unexpected policy predicate fingerprint output')
    return value


def check_policy_predicates(sql, expected, schema_dir=ROOT / 'server'):
    """Check against the snapshot taken immediately after trusted source installation."""
    if not re.fullmatch(rf'{EXPECTED_POLICY_COUNT}\|[0-9a-f]{{32}}', expected):
        raise RuntimeError('Invalid trusted policy predicate fingerprint')
    def check(reject=False):
        if (policy_fingerprint(sql) != expected) != reject:
            raise RuntimeError('Unexpected policy predicate drift result')
    check()
    # Retain policy name, roles and shape while weakening its actual condition.
    for suffix, name, rel in (('', 'at_attendance_read', 'public.at_attendance'),
                              ('_access_gate', 'at_membership_live_guard', 'public.at_memberships')):
        source = (schema_dir / f'schema{suffix}.sql').read_text()
        match = re.search(r'^create policy ' + name + r' on ' + re.escape(rel)
                          + r'[^;]*?\busing\s*(\(.*?\));', source, re.M | re.S)
        if match is None:
            raise RuntimeError('Trusted policy definition missing: ' + name)
        sql(input=f'alter policy {name} on {rel} using (true);', text=True)
        try:
            check(reject=True)
        finally:
            sql(input=f'alter policy {name} on {rel} using {match[1]};', text=True)
        check()
    print('PASS: canonical policy predicates and two same-shape drift probes', flush=True)


@contextmanager
def hold_audit_lock(connect, relation="public.at_audit_logs"):
    """One private psql connection, deterministic readiness, bounded cleanup."""
    if relation not in ("public.at_audit_logs", "at_private.attendance_edit_roles", "at_private.attendance_edit_tickets"):
        raise ValueError("Unexpected blocker relation")
    with hold_sql_blocker(connect, f"lock table {relation} in share row exclusive mode;"):
        yield


@contextmanager
def hold_sql_blocker(connect, statement):
    """Internal fixed SQL only; do not accept caller-supplied SQL."""
    process = connect()
    try:
        process.stdin.write(f"begin; {statement}\n\\echo AUDIT_LOCK_READY\n".encode())
        process.stdin.flush()
        deadline = time.monotonic() + 10
        received = b''
        while b'AUDIT_LOCK_READY\n' not in received:
            remaining = deadline - time.monotonic()
            if remaining <= 0 or not select.select([process.stdout], [], [], remaining)[0]:
                raise RuntimeError('Audit blocker readiness timeout')
            chunk = os.read(process.stdout.fileno(), 4096)
            if not chunk:
                raise RuntimeError('Audit blocker exited before readiness: ' + received.decode(errors='replace'))
            received += chunk
            if len(received) > 65536:
                raise RuntimeError('Unexpected audit blocker output')
        yield
        _, _ = process.communicate(input=b'rollback;\n\\q\n', timeout=10)
        if process.returncode != 0:
            raise RuntimeError('Audit blocker failed to release cleanly')
    finally:
        if process.poll() is None:
            process.kill()
        process.communicate(timeout=10)


def check_reminder_audit_contention(sql, connect):
    path = ROOT / 'tests' / 'reminder_audit_contention.sql'
    with hold_audit_lock(connect):
        sql('-v', 'blocked=true', '-f', path)
    sql('-v', 'blocked=false', '-f', path)
    sql(input=EMPTY_CHECK, text=True)
    print('PASS: reminder audit contention and recovery', flush=True)


def check_edit_contention(sql, connect):
    path = ROOT / 'tests' / 'attendance_edit_contention.sql'
    for relation in ('attendance_edit_tickets', 'attendance_edit_roles'):
        with hold_audit_lock(connect, 'at_private.' + relation):
            sql('-v', 'blocker=' + relation, '-f', path)
    sql('-v', 'blocker=none', '-f', path)
    sql(input=EMPTY_CHECK, text=True)
    print('PASS: attendance edit contention and recovery', flush=True)


# Fixed synthetic keys shared with grant_row_contention.sql. Never connect to a live database.
GRANT_PROBE_ORG = '60000000-0000-4000-8000-000000000001'
GRANT_ROW_BLOCKERS = {
    'at_organizations': f"select id from public.at_organizations where id='{GRANT_PROBE_ORG}' for update;",
    'at_memberships': f"select user_id from public.at_memberships where organization_id='{GRANT_PROBE_ORG}' for update;",
    'at_employees': f"select id from public.at_employees where organization_id='{GRANT_PROBE_ORG}' and employee_code='2' for update;",
    'at_shifts': f"select id from public.at_shifts where organization_id='{GRANT_PROBE_ORG}' for update;",
    'at_statuses': f"select id from public.at_statuses where organization_id='{GRANT_PROBE_ORG}' for update;",
}


def check_grant_row_contention(sql, connect):
    path = ROOT / 'tests' / 'grant_row_contention.sql'
    sql(input=EMPTY_CHECK, text=True)
    sql('-v', 'seed=true', '-v', 'blocker=none', '-f', path)
    try:
        for relation, statement in GRANT_ROW_BLOCKERS.items():
            with hold_sql_blocker(connect, statement):
                sql('-v', 'seed=false', '-v', 'blocker=' + relation, '-f', path)
        sql('-v', 'seed=false', '-v', 'blocker=none', '-f', path)
    finally:
        # Only the private disposable cluster, already checked empty before seeding.
        sql(input='truncate public.at_organizations, auth.users cascade;', text=True)
    sql(input=EMPTY_CHECK, text=True)
    print('PASS: grant parent-row contention and recovery', flush=True)


def check_prerequisites(with_gateway=False):
    env = clean_environment()
    binaries = find_bins(env)
    if not hasattr(os, 'geteuid') or os.geteuid() == 0:
        raise RuntimeError('Run as an unprivileged Unix user; initdb must not run as root')
    if with_gateway and importlib.util.find_spec("psycopg") is None:
        raise RuntimeError("Gateway integration requires psycopg 3 in the test environment")
    return env, binaries


def run_checks(with_gateway=False):
    plan = verify_plan()
    env, binaries = check_prerequisites(with_gateway)
    # Fixed, private socket directory; no TCP listener or existing server connection.
    with tempfile.TemporaryDirectory(prefix='altamam-pg-', dir='/tmp') as tmp:
        root = Path(tmp)
        # Apply only the exact bytes verified before starting the cluster.
        schema_dir = root / 'verified-sql'
        schema_dir.mkdir(mode=0o700)
        for pair in plan:
            for source in pair:
                (schema_dir / source.name).write_bytes(source.content)
        data = root / 'data'
        socket = root / 'socket'
        socket.mkdir(mode=0o700)
        def run(name, *args, **kwargs):
            return subprocess.run([binaries[name], *map(str, args)], env=env, check=True, **kwargs)
        setup_start = time.monotonic()
        run('initdb', '-D', data, '--auth=trust', '--username=altamam_test', '--encoding=UTF8', '--no-locale', timeout=90)
        print(f'CI_TIMING postgres-initdb {time.monotonic()-setup_start:.3f} seconds', flush=True)
        try:
            start = time.monotonic()
            run('pg_ctl', '-D', data, '-l', root / 'postgres.log', '-o',
                f"-h '' -k {socket} -p 55439", '-w', '-t', '30', 'start', timeout=45)
            print(f'CI_TIMING postgres-start {time.monotonic()-start:.3f} seconds', flush=True)
            def sql(*args, **kwargs):
                return run('psql', '-X', '-w', '-h', socket, '-p', '55439', '-U', 'altamam_test',
                    '-d', 'postgres', '-v', 'ON_ERROR_STOP=1', *args, timeout=180, **kwargs)
            def connect():
                return subprocess.Popen([binaries['psql'], '-X', '-w', '-qAt', '-h', str(socket),
                    '-p', '55439', '-U', 'altamam_test', '-d', 'postgres', '-v', 'ON_ERROR_STOP=1'],
                    env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
            sql(input=BOOTSTRAP, text=True)
            def fixture(suffix):
                name = f'test_schema{suffix}.sql'
                print(f'Running {name}', flush=True)
                sql('-f', schema_dir / name)
                sql(input=EMPTY_CHECK, text=True)
            for suffix in SUFFIXES:
                sql('-f', schema_dir / f'schema{suffix}.sql')
                # Test the historical dispatch contract before the final pilot
                # schema retires it. Final edit-conflict fixtures test its denial.
                if suffix == '_session_dispatch':
                    fixture(suffix)
            trusted_policy_fingerprint = policy_fingerprint(sql)
            for suffix in SUFFIXES:
                if suffix != '_session_dispatch':
                    fixture(suffix)
            # Candidate changes must roll back before baseline checks or gateway integration.
            sql('-f', ROOT / 'server' / 'test_admin_leave_gate_candidate.sql')
            sql(input=EMPTY_CHECK, text=True)
            check_reminder_audit_contention(sql, connect)
            check_edit_contention(sql, connect)
            check_grant_row_contention(sql, connect)
            check_service_role_baseline(sql)
            check_schema_shape(sql)
            check_access_boundary(sql)
            check_policy_predicates(sql, trusted_policy_fingerprint, schema_dir)
            # Only the disposable cluster; gate does not apply or authorize any upgrade.
            sql('-f', ROOT / 'tests' / 'receipt_upgrade_preflight.sql')
            print(f'PASS: {len(SUFFIXES)} schema files and {len(SUFFIXES)} SQL fixture suites')
            if with_gateway:
                sql(input=EMPTY_CHECK, text=True)
                subprocess.run([sys.executable, str(ROOT / 'tests' / 'run_fence_gateway_integration.py'), str(socket)], env=env, check=True, timeout=180)
                # Entire cluster is disposable, and is destroyed in finally.
            else:
                print('NOT RUN: real gateway integration (use --with-gateway)', flush=True)
        finally:
            # Stop this cluster even if startup or a fixture fails. Do not suppress real errors.
            if (data / 'postmaster.pid').exists():
                run('pg_ctl', '-D', data, '-m', 'immediate', '-w', '-t', '30', 'stop', timeout=45)


if __name__ == '__main__':
    try:
        parser = argparse.ArgumentParser(description=__doc__)
        parser.add_argument("--with-gateway", action="store_true", help="require real DB-API gateway integration after SQL checks")
        parser.add_argument("--preflight-only", action="store_true", help="check prerequisites without starting PostgreSQL")
        args = parser.parse_args()
        if args.preflight_only:
            verify_plan()
            check_prerequisites(args.with_gateway)
            if args.with_gateway:
                import jwt
                from cryptography.hazmat.primitives.asymmetric import ec, rsa
                import psycopg
            print('Prerequisites available; no database tests executed.')
        else:
            run_checks(with_gateway=args.with_gateway)
    except (RuntimeError, OSError, ImportError, subprocess.SubprocessError) as exc:
        print(f'Cloud SQL checks failed: {exc}', file=sys.stderr)
        sys.exit(1)
