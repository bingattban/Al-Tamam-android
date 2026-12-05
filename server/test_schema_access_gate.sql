-- Run only in a disposable database after schema.sql; fixtures always roll back.
begin;
insert into auth.users(id) values
 ('aa000000-0000-4000-8000-000000000001'),
 ('aa000000-0000-4000-8000-000000000002'),
 ('aa000000-0000-4000-8000-000000000003'),
 ('aa000000-0000-4000-8000-000000000004');
insert into public.at_organizations(id,name) values
 ('bb000000-0000-4000-8000-000000000001','test A'),
 ('bb000000-0000-4000-8000-000000000002','test B');
insert into public.at_shifts(organization_id,id,name)
 select id,'cc000000-0000-4000-8000-000000000001','test shift' from public.at_organizations where id in ('bb000000-0000-4000-8000-000000000001','bb000000-0000-4000-8000-000000000002');
insert into public.at_employees(organization_id,id,employee_code,full_name,rank,shift_id,joined_date) values
 ('bb000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001','001','test one','test','cc000000-0000-4000-8000-000000000001','2026-01-01'),
 ('bb000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000002','002','test two','test','cc000000-0000-4000-8000-000000000001','2026-01-01'),
 ('bb000000-0000-4000-8000-000000000002','dd000000-0000-4000-8000-000000000001','001','test other','test','cc000000-0000-4000-8000-000000000001','2026-01-01');
insert into public.at_memberships(organization_id,user_id,role,linked_employee_id,active) values
 ('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001','super_admin',null,true),
 ('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000002','supervisor','dd000000-0000-4000-8000-000000000001',true),
 ('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000003','admin',null,false);
insert into public.at_supervisor_scope values ('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000002','dd000000-0000-4000-8000-000000000001');
insert into public.at_statuses(organization_id,id,code_key,name,symbol,color_hex)
 select id,'ee000000-0000-4000-8000-000000000001','present','test present','P','#0000FF' from public.at_organizations where id in ('bb000000-0000-4000-8000-000000000001','bb000000-0000-4000-8000-000000000002');
insert into public.at_attendance(organization_id,employee_id,official_date,status_id,revision)
 select organization_id,id,'2026-01-01','ee000000-0000-4000-8000-000000000001',1 from public.at_employees where organization_id in ('bb000000-0000-4000-8000-000000000001','bb000000-0000-4000-8000-000000000002');
-- Check effective grants after the full schema, including default ACLs, column
-- grants, grant options and role inheritance. Limit checks to application objects.
do $$ declare t record; r text; p record; o record; expected_read boolean; expected_execute boolean; begin
  for t in select c.oid,c.relowner,c.relrowsecurity,n.nspname,c.relname
      from pg_catalog.pg_class c join pg_catalog.pg_namespace n on n.oid=c.relnamespace
      where c.relkind in ('r','p') and (n.nspname='at_private' or
        (n.nspname='public' and left(c.relname,3)='at_')) loop
    if not t.relrowsecurity then raise exception 'RLS missing: %.%',t.nspname,t.relname; end if;
    foreach r in array array['anon','authenticated','service_role','supabase_auth_admin'] loop
      if pg_has_role(r,t.relowner,'MEMBER') then raise exception 'table owner membership: % %',r,t.relname; end if;
      if has_table_privilege(r,t.oid,'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER')
        or has_any_column_privilege(r,t.oid,'INSERT,UPDATE,REFERENCES') then
        raise exception 'unexpected write grant: % %.%',r,t.nspname,t.relname;
      end if;
      expected_read := r='authenticated' and t.nspname='public';
      if has_table_privilege(r,t.oid,'SELECT') is distinct from expected_read
        or has_any_column_privilege(r,t.oid,'SELECT') is distinct from expected_read then
        raise exception 'unexpected read grant: % %.%',r,t.nspname,t.relname;
      end if;
      if has_table_privilege(r,t.oid,'SELECT WITH GRANT OPTION')
        or has_any_column_privilege(r,t.oid,'SELECT WITH GRANT OPTION') then
        raise exception 'unexpected read grant option: % %',r,t.relname;
      end if;
    end loop;
  end loop;
  for p in select f.oid,f.proowner,n.nspname,f.proname,f.prosecdef
      from pg_catalog.pg_proc f join pg_catalog.pg_namespace n on n.oid=f.pronamespace
      where n.nspname in ('at_private','at_access') or
        (n.nspname='public' and left(f.proname,3)='at_') loop
    foreach r in array array['anon','authenticated','service_role','supabase_auth_admin'] loop
      if pg_has_role(r,p.proowner,'MEMBER') then raise exception 'function owner membership: % %',r,p.proname; end if;
      expected_execute := (r='authenticated' and p.oid='at_access.active_membership(uuid)'::regprocedure)
        or (r='supabase_auth_admin' and p.oid='at_access.block_supervisor_leave_token(jsonb)'::regprocedure);
      if has_function_privilege(r,p.oid,'EXECUTE') is distinct from expected_execute
        or has_function_privilege(r,p.oid,'EXECUTE WITH GRANT OPTION') then
        raise exception 'unexpected function grant: % %',r,p.proname;
      end if;
    end loop;
    if p.prosecdef is distinct from (p.oid in ('at_access.active_membership(uuid)'::regprocedure,
        'at_access.block_supervisor_leave_token(jsonb)'::regprocedure)) then raise exception 'unexpected privileged function'; end if;
  end loop;
  for o in select oid,nspowner,nspname from pg_catalog.pg_namespace where nspname in ('at_private','at_access') loop
    foreach r in array array['anon','authenticated','service_role','supabase_auth_admin'] loop
      if pg_has_role(r,o.nspowner,'MEMBER') or has_schema_privilege(r,o.oid,'CREATE')
        or has_schema_privilege(r,o.oid,'USAGE WITH GRANT OPTION')
        or has_schema_privilege(r,o.oid,'USAGE') is distinct from
            (o.nspname='at_access' and r in ('authenticated','supabase_auth_admin')) then
        raise exception 'unexpected schema access: % %',r,o.nspname;
      end if;
    end loop;
  end loop;
  -- Reject membership in broad predefined read/write roles even with NOINHERIT.
  foreach r in array array['anon','authenticated','service_role','supabase_auth_admin'] loop
    if exists(select 1 from pg_catalog.pg_roles b where
      (b.rolsuper or b.rolcreaterole or b.rolname in ('pg_read_all_data','pg_write_all_data'))
      and pg_has_role(r,b.oid,'MEMBER')) then raise exception 'privileged role membership: %',r; end if;
  end loop;
end $$;
-- Prove the catalog detects grants invisible to a table-only privilege check.
grant select (full_name) on public.at_employees to service_role;
do $$ begin
  if has_table_privilege('service_role','public.at_employees','SELECT')
    or not has_any_column_privilege('service_role','public.at_employees','SELECT') then
    raise exception 'column grant probe failed'; end if;
end $$;
revoke select (full_name) on public.at_employees from service_role;
-- The hook may not execute any private writer even with permissive default ACLs.
set local role supabase_auth_admin;
do $$ begin
  begin
    perform 1 from public.at_attendance;
    raise exception 'auth hook read attendance';
  exception when insufficient_privilege then null; end;
  begin
    perform at_private.require_verified_context(null,null,null);
    raise exception 'auth hook called private writer boundary';
  exception when insufficient_privilege then null; end;
end $$;
reset role;
insert into auth.sessions(id,user_id) values ('ff000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001');
do $$ begin
  perform at_private.require_session_binding('aa000000-0000-4000-8000-000000000001','ff000000-0000-4000-8000-000000000001');
  begin
    perform at_private.require_session_binding('aa000000-0000-4000-8000-000000000002','ff000000-0000-4000-8000-000000000001');
    raise exception 'foreign session accepted';
  exception when insufficient_privilege then null; end;
  begin
    perform at_private.require_session_binding('aa000000-0000-4000-8000-000000000001',null);
    raise exception 'missing session accepted';
  exception when insufficient_privilege then null; end;
end $$;
-- The session row survives explicit expiry or an account ban. Neither is authorization.
do $$
declare actor uuid := 'aa000000-0000-4000-8000-000000000001';
    sid uuid := 'ff000000-0000-4000-8000-000000000001';
begin
    update auth.sessions set not_after=clock_timestamp()-interval '1 second' where id=sid;
    begin
        perform at_private.require_session_binding(actor,sid);
        raise exception 'expired session accepted';
    exception when insufficient_privilege then null; end;
    update auth.sessions set not_after=clock_timestamp()+interval '1 hour' where id=sid;
    perform at_private.require_session_binding(actor,sid);
    update auth.users set banned_until=clock_timestamp()+interval '1 hour' where id=actor;
    begin
        perform at_private.require_session_binding(actor,sid);
        raise exception 'banned user accepted';
    exception when insufficient_privilege then null; end;
    update auth.users set banned_until=clock_timestamp()-interval '1 second' where id=actor;
    begin
        perform at_private.require_session_binding(actor,sid);
    exception when insufficient_privilege then raise exception 'expired ban must allow active account'; end;
    update auth.users set deleted_at=clock_timestamp() where id=actor;
    begin
        perform at_private.require_session_binding(actor,sid);
        raise exception 'deleted user accepted';
    exception when insufficient_privilege then null; end;
    update auth.users set deleted_at=null, is_anonymous=true where id=actor;
    begin
        perform at_private.require_session_binding(actor,sid);
        raise exception 'anonymous user accepted';
    exception when insufficient_privilege then null; end;
    update auth.users set is_anonymous=false, banned_until=null where id=actor;
    update auth.sessions set not_after=null where id=sid;
    perform at_private.require_session_binding(actor,sid);
end $$;
-- Membership role is derived from the database; valid session alone is insufficient.
insert into auth.sessions(id,user_id) values
 ('ff000000-0000-4000-8000-000000000002','aa000000-0000-4000-8000-000000000002'),
 ('ff000000-0000-4000-8000-000000000003','aa000000-0000-4000-8000-000000000003');
do $$ begin
  if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001','ff000000-0000-4000-8000-000000000001') is distinct from 'super_admin' then raise exception 'root role mismatch'; end if;
  if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000002','ff000000-0000-4000-8000-000000000002') is distinct from 'supervisor' then raise exception 'supervisor role mismatch'; end if;
  begin
    perform at_private.require_active_role('bb000000-0000-4000-8000-000000000002','aa000000-0000-4000-8000-000000000001','ff000000-0000-4000-8000-000000000001');
    raise exception 'foreign organization accepted';
  exception when insufficient_privilege then null; end;
  begin
    perform at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000003','ff000000-0000-4000-8000-000000000003');
    raise exception 'inactive membership accepted';
  exception when insufficient_privilege then null; end;
end $$;
-- Re-read membership in the same session after a database-side role/active change.
do $$
declare org uuid := 'bb000000-0000-4000-8000-000000000001';
    actor uuid := 'aa000000-0000-4000-8000-000000000001';
    sid uuid := 'ff000000-0000-4000-8000-000000000001';
begin
    update public.at_memberships set role='admin' where organization_id=org and user_id=actor;
    if at_private.require_active_role(org,actor,sid) is distinct from 'admin' then
        raise exception 'role change not reflected'; end if;
    update public.at_memberships set active=false where organization_id=org and user_id=actor;
    begin
        perform at_private.require_active_role(org,actor,sid);
        raise exception 'membership deactivated after issuance accepted';
    exception when insufficient_privilege then null; end;
    update public.at_memberships set active=true,role='super_admin' where organization_id=org and user_id=actor;
end $$;
update public.at_employees set active=false where organization_id='bb000000-0000-4000-8000-000000000001' and id='dd000000-0000-4000-8000-000000000001';
do $$ begin
  begin
    perform at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000002','ff000000-0000-4000-8000-000000000002');
    raise exception 'inactive supervisor accepted';
  exception when insufficient_privilege then null; end;
end $$;
update public.at_employees set active=true where organization_id='bb000000-0000-4000-8000-000000000001' and id='dd000000-0000-4000-8000-000000000001';
delete from auth.sessions where id in ('ff000000-0000-4000-8000-000000000001','ff000000-0000-4000-8000-000000000002','ff000000-0000-4000-8000-000000000003');
do $$ begin
  begin
    perform at_private.require_session_binding('aa000000-0000-4000-8000-000000000001','ff000000-0000-4000-8000-000000000001');
    raise exception 'revoked session accepted';
  exception when insufficient_privilege then null; end;
end $$;
-- Reissue test sessions after the explicit revocation test above.
insert into auth.sessions(id,user_id) values
 ('ff000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001'),
 ('ff000000-0000-4000-8000-000000000002','aa000000-0000-4000-8000-000000000002');
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000002',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}',true);
do $$ begin
  if (select count(*) from public.at_attendance)<>1 or (select count(*) from public.at_memberships)<>1 then raise exception 'active supervisor denied'; end if;
  if at_access.active_membership('bb000000-0000-4000-8000-000000000002') then raise exception 'foreign membership accepted'; end if;
end $$;
reset role;
update public.at_employees set active=false where organization_id='bb000000-0000-4000-8000-000000000001' and id='dd000000-0000-4000-8000-000000000001';
set local role authenticated;
do $$ begin
  if exists(select 1 from public.at_attendance) or exists(select 1 from public.at_employees)
     or exists(select 1 from public.at_memberships) or exists(select 1 from public.at_organizations)
     or exists(select 1 from public.at_statuses) or exists(select 1 from public.at_supervisor_scope)
     then raise exception 'inactive linked employee still has access'; end if;
end $$;
reset role;
update public.at_employees set active=true where organization_id='bb000000-0000-4000-8000-000000000001' and id='dd000000-0000-4000-8000-000000000001';
set local role authenticated;
do $$ begin
  if (select count(*) from public.at_attendance)<>1 then raise exception 'reactivated supervisor scope wrong'; end if;
end $$;
reset role;
-- A still-valid JWT is not enough to read protected rows. All changes below are test-only.
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000001',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000001","role":"authenticated","session_id":"ff000000-0000-4000-8000-000000000001"}',true);
do $$ begin
  if (select count(*) from public.at_attendance)<>2 or (select count(*) from public.at_employees)<>2 then raise exception 'valid session read denied'; end if;
end $$;
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000001","role":"authenticated"}',true);
do $$ begin
  if at_access.active_membership('bb000000-0000-4000-8000-000000000001') or exists(select 1 from public.at_attendance) or exists(select 1 from public.at_employees) or exists(select 1 from public.at_memberships) or exists(select 1 from public.at_organizations) or exists(select 1 from public.at_statuses) then raise exception 'missing session read accepted'; end if;
end $$;
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000001","role":"authenticated","session_id":"invalid"}',true);
do $$ begin
  if at_access.active_membership('bb000000-0000-4000-8000-000000000001') or exists(select 1 from public.at_attendance) or exists(select 1 from public.at_employees) or exists(select 1 from public.at_memberships) or exists(select 1 from public.at_organizations) or exists(select 1 from public.at_statuses) then raise exception 'malformed session read accepted'; end if;
end $$;
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000001","role":"authenticated","session_id":"ff000000-0000-4000-8000-000000000002"}',true);
do $$ begin
  if at_access.active_membership('bb000000-0000-4000-8000-000000000001') or exists(select 1 from public.at_attendance) or exists(select 1 from public.at_employees) or exists(select 1 from public.at_memberships) or exists(select 1 from public.at_organizations) or exists(select 1 from public.at_statuses) then raise exception 'foreign session read accepted'; end if;
end $$;
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000001","role":"authenticated","session_id":"ff000000-0000-4000-8000-000000000099"}',true);
do $$ begin
  if at_access.active_membership('bb000000-0000-4000-8000-000000000001') or exists(select 1 from public.at_attendance) or exists(select 1 from public.at_employees) or exists(select 1 from public.at_memberships) or exists(select 1 from public.at_organizations) or exists(select 1 from public.at_statuses) then raise exception 'unknown session read accepted'; end if;
end $$;
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000001","role":"authenticated","session_id":"ff000000-0000-4000-8000-000000000001"}',true);
reset role;
update auth.sessions set not_after=statement_timestamp()-interval '1 minute' where id='ff000000-0000-4000-8000-000000000001';
set local role authenticated;
do $$ begin
  if at_access.active_membership('bb000000-0000-4000-8000-000000000001') or exists(select 1 from public.at_attendance) or exists(select 1 from public.at_employees) or exists(select 1 from public.at_memberships) or exists(select 1 from public.at_organizations) or exists(select 1 from public.at_statuses) then raise exception 'expired session read accepted'; end if;
end $$;
reset role;
update auth.sessions set not_after=null where id='ff000000-0000-4000-8000-000000000001';
update auth.users set banned_until=statement_timestamp()+interval '1 hour' where id='aa000000-0000-4000-8000-000000000001';
set local role authenticated;
do $$ begin
  if at_access.active_membership('bb000000-0000-4000-8000-000000000001') or exists(select 1 from public.at_attendance) or exists(select 1 from public.at_employees) or exists(select 1 from public.at_memberships) or exists(select 1 from public.at_organizations) or exists(select 1 from public.at_statuses) then raise exception 'banned user read accepted'; end if;
end $$;
reset role;
update auth.users set banned_until=statement_timestamp()-interval '1 hour' where id='aa000000-0000-4000-8000-000000000001';
update auth.users set deleted_at=statement_timestamp() where id='aa000000-0000-4000-8000-000000000001';
set local role authenticated;
do $$ begin
  if at_access.active_membership('bb000000-0000-4000-8000-000000000001') or exists(select 1 from public.at_attendance) or exists(select 1 from public.at_employees) or exists(select 1 from public.at_memberships) or exists(select 1 from public.at_organizations) or exists(select 1 from public.at_statuses) then raise exception 'deleted user read accepted'; end if;
end $$;
reset role;
update auth.users set deleted_at=null where id='aa000000-0000-4000-8000-000000000001';
update auth.users set is_anonymous=true where id='aa000000-0000-4000-8000-000000000001';
set local role authenticated;
do $$ begin
  if at_access.active_membership('bb000000-0000-4000-8000-000000000001') or exists(select 1 from public.at_attendance) or exists(select 1 from public.at_employees) or exists(select 1 from public.at_memberships) or exists(select 1 from public.at_organizations) or exists(select 1 from public.at_statuses) then raise exception 'anonymous user read accepted'; end if;
end $$;
reset role;
update auth.users set is_anonymous=false where id='aa000000-0000-4000-8000-000000000001';
delete from auth.sessions where id='ff000000-0000-4000-8000-000000000001';
set local role authenticated;
do $$ begin
  if at_access.active_membership('bb000000-0000-4000-8000-000000000001') or exists(select 1 from public.at_attendance) or exists(select 1 from public.at_employees) or exists(select 1 from public.at_memberships) or exists(select 1 from public.at_organizations) or exists(select 1 from public.at_statuses) then raise exception 'revoked session read accepted'; end if;
end $$;
reset role;
insert into auth.sessions(id,user_id) values ('ff000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001');
set local role authenticated;
do $$ begin
  if (select count(*) from public.at_attendance)<>2 then raise exception 'restored session read denied'; end if;
end $$;
reset role;
-- Exercise the actual hook role with both Auth issuance methods before leave.
set local role supabase_auth_admin;
do $hook_before$ declare actor uuid; method text; claims jsonb; event jsonb; begin
  foreach actor in array array['aa000000-0000-4000-8000-000000000001'::uuid,'aa000000-0000-4000-8000-000000000002'::uuid] loop
    foreach method in array array['password','token_refresh'] loop
      claims := jsonb_build_object('role','authenticated','sub',actor,'probe','synthetic');
      event := jsonb_build_object('user_id',actor,'claims',claims,'authentication_method',method);
      if at_access.block_supervisor_leave_token(event) is distinct from jsonb_build_object('claims',claims) then
        raise exception 'eligible actor hook claims not preserved';
      end if;
    end loop;
  end loop;
end $hook_before$;
reset role;
-- Approve a frozen leave for today; an existing session and a new token must both be denied.
insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date)
 values('bb000000-0000-4000-8000-000000000001','ab000000-0000-4000-8000-000000000001','leave','individual',
 (statement_timestamp() at time zone 'Asia/Aden')::date,(statement_timestamp() at time zone 'Asia/Aden')::date);
insert into public.at_leave_permission_members values('bb000000-0000-4000-8000-000000000001','ab000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001');
update public.at_leave_permission_grants set is_frozen=true where id='ab000000-0000-4000-8000-000000000001';
do $$ begin
  begin
    perform at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000002','ff000000-0000-4000-8000-000000000002');
    raise exception 'supervisor on leave accepted';
  exception when insufficient_privilege then null; end;
  if not has_function_privilege('supabase_auth_admin','at_access.block_supervisor_leave_token(jsonb)','EXECUTE') then raise exception 'hook not callable by auth'; end if;
end $$;
set local role supabase_auth_admin;
do $hook_after$ declare actor uuid; method text; claims jsonb; event jsonb; response jsonb; begin
  foreach actor in array array['aa000000-0000-4000-8000-000000000001'::uuid,'aa000000-0000-4000-8000-000000000002'::uuid] loop
    foreach method in array array['password','token_refresh'] loop
      claims := jsonb_build_object('role','authenticated','sub',actor,'probe','synthetic');
      event := jsonb_build_object('user_id',actor,'claims',claims,'authentication_method',method);
      response := at_access.block_supervisor_leave_token(event);
      if actor='aa000000-0000-4000-8000-000000000002'::uuid then
        if (response->'error'->>'http_code') is distinct from '403' or response ? 'claims' then
          raise exception 'supervisor on leave accepted by hook';
        end if;
      elsif response is distinct from jsonb_build_object('claims',claims) then
        raise exception 'unrelated administrator denied or claims changed';
      end if;
    end loop;
  end loop;
end $hook_after$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000002',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}',true);
do $$ begin
  if exists(select 1 from public.at_attendance) or exists(select 1 from public.at_memberships) then raise exception 'leave supervisor still has read access'; end if;
end $$;
reset role;
update public.at_organizations set active=false where id='bb000000-0000-4000-8000-000000000001';
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000001',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}',true);
do $$ begin
  if exists(select 1 from public.at_memberships) or exists(select 1 from public.at_attendance) then raise exception 'inactive organization still visible'; end if;
end $$;
reset role;
rollback;
