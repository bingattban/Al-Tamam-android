"""Unapplied candidate for a narrow fence execution principal.

Only exercised by the disposable PostgreSQL integration runner. No installer,
automatic grant application, production readiness assertion or remote connection.
The trusted gateway must verify JWTs before calling these SQL entry points.
The login must never be exposed to app clients; it can supply verified claims.
The separate NOLOGIN principal needs UPDATE rights for PostgreSQL locks; RLS
restricts actual writes on protected tables, and it is not granted to the login.
"""
LOGIN = 'altamam_fence_gateway'
EXECUTOR = 'altamam_fence_executor'
SCHEMA = 'at_pilot_exec'
NORMAL = SCHEMA + '.fence_normal(uuid,jsonb,text,uuid,date,bigint,text,text)'
OVERRIDE = SCHEMA + '.fence_override(uuid,jsonb,text,uuid,uuid,uuid,date,uuid,bigint,text,bigint)'

# Explicit, fixed object names, not user-supplied SQL.
LOCK_TABLES = (
    'public.at_organizations','public.at_memberships','public.at_employees',
    'public.at_employee_history','public.at_supervisor_scope','public.at_statuses',
    'public.at_status_history','public.at_months','public.at_leave_permission_grants',
    'public.at_leave_permission_members','public.at_attendance','public.at_audit_logs',
    'at_private.attendance_receipts','at_private.attendance_edit_roles',
    'at_private.attendance_edit_tickets',
)
AUTH_TABLES = ('auth.sessions','auth.users')
FENCE_TABLE = 'at_private.attendance_operation_fences'
DEPENDENCIES = (
    'at_private.require_session_binding(uuid,uuid)',
    'at_private.require_active_role(uuid,uuid,uuid)',
    'at_private.require_verified_context(uuid,jsonb,text)',
    'at_private.framed_digest(text[])',
    'at_private.lookup_attendance_receipt(uuid,jsonb,text,uuid,date,bigint,text,text)',
    'at_private.fence_attendance_operation(uuid,jsonb,text,uuid,date,bigint,text,text)',
    'at_private.fence_confirmed_override(uuid,jsonb,text,uuid,uuid,uuid,date,uuid,bigint,text)',
)
NORMAL_DEFINITION = """
create function at_pilot_exec.fence_normal(p_org uuid,p_claims jsonb,p_issuer text,
    p_employee uuid,p_date date,p_expected bigint,p_digest text,p_operation text)
returns jsonb language plpgsql volatile security definer set search_path = '' as $$
begin
    if session_user <> 'altamam_fence_gateway' then
        raise exception 'pilot login required' using errcode='42501';
    end if;
    return at_private.fence_attendance_operation(p_org,p_claims,p_issuer,p_employee,
        p_date,p_expected,p_digest,p_operation);
end; $$;
"""
OVERRIDE_DEFINITION = """
create function at_pilot_exec.fence_override(p_org uuid,p_claims jsonb,p_issuer text,
    p_ticket uuid,p_original_session uuid,p_employee uuid,p_date date,p_status uuid,
    p_expected bigint,p_operation text,p_base bigint)
returns jsonb language plpgsql volatile security definer set search_path = '' as $$
declare evidence jsonb; actual_base bigint;
begin
    if session_user <> 'altamam_fence_gateway' then
        raise exception 'pilot login required' using errcode='42501';
    end if;
    if p_base is null or p_expected is null or p_base<0 or p_base>=p_expected then
        raise exception 'invalid base revision' using errcode='22023';
    end if;
    -- Underlying function locks the exact ticket until the outer commit.
    evidence := at_private.fence_confirmed_override(p_org,p_claims,p_issuer,p_ticket,
        p_original_session,p_employee,p_date,p_status,p_expected,p_operation);
    select t.base_revision into actual_base from at_private.attendance_edit_tickets t
        where t.id=p_ticket and t.organization_id=p_org
          and t.actor_user_id=(p_claims->>'sub')::uuid and t.session_id=p_original_session;
    if not found or actual_base is distinct from p_base then
        raise exception 'base revision mismatch' using errcode='42501';
    end if;
    return evidence;
end; $$;
"""


def candidate_statements():
    """Reviewable SQL only. Caller controls the transaction; never applied here."""
    statements = [
        f'create role {LOGIN} login noinherit nosuperuser nocreatedb nocreaterole noreplication nobypassrls',
        f'create role {EXECUTOR} nologin noinherit nosuperuser nocreatedb nocreaterole noreplication nobypassrls',
        f'create schema {SCHEMA}',
        f'revoke all on schema {SCHEMA} from public,anon,authenticated,service_role,supabase_auth_admin',
        f'grant usage on schema {SCHEMA} to {LOGIN},{EXECUTOR}',
        f'grant usage on schema public,auth,at_private to {EXECUTOR}',
    ]
    for table in LOCK_TABLES + AUTH_TABLES:
        # UPDATE is required by SHARE/SHARE ROW EXCLUSIVE and row-lock checks.
        # On RLS-enabled tables, restrictive WITH CHECK(false) denies updates.
        # Auth fixture tables may not enable RLS: this is a trusted NOLOGIN role,
        # not a grant to the externally connected login.
        statements += [
            f'grant select,update on {table} to {EXECUTOR}',
            f'create policy pilot_executor_select on {table} for select to {EXECUTOR} using (true)',
            f'create policy pilot_executor_lock on {table} for update to {EXECUTOR} using (true) with check (false)',
            f'create policy pilot_executor_no_update on {table} as restrictive for update to {EXECUTOR} using (true) with check (false)',
        ]
    statements += [
        f'grant select,insert on {FENCE_TABLE} to {EXECUTOR}',
        f'create policy pilot_executor_select on {FENCE_TABLE} for select to {EXECUTOR} using (true)',
        f'create policy pilot_executor_insert on {FENCE_TABLE} for insert to {EXECUTOR} with check (true)',
    ]
    for function in DEPENDENCIES:
        statements.append(f'grant execute on function {function} to {EXECUTOR}')
    statements += [NORMAL_DEFINITION,OVERRIDE_DEFINITION]
    for function in (NORMAL,OVERRIDE):
        statements += [
            f'alter function {function} owner to {EXECUTOR}',
            f'revoke all on function {function} from public,anon,authenticated,service_role,supabase_auth_admin',
            f'grant execute on function {function} to {LOGIN}',
        ]
    return tuple(statements)


def cleanup_statements():
    """Disposable-cluster cleanup only; do not run against a deployed database."""
    statements=[f'drop schema {SCHEMA} cascade']
    for table in LOCK_TABLES + AUTH_TABLES:
        for policy in ('pilot_executor_select','pilot_executor_lock','pilot_executor_no_update'):
            statements.append(f'drop policy {policy} on {table}')
    for policy in ('pilot_executor_select','pilot_executor_insert'):
        statements.append(f'drop policy {policy} on {FENCE_TABLE}')
    statements += [f'drop owned by {LOGIN},{EXECUTOR}',f'drop role {LOGIN},{EXECUTOR}']
    return tuple(statements)
