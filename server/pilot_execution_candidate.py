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


# Exact original lock helper, as reviewed in schema_access_gate.sql. Managed
# Supabase Auth tables belong to supabase_auth_admin; the trusted owner can
# lock them but cannot delegate UPDATE or schema USAGE. No auth-table grants
# or Auth policies are installed by the managed candidate.
SESSION_LOCK = 'at_private.require_session_binding(uuid,uuid)'
MANAGED_AUTH_PREFLIGHT = """
do $guard$
begin
    if not exists (
        select 1 from pg_catalog.pg_proc p
        join pg_catalog.pg_language l on l.oid=p.prolang
        join pg_catalog.pg_roles r on r.oid=p.proowner
        where p.oid='at_private.require_session_binding(uuid,uuid)'::regprocedure
          and r.rolname=current_user and (r.rolsuper or r.rolbypassrls)
          and l.lanname='plpgsql' and p.prokind='f' and p.prorettype='void'::regtype
          and p.provolatile='v' and not p.prosecdef
          and p.proconfig=array['search_path=""']::text[]
          and p.prosrc=$reviewed$
begin
    if p_actor is null or p_session is null then
        raise exception 'session not authorized' using errcode='42501';
    end if;
    -- NOWAIT makes concurrent Auth changes fail closed instead of waiting on stale eligibility.
    perform 1 from auth.sessions s
      where s.id=p_session and s.user_id=p_actor
        and (s.not_after is null or s.not_after>pg_catalog.clock_timestamp())
      for share of s nowait;
    if not found then raise exception 'session not authorized' using errcode='42501'; end if;
    perform 1 from auth.users u
      where u.id=p_actor and u.deleted_at is null
        and (u.banned_until is null or u.banned_until<=pg_catalog.clock_timestamp())
        and u.is_anonymous is false
      for share of u nowait;
    if not found then raise exception 'session not authorized' using errcode='42501'; end if;
end;
$reviewed$
          and not exists (
              select 1 from pg_catalog.aclexplode(coalesce(p.proacl,pg_catalog.acldefault('f',p.proowner))) a
              where a.grantee<>p.proowner
          )
    ) or not pg_catalog.has_schema_privilege(current_user,'auth','USAGE')
      or not pg_catalog.has_table_privilege(current_user,'auth.users','SELECT')
      or not pg_catalog.has_table_privilege(current_user,'auth.users','UPDATE')
      or not pg_catalog.has_table_privilege(current_user,'auth.sessions','SELECT')
      or not pg_catalog.has_table_privilege(current_user,'auth.sessions','UPDATE') then
        raise exception 'managed Auth lock helper preflight rejected' using errcode='42501';
    end if;
end $guard$;
"""
MANAGED_AUTH_POSTFLIGHT = """
do $guard$
declare principal text; target text; wrapper regprocedure;
begin
    foreach principal in array array['altamam_fence_gateway','altamam_fence_executor'] loop
        if pg_catalog.has_schema_privilege(principal,'auth','USAGE,CREATE') then
            raise exception 'pilot principal has Auth schema privilege' using errcode='42501';
        end if;
        foreach target in array array['auth.users','auth.sessions'] loop
            if pg_catalog.has_table_privilege(principal,target,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
               or pg_catalog.has_any_column_privilege(principal,target,'SELECT,INSERT,UPDATE,REFERENCES') then
                raise exception 'pilot principal has Auth table privilege' using errcode='42501';
            end if;
        end loop;
    end loop;
    if not pg_catalog.has_function_privilege('altamam_fence_executor',
            'at_private.require_session_binding(uuid,uuid)','EXECUTE')
       or pg_catalog.has_function_privilege('altamam_fence_gateway',
            'at_private.require_session_binding(uuid,uuid)','EXECUTE')
       or pg_catalog.pg_has_role('altamam_fence_gateway','altamam_fence_executor','MEMBER')
       or exists (
           select 1 from pg_catalog.pg_proc p,
               lateral pg_catalog.aclexplode(coalesce(p.proacl,pg_catalog.acldefault('f',p.proowner))) a
           where p.oid='at_private.require_session_binding(uuid,uuid)'::regprocedure
             and (a.grantee not in (p.proowner, 'altamam_fence_executor'::regrole::oid)
                  or (a.grantee='altamam_fence_executor'::regrole::oid and a.is_grantable))
       ) then
        raise exception 'pilot session lock privilege boundary rejected' using errcode='42501';
    end if;
    -- Default ACLs may introduce named roles beyond the explicit revokes.
    -- Fail closed instead of adopting an unexpectedly broad hosted baseline.
    if not exists (
        select 1 from pg_catalog.pg_namespace n
        where n.nspname='at_pilot_exec'
          and n.nspowner=current_user::regrole::oid
          and not exists (
              select 1 from pg_catalog.aclexplode(coalesce(n.nspacl,pg_catalog.acldefault('n',n.nspowner))) a
              where a.grantee<>n.nspowner
                and (a.grantee not in ('altamam_fence_gateway'::regrole::oid,
                                      'altamam_fence_executor'::regrole::oid)
                     or a.privilege_type<>'USAGE' or a.is_grantable)
          )
    ) then
        raise exception 'pilot schema ACL boundary rejected' using errcode='42501';
    end if;
    foreach principal in array array['altamam_fence_gateway','altamam_fence_executor'] loop
        if not pg_catalog.has_schema_privilege(principal,'at_pilot_exec','USAGE')
           or pg_catalog.has_schema_privilege(principal,'at_pilot_exec','CREATE')
           or pg_catalog.has_schema_privilege(principal,'at_pilot_exec','USAGE WITH GRANT OPTION') then
            raise exception 'pilot schema effective privilege rejected' using errcode='42501';
        end if;
    end loop;
    foreach wrapper in array array[
        'at_pilot_exec.fence_normal(uuid,jsonb,text,uuid,date,bigint,text,text)'::regprocedure,
        'at_pilot_exec.fence_override(uuid,jsonb,text,uuid,uuid,uuid,date,uuid,bigint,text,bigint)'::regprocedure
    ] loop
        if not exists (
            select 1 from pg_catalog.pg_proc p
            where p.oid=wrapper and p.proowner='altamam_fence_executor'::regrole::oid
              and p.prosecdef and p.prokind='f' and p.provolatile='v'
              and p.proconfig=array['search_path=""']::text[]
              and not exists (
                  select 1 from pg_catalog.aclexplode(coalesce(p.proacl,pg_catalog.acldefault('f',p.proowner))) a
                  where a.grantee<>p.proowner
                    and (a.grantee<>'altamam_fence_gateway'::regrole::oid
                         or a.privilege_type<>'EXECUTE' or a.is_grantable)
              )
        ) or not pg_catalog.has_function_privilege('altamam_fence_gateway',wrapper::oid,'EXECUTE')
          or pg_catalog.has_function_privilege('altamam_fence_gateway',wrapper::oid,'EXECUTE WITH GRANT OPTION') then
            raise exception 'pilot wrapper ACL boundary rejected' using errcode='42501';
        end if;
    end loop;
end $guard$;
"""


# A hosted administrator is not a superuser. Create the wrappers as their
# eventual owner rather than relying on superuser-only ownership transfer.
# The temporary CREATE and SET privileges must never survive the transaction.
MANAGED_CREATOR_PREFLIGHT = """
do $guard$
begin
    if session_user<>current_user then
        raise exception 'direct managed creator session required' using errcode='42501';
    end if;
    if not (select rolsuper from pg_catalog.pg_roles where rolname=current_user)
       and (current_setting('server_version_num')::int<160000
            or coalesce(current_setting('createrole_self_grant',true),'unsupported')<>''
            or not (select rolcreaterole from pg_catalog.pg_roles where rolname=current_user)) then
        raise exception 'managed creator role settings rejected' using errcode='42501';
    end if;
end $guard$;
"""
MANAGED_CREATOR_ENABLE = """
do $guard$
begin
    if not (select rolsuper from pg_catalog.pg_roles where rolname=current_user) then
        execute format('grant altamam_fence_executor to %I with set true, inherit false granted by current_user',current_user);
    end if;
end $guard$;
"""
MANAGED_CREATOR_DISABLE = """
do $guard$
begin
    if not (select rolsuper from pg_catalog.pg_roles where rolname=current_user) then
        execute format('revoke altamam_fence_executor from %I granted by current_user',current_user);
        if pg_catalog.pg_has_role(current_user,'altamam_fence_executor','SET')
           or pg_catalog.pg_has_role(current_user,'altamam_fence_executor','USAGE')
           or pg_catalog.pg_has_role(current_user,'altamam_fence_gateway','SET')
           or pg_catalog.pg_has_role(current_user,'altamam_fence_gateway','USAGE') then
            raise exception 'managed creator retains runtime privileges' using errcode='42501';
        end if;
    end if;
end $guard$;
"""


def candidate_statements(*, managed_auth=False):
    """Reviewable SQL only. Caller controls the transaction; never applied here.

    Managed Auth is opt-in for a reviewed hosted deployment candidate; preserve
    the original disposable fixture mode for compatibility. No live installer.
    """
    statements = [
        f'create role {LOGIN} login noinherit nosuperuser nocreatedb nocreaterole noreplication nobypassrls',
        f'create role {EXECUTOR} nologin noinherit nosuperuser nocreatedb nocreaterole noreplication nobypassrls',
        f'create schema {SCHEMA}',
        f'revoke all on schema {SCHEMA} from public,anon,authenticated,service_role,supabase_auth_admin',
        f'grant usage on schema {SCHEMA} to {LOGIN},{EXECUTOR}',
        f'grant usage on schema public,at_private to {EXECUTOR}' if managed_auth
        else f'grant usage on schema public,auth,at_private to {EXECUTOR}',
    ]
    if managed_auth:
        statements[:0] = [MANAGED_AUTH_PREFLIGHT, MANAGED_CREATOR_PREFLIGHT]
    for table in LOCK_TABLES + (() if managed_auth else AUTH_TABLES):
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
    if managed_auth:
        # Preserve the exact session/account checks and row locks; only this
        # private helper runs as its reviewed owner. Do not elevate the whole
        # gateway or allow any client/API role to invoke it.
        statements.append(f'alter function {SESSION_LOCK} security definer')
    for function in DEPENDENCIES:
        statements.append(f'grant execute on function {function} to {EXECUTOR}')
    if managed_auth:
        statements += [
            MANAGED_CREATOR_ENABLE,
            f'grant create on schema {SCHEMA} to {EXECUTOR}',
            f'set local role {EXECUTOR}',
        ]
    statements += [NORMAL_DEFINITION,OVERRIDE_DEFINITION]
    for function in (NORMAL,OVERRIDE):
        if not managed_auth:
            statements.append(f'alter function {function} owner to {EXECUTOR}')
        statements += [
            f'revoke all on function {function} from public,anon,authenticated,service_role,supabase_auth_admin',
            f'grant execute on function {function} to {LOGIN}',
        ]
    if managed_auth:
        statements += [
            'reset role',
            f'revoke create on schema {SCHEMA} from {EXECUTOR}',
            MANAGED_CREATOR_DISABLE,
            MANAGED_AUTH_POSTFLIGHT,
        ]
    return tuple(statements)


def cleanup_statements(*, managed_auth=False):
    """Disposable-cluster cleanup only; do not run against a deployed database."""
    statements=[f'drop schema {SCHEMA} cascade']
    if managed_auth:
        statements.append(f'alter function {SESSION_LOCK} security invoker')
    for table in LOCK_TABLES + (() if managed_auth else AUTH_TABLES):
        for policy in ('pilot_executor_select','pilot_executor_lock','pilot_executor_no_update'):
            statements.append(f'drop policy {policy} on {table}')
    for policy in ('pilot_executor_select','pilot_executor_insert'):
        statements.append(f'drop policy {policy} on {FENCE_TABLE}')
    statements += [f'drop owned by {LOGIN},{EXECUTOR}',f'drop role {LOGIN},{EXECUTOR}']
    return tuple(statements)
