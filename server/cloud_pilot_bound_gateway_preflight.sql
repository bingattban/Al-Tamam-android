-- Staging-only, read-only post-binding gateway preflight.
-- Independently verify mdsgceocupnlqawyfael.supabase.co. Not deployment authorization.
-- No credentials, actual account IDs, session IDs, role creation or persistent changes.
begin transaction isolation level repeatable read read only;
set local statement_timeout='30s';
do $guard$
declare primary_org uuid; foreign_org uuid; supervisor_employee uuid; allowed_employee uuid;
begin
    if session_user<>current_user
       or exists(select 1 from pg_catalog.pg_roles where rolname in ('altamam_fence_gateway','altamam_fence_executor'))
       or pg_catalog.to_regnamespace('at_pilot_exec') is not null
       or (select count(*) from public.at_organizations) <> 2
       or (select count(*) from public.at_shifts) <> 2
       or (select count(*) from public.at_employees) <> 4
       or (select count(*) from public.at_memberships) <> 3
       or (select count(distinct role) from public.at_memberships) <> 3
       or (select count(*) from public.at_supervisor_scope) <> 1
       or exists (select 1 from public.at_attendance)
       or exists (select 1 from public.at_leave_permission_grants)
       or exists (select 1 from public.at_leave_permission_members)
       or (select count(*) from auth.users) <> 3 then
        raise exception 'unexpected bound pilot inventory';
    end if;
    select id into strict primary_org from public.at_organizations
        where name='ALTAMAM-PILOT-PRIMARY' and active;
    select id into strict foreign_org from public.at_organizations
        where name='ALTAMAM-PILOT-FOREIGN' and active;
    if (select count(*) from public.at_shifts where organization_id=primary_org and name='PILOT-SHIFT') <> 1
       or (select count(*) from public.at_shifts where organization_id=foreign_org and name='PILOT-SHIFT') <> 1
       or (select count(*) from public.at_employees where organization_id=primary_org and active
           and employee_code in ('PILOT-SUP','PILOT-ALLOW','PILOT-DENY') and rank='TEST'
           and removed_date is null) <> 3
       or (select count(*) from public.at_employees where organization_id=foreign_org and active
           and employee_code='PILOT-FOREIGN' and rank='TEST' and removed_date is null) <> 1 then
        raise exception 'synthetic fixture identity mismatch';
    end if;
    select id into strict supervisor_employee from public.at_employees
        where organization_id=primary_org and employee_code='PILOT-SUP';
    select id into strict allowed_employee from public.at_employees
        where organization_id=primary_org and employee_code='PILOT-ALLOW';
    -- Exact replacement staging UUIDs independently read after the approved seed.
    if primary_org <> 'b6b6027f-2dcf-4d22-a148-3580042c2594'::uuid
       or foreign_org <> 'e429d37c-7fa6-4eef-9ef7-4ce7c62b01e8'::uuid
       or supervisor_employee <> 'c819ef6c-3d26-4ceb-9a40-5d1c3cb1611f'::uuid
       or allowed_employee <> '1d716dd8-65d1-4f1d-a1a3-c0d2e5fc1d19'::uuid
       or not exists(select 1 from public.at_employees where organization_id=primary_org
           and employee_code='PILOT-DENY' and id='3f8203fc-d892-4898-88a9-d4cb829323fc'::uuid)
       or not exists(select 1 from public.at_employees where organization_id=foreign_org
           and employee_code='PILOT-FOREIGN' and id='c95134c9-07b1-4f9b-a263-554b7f95c763'::uuid) then
        raise exception 'replacement staging binding identity mismatch' using errcode='42501';
    end if;
    if (select count(*) from public.at_memberships m join auth.users u on u.id=m.user_id
        where m.organization_id=primary_org and m.active
          and u.email_confirmed_at is not null and u.deleted_at is null and u.is_anonymous is false
          and (u.banned_until is null or u.banned_until<=statement_timestamp())
          and ((m.role in ('super_admin','admin') and m.linked_employee_id is null)
            or (m.role='supervisor' and m.linked_employee_id=supervisor_employee))) <> 3
       or not exists (select 1 from public.at_supervisor_scope s join public.at_memberships m
          on m.organization_id=s.organization_id and m.user_id=s.user_id
          where m.role='supervisor' and s.organization_id=primary_org and s.employee_id=allowed_employee)
       or not has_function_privilege('supabase_auth_admin','at_access.block_supervisor_leave_token(jsonb)','EXECUTE')
       or not has_schema_privilege('supabase_auth_admin','at_access','USAGE')
       or has_function_privilege('authenticated','at_access.block_supervisor_leave_token(jsonb)','EXECUTE')
       or has_function_privilege('anon','at_access.block_supervisor_leave_token(jsonb)','EXECUTE')
       or has_function_privilege('service_role','at_access.block_supervisor_leave_token(jsonb)','EXECUTE') then
        raise exception 'pilot membership or hook ACL mismatch';
    end if;
end $guard$;
do $catalog$
begin
    if (select count(*) from pg_catalog.pg_policies
        where (schemaname='public' and left(tablename,3)='at_') or schemaname='at_private')<>34
       or exists(select 1 from pg_catalog.pg_class c join pg_catalog.pg_namespace n on n.oid=c.relnamespace
           where c.relkind in ('r','p') and (n.nspname='at_private' or (n.nspname='public' and left(c.relname,3)='at_'))
             and not c.relrowsecurity) then
        raise exception 'unexpected RLS baseline';
    end if;
end $catalog$;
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
select 'BOUND_GATEWAY_PREFLIGHT_PASS_ONLY' as status,
 (select count(*) from public.at_memberships) as memberships,
 (select count(*) from public.at_supervisor_scope) as scopes,
 (select count(*) from pg_catalog.pg_policies
        where (schemaname='public' and left(tablename,3)='at_') or schemaname='at_private') as policies;
rollback;
