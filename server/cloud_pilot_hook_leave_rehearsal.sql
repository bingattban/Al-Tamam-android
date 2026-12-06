-- Replacement staging only: independently verify mdsgceocupnlqawyfael.supabase.co.
-- Direct SQL function rehearsal, NOT real Auth/JWT issuance. Never run on production.
-- Execute as one batch; no COMMIT. Temporary grants are always rolled back.
-- No Auth/account/session writes, schema changes or privileges; output counts only.
begin;
set transaction isolation level serializable;
set local lock_timeout = '5s';
set local statement_timeout = '30s';
lock table public.at_organizations, public.at_shifts, public.at_employees,
    public.at_memberships, public.at_supervisor_scope, public.at_attendance,
    public.at_leave_permission_grants, public.at_leave_permission_members in share row exclusive mode;
do $guard$
declare primary_org uuid; foreign_org uuid; supervisor_employee uuid; allowed_employee uuid;
begin
    if (select count(*) from public.at_organizations) <> 2
       or (select count(*) from public.at_shifts) <> 2
       or (select count(*) from public.at_employees) <> 4
       or (select count(*) from public.at_memberships) <> 3
       or (select count(distinct role) from public.at_memberships) <> 3
       or (select count(*) from public.at_supervisor_scope) <> 1
       or exists (select 1 from public.at_attendance)
       or exists (select 1 from public.at_leave_permission_grants)
       or exists (select 1 from public.at_leave_permission_members)
       or (select count(*) from auth.users) <> 3 then
        raise exception 'unexpected pilot rehearsal inventory';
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
do $probe$ declare m record; method text; claims jsonb; response jsonb; checks integer:=0;
begin
    for m in select role,user_id from public.at_memberships loop
        foreach method in array array['password','token_refresh'] loop
            claims:=jsonb_build_object('role','authenticated','sub',m.user_id,'probe','synthetic');
            response:=at_access.block_supervisor_leave_token(jsonb_build_object(
                'user_id',m.user_id,'claims',claims,'authentication_method',method));
            if false then
                if (response->'error'->>'http_code') is distinct from '403' or response ? 'claims' then
                    raise exception 'baseline: supervisor incorrectly allowed';
                end if;
            elsif response is distinct from jsonb_build_object('claims',claims) then
                raise exception 'baseline: eligible claims rejected or changed';
            end if;
            checks:=checks+1;
        end loop;
    end loop;
    if checks<>6 then raise exception 'baseline: incomplete checks'; end if;
end $probe$;
savepoint draft_leave;
insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date)
 values('b6b6027f-2dcf-4d22-a148-3580042c2594','ab000000-0000-4000-8000-000000000001','leave','individual',
 (statement_timestamp() at time zone 'Asia/Aden')::date+0,(statement_timestamp() at time zone 'Asia/Aden')::date+0);
insert into public.at_leave_permission_members values('b6b6027f-2dcf-4d22-a148-3580042c2594','ab000000-0000-4000-8000-000000000001','c819ef6c-3d26-4ceb-9a40-5d1c3cb1611f');
do $probe$ declare m record; method text; claims jsonb; response jsonb; checks integer:=0;
begin
    for m in select role,user_id from public.at_memberships loop
        foreach method in array array['password','token_refresh'] loop
            claims:=jsonb_build_object('role','authenticated','sub',m.user_id,'probe','synthetic');
            response:=at_access.block_supervisor_leave_token(jsonb_build_object(
                'user_id',m.user_id,'claims',claims,'authentication_method',method));
            if false then
                if (response->'error'->>'http_code') is distinct from '403' or response ? 'claims' then
                    raise exception 'draft_leave: supervisor incorrectly allowed';
                end if;
            elsif response is distinct from jsonb_build_object('claims',claims) then
                raise exception 'draft_leave: eligible claims rejected or changed';
            end if;
            checks:=checks+1;
        end loop;
    end loop;
    if checks<>6 then raise exception 'draft_leave: incomplete checks'; end if;
end $probe$;
rollback to savepoint draft_leave;
release savepoint draft_leave;
savepoint permission;
insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date)
 values('b6b6027f-2dcf-4d22-a148-3580042c2594','ab000000-0000-4000-8000-000000000001','permission','individual',
 (statement_timestamp() at time zone 'Asia/Aden')::date+0,(statement_timestamp() at time zone 'Asia/Aden')::date+0);
insert into public.at_leave_permission_members values('b6b6027f-2dcf-4d22-a148-3580042c2594','ab000000-0000-4000-8000-000000000001','c819ef6c-3d26-4ceb-9a40-5d1c3cb1611f');
update public.at_leave_permission_grants set is_frozen=true where organization_id='b6b6027f-2dcf-4d22-a148-3580042c2594' and id='ab000000-0000-4000-8000-000000000001';
do $probe$ declare m record; method text; claims jsonb; response jsonb; checks integer:=0;
begin
    for m in select role,user_id from public.at_memberships loop
        foreach method in array array['password','token_refresh'] loop
            claims:=jsonb_build_object('role','authenticated','sub',m.user_id,'probe','synthetic');
            response:=at_access.block_supervisor_leave_token(jsonb_build_object(
                'user_id',m.user_id,'claims',claims,'authentication_method',method));
            if false then
                if (response->'error'->>'http_code') is distinct from '403' or response ? 'claims' then
                    raise exception 'permission: supervisor incorrectly allowed';
                end if;
            elsif response is distinct from jsonb_build_object('claims',claims) then
                raise exception 'permission: eligible claims rejected or changed';
            end if;
            checks:=checks+1;
        end loop;
    end loop;
    if checks<>6 then raise exception 'permission: incomplete checks'; end if;
end $probe$;
rollback to savepoint permission;
release savepoint permission;
savepoint future_leave;
insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date)
 values('b6b6027f-2dcf-4d22-a148-3580042c2594','ab000000-0000-4000-8000-000000000001','leave','individual',
 (statement_timestamp() at time zone 'Asia/Aden')::date+1,(statement_timestamp() at time zone 'Asia/Aden')::date+1);
insert into public.at_leave_permission_members values('b6b6027f-2dcf-4d22-a148-3580042c2594','ab000000-0000-4000-8000-000000000001','c819ef6c-3d26-4ceb-9a40-5d1c3cb1611f');
update public.at_leave_permission_grants set is_frozen=true where organization_id='b6b6027f-2dcf-4d22-a148-3580042c2594' and id='ab000000-0000-4000-8000-000000000001';
do $probe$ declare m record; method text; claims jsonb; response jsonb; checks integer:=0;
begin
    for m in select role,user_id from public.at_memberships loop
        foreach method in array array['password','token_refresh'] loop
            claims:=jsonb_build_object('role','authenticated','sub',m.user_id,'probe','synthetic');
            response:=at_access.block_supervisor_leave_token(jsonb_build_object(
                'user_id',m.user_id,'claims',claims,'authentication_method',method));
            if false then
                if (response->'error'->>'http_code') is distinct from '403' or response ? 'claims' then
                    raise exception 'future_leave: supervisor incorrectly allowed';
                end if;
            elsif response is distinct from jsonb_build_object('claims',claims) then
                raise exception 'future_leave: eligible claims rejected or changed';
            end if;
            checks:=checks+1;
        end loop;
    end loop;
    if checks<>6 then raise exception 'future_leave: incomplete checks'; end if;
end $probe$;
rollback to savepoint future_leave;
release savepoint future_leave;
savepoint approved_leave;
insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date)
 values('b6b6027f-2dcf-4d22-a148-3580042c2594','ab000000-0000-4000-8000-000000000001','leave','individual',
 (statement_timestamp() at time zone 'Asia/Aden')::date+0,(statement_timestamp() at time zone 'Asia/Aden')::date+0);
insert into public.at_leave_permission_members values('b6b6027f-2dcf-4d22-a148-3580042c2594','ab000000-0000-4000-8000-000000000001','c819ef6c-3d26-4ceb-9a40-5d1c3cb1611f');
update public.at_leave_permission_grants set is_frozen=true where organization_id='b6b6027f-2dcf-4d22-a148-3580042c2594' and id='ab000000-0000-4000-8000-000000000001';
do $probe$ declare m record; method text; claims jsonb; response jsonb; checks integer:=0;
begin
    for m in select role,user_id from public.at_memberships loop
        foreach method in array array['password','token_refresh'] loop
            claims:=jsonb_build_object('role','authenticated','sub',m.user_id,'probe','synthetic');
            response:=at_access.block_supervisor_leave_token(jsonb_build_object(
                'user_id',m.user_id,'claims',claims,'authentication_method',method));
            if m.role='supervisor' then
                if (response->'error'->>'http_code') is distinct from '403' or response ? 'claims' then
                    raise exception 'approved_leave: supervisor incorrectly allowed';
                end if;
            elsif response is distinct from jsonb_build_object('claims',claims) then
                raise exception 'approved_leave: eligible claims rejected or changed';
            end if;
            checks:=checks+1;
        end loop;
    end loop;
    if checks<>6 then raise exception 'approved_leave: incomplete checks'; end if;
end $probe$;
rollback to savepoint approved_leave;
release savepoint approved_leave;
do $clean$ begin
    if exists(select 1 from public.at_leave_permission_grants) or exists(select 1 from public.at_leave_permission_members)
    then raise exception 'temporary rehearsal data remains'; end if;
end $clean$;
select 'PILOT_HOOK_LEAVE_REHEARSAL_PASS' as status, 30 as checks;
rollback;
