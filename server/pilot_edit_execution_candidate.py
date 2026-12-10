"""Disposable extension of the existing fence executor for ordinary edit acceptance.

This is NOT an installation plan. It requires the disposable test superuser,
the already installed managed fence candidate and an explicit test transaction.
Only the existing private SQL routines implement the operation. The connected
login gets no table rights or executor membership; no Auth grants are changed.
The hosted fence-only catalog/approval remains unchanged and will reject drift.
"""
from pilot_execution_candidate import LOGIN, EXECUTOR, SCHEMA, MANAGED_AUTH_POSTFLIGHT

BEGIN = SCHEMA + '.edit_begin(uuid,jsonb,text,uuid,date)'
SUBMIT = SCHEMA + '.edit_submit(uuid,jsonb,text,uuid,date,uuid,uuid,bigint,text,text)'
RECEIPT = SCHEMA + '.receipt_lookup(uuid,jsonb,text,uuid,date,bigint,text,text)'
INSERT_TABLES = (
    'public.at_attendance', 'public.at_audit_logs', 'at_private.attendance_receipts',
    'at_private.attendance_edit_roles', 'at_private.attendance_edit_tickets',
)
UPDATE_TABLES = ('public.at_attendance', 'at_private.attendance_edit_tickets')
DEPENDENCIES = (
    'at_private.require_edit_scope(uuid,uuid,uuid,uuid,date)',
    'at_private.require_fresh_edit_ticket(timestamp with time zone,date)',
    'at_private.conflict_override_allowed(text,text)',
    'at_private.apply_attendance_sync(uuid,uuid,uuid,date,uuid,bigint,text)',
    'at_private.begin_attendance_edit(uuid,jsonb,text,uuid,date)',
    'at_private.submit_attendance_edit(uuid,jsonb,text,uuid,uuid,bigint)',
)
BEGIN_DEFINITION = """
create function at_pilot_exec.edit_begin(p_org uuid,p_claims jsonb,p_issuer text,p_employee uuid,p_day date)
returns jsonb language plpgsql volatile security definer set search_path='' as $$
begin
    if session_user<>'altamam_fence_gateway' then
        raise exception 'pilot login required' using errcode='42501';
    end if;
    return at_private.begin_attendance_edit(p_org,p_claims,p_issuer,p_employee,p_day);
end; $$;
"""
SUBMIT_DEFINITION = """
create function at_pilot_exec.edit_submit(p_org uuid,p_claims jsonb,p_issuer text,p_employee uuid,p_day date,
    p_ticket uuid,p_status uuid,p_expected bigint,p_digest text,p_operation text)
returns jsonb language plpgsql volatile security definer set search_path='' as $$
declare actor uuid; sid uuid; base bigint; result jsonb; receipt jsonb;
begin
    if session_user<>'altamam_fence_gateway' then
        raise exception 'pilot login required' using errcode='42501';
    end if;
    actor:=at_private.require_verified_context(p_org,p_claims,p_issuer);
    sid:=(p_claims->>'session_id')::uuid;
    if p_expected is null or p_expected<0 or p_expected=9223372036854775807
       or p_digest is distinct from at_private.framed_digest(array['attendance-status-v1',p_status::text])
       or p_operation is distinct from at_private.framed_digest(array['attendance-sync-v1',p_org::text,
          p_employee::text,pg_catalog.to_char(p_day,'YYYY-MM-DD'),p_expected::text,p_digest]) then
        raise exception 'edit fingerprint mismatch' using errcode='22023';
    end if;
    select t.base_revision into base from at_private.attendance_edit_tickets t
       where t.id=p_ticket and t.organization_id=p_org and t.actor_user_id=actor
         and t.session_id=sid and t.employee_id=p_employee and t.official_date=p_day;
    if not found or base is distinct from p_expected then
        raise exception 'edit ticket mismatch' using errcode='42501';
    end if;
    -- Underlying operation locks and validates the exact ticket, session, role,
    -- scope, day and conflict policy. No confirmation or direct write here.
    result:=at_private.submit_attendance_edit(p_org,p_claims,p_issuer,p_ticket,p_status);
    select t.base_revision into base from at_private.attendance_edit_tickets t
       where t.id=p_ticket and t.organization_id=p_org and t.actor_user_id=actor
         and t.session_id=sid and t.employee_id=p_employee and t.official_date=p_day;
    if not found or base is distinct from p_expected then
        raise exception 'edit ticket mismatch' using errcode='42501';
    end if;
    if result->>'result'='committed' then
        receipt:=at_private.lookup_attendance_receipt(p_org,p_claims,p_issuer,p_employee,p_day,
            p_expected,p_digest,p_operation);
        if receipt is null then
            raise exception 'edit receipt missing' using errcode='42501';
        end if;
    elsif result->>'result' is distinct from 'conflict' then
        raise exception 'edit result mismatch' using errcode='42501';
    end if;
    return pg_catalog.jsonb_build_object('edit',result,'receipt',receipt);
end; $$;
"""
# The base executor already has the receipt routine and lock permissions.
# No new table, Auth or private routine grants are required for this wrapper.
RECEIPT_DEFINITION = """
create function at_pilot_exec.receipt_lookup(p_org uuid,p_claims jsonb,p_issuer text,
    p_employee uuid,p_day date,p_expected bigint,p_digest text,p_operation text)
returns jsonb language plpgsql volatile security definer set search_path='' as $$
begin
    if session_user<>'altamam_fence_gateway' then
        raise exception 'pilot login required' using errcode='42501';
    end if;
    return at_private.lookup_attendance_receipt(p_org,p_claims,p_issuer,p_employee,
        p_day,p_expected,p_digest,p_operation);
end; $$;
"""
FIXTURE_GUARD = """
do $fixture$
begin
    if current_user<>'altamam_test' or session_user<>current_user
       or not exists(select 1 from pg_catalog.pg_roles where rolname=current_user and rolsuper)
       or current_database()<>'postgres' then
        raise exception 'disposable edit fixture only' using errcode='42501';
    end if;
end $fixture$;
"""
POSTFLIGHT = """
do $edit_boundary$
declare target text; routine regprocedure;
begin
    if pg_catalog.pg_has_role('altamam_fence_gateway','altamam_fence_executor','MEMBER')
       or pg_catalog.has_schema_privilege('altamam_fence_gateway','at_private','USAGE')
       or pg_catalog.has_schema_privilege('altamam_fence_gateway','at_pilot_exec','CREATE')
       or exists(select 1 from pg_catalog.pg_roles where rolname='altamam_fence_executor'
          and (rolcanlogin or rolsuper or rolbypassrls or rolcreaterole)) then
        raise exception 'edit principal boundary rejected' using errcode='42501';
    end if;
    foreach target in array array['public.at_attendance','public.at_audit_logs',
        'at_private.attendance_receipts','at_private.attendance_edit_roles','at_private.attendance_edit_tickets'] loop
        if pg_catalog.has_table_privilege('altamam_fence_gateway',target,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
           or pg_catalog.has_any_column_privilege('altamam_fence_gateway',target,'SELECT,INSERT,UPDATE,REFERENCES')
           or pg_catalog.has_table_privilege('altamam_fence_executor',target,'DELETE,TRUNCATE') then
            raise exception 'edit table boundary rejected' using errcode='42501';
        end if;
    end loop;
    foreach routine in array array[
        'at_pilot_exec.edit_begin(uuid,jsonb,text,uuid,date)'::regprocedure,
        'at_pilot_exec.edit_submit(uuid,jsonb,text,uuid,date,uuid,uuid,bigint,text,text)'::regprocedure,
        'at_pilot_exec.receipt_lookup(uuid,jsonb,text,uuid,date,bigint,text,text)'::regprocedure
    ] loop
        if not exists(select 1 from pg_catalog.pg_proc p where p.oid=routine
            and p.proowner='altamam_fence_executor'::regrole::oid
            and p.prosecdef and p.provolatile='v' and p.proconfig=array['search_path=""']::text[]
            and not exists(select 1 from pg_catalog.aclexplode(coalesce(p.proacl,pg_catalog.acldefault('f',p.proowner))) a
                where a.grantee<>p.proowner and (a.grantee<>'altamam_fence_gateway'::regrole::oid
                    or a.privilege_type<>'EXECUTE' or a.is_grantable)))
           or not pg_catalog.has_function_privilege('altamam_fence_gateway',routine::oid,'EXECUTE')
           or pg_catalog.has_function_privilege('altamam_fence_gateway',routine::oid,'EXECUTE WITH GRANT OPTION') then
            raise exception 'edit wrapper boundary rejected' using errcode='42501';
        end if;
    end loop;
end $edit_boundary$;
"""


def extension_statements():
    statements = [FIXTURE_GUARD, MANAGED_AUTH_POSTFLIGHT]
    for table in INSERT_TABLES:
        statements += [f'grant insert on {table} to {EXECUTOR}',
                       f'create policy pilot_edit_insert on {table} for insert to {EXECUTOR} with check (true)']
    for table in UPDATE_TABLES:
        # Only these two tables need actual updates. The lock-only restriction
        # on every other protected relation remains unchanged.
        statements += [f'drop policy pilot_executor_no_update on {table}',
                       f'create policy pilot_edit_update on {table} for update to {EXECUTOR} using (true) with check (true)']
    for function in DEPENDENCIES:
        statements.append(f'grant execute on function {function} to {EXECUTOR}')
    statements += [BEGIN_DEFINITION, SUBMIT_DEFINITION, RECEIPT_DEFINITION]
    for function in (BEGIN,SUBMIT,RECEIPT):
        statements += [f'alter function {function} owner to {EXECUTOR}',
                       f'revoke all on function {function} from public,anon,authenticated,service_role,supabase_auth_admin',
                       f'grant execute on function {function} to {LOGIN}']
    statements += [MANAGED_AUTH_POSTFLIGHT, POSTFLIGHT]
    return tuple(statements)


def extension_cleanup():
    statements = [FIXTURE_GUARD]
    for function in (BEGIN,SUBMIT,RECEIPT):
        statements.append(f'drop function {function}')
    for table in UPDATE_TABLES:
        statements += [f'drop policy pilot_edit_update on {table}',
                       f'create policy pilot_executor_no_update on {table} as restrictive for update to {EXECUTOR} using (true) with check (false)']
    for table in INSERT_TABLES:
        statements += [f'drop policy pilot_edit_insert on {table}', f'revoke insert on {table} from {EXECUTOR}']
    for function in DEPENDENCIES:
        statements.append(f'revoke execute on function {function} from {EXECUTOR}')
    statements.append(MANAGED_AUTH_POSTFLIGHT)
    return tuple(statements)
