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
\ir admin_leave_gate_candidate.sql
update public.at_memberships set active=true,linked_employee_id='dd000000-0000-4000-8000-000000000002' where user_id='aa000000-0000-4000-8000-000000000003';
insert into auth.sessions(id,user_id) values ('ff000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001'),('ff000000-0000-4000-8000-000000000002','aa000000-0000-4000-8000-000000000002'),('ff000000-0000-4000-8000-000000000003','aa000000-0000-4000-8000-000000000003');
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000001','claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for super_admin'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000001',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for super_admin'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001','ff000000-0000-4000-8000-000000000001') is distinct from 'super_admin' then raise exception 'write gate denied super_admin'; end if;
end $$;
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000002','claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for supervisor'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000002',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for supervisor'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000002','ff000000-0000-4000-8000-000000000002') is distinct from 'supervisor' then raise exception 'write gate denied supervisor'; end if;
end $$;
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000003','claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for admin'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000003',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for admin'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000003','ff000000-0000-4000-8000-000000000003') is distinct from 'admin' then raise exception 'write gate denied admin'; end if;
end $$;
savepoint draft_case;
insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date) values('bb000000-0000-4000-8000-000000000001','ab000000-0000-4000-8000-000000000001','leave','individual',(statement_timestamp() at time zone 'Asia/Aden')::date+(0),(statement_timestamp() at time zone 'Asia/Aden')::date+(0));
insert into public.at_leave_permission_members values('bb000000-0000-4000-8000-000000000001','ab000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001'),('bb000000-0000-4000-8000-000000000001','ab000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000002');
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000001','claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for super_admin'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000001',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for super_admin'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001','ff000000-0000-4000-8000-000000000001') is distinct from 'super_admin' then raise exception 'write gate denied super_admin'; end if;
end $$;
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000002','claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for supervisor'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000002',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for supervisor'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000002','ff000000-0000-4000-8000-000000000002') is distinct from 'supervisor' then raise exception 'write gate denied supervisor'; end if;
end $$;
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000003','claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for admin'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000003',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for admin'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000003','ff000000-0000-4000-8000-000000000003') is distinct from 'admin' then raise exception 'write gate denied admin'; end if;
end $$;
rollback to savepoint draft_case;
release savepoint draft_case;
savepoint permission_case;
insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date) values('bb000000-0000-4000-8000-000000000001','ab000000-0000-4000-8000-000000000001','permission','individual',(statement_timestamp() at time zone 'Asia/Aden')::date+(0),(statement_timestamp() at time zone 'Asia/Aden')::date+(0));
insert into public.at_leave_permission_members values('bb000000-0000-4000-8000-000000000001','ab000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001'),('bb000000-0000-4000-8000-000000000001','ab000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000002');
update public.at_leave_permission_grants set is_frozen=true where id='ab000000-0000-4000-8000-000000000001';
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000001','claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for super_admin'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000001',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for super_admin'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001','ff000000-0000-4000-8000-000000000001') is distinct from 'super_admin' then raise exception 'write gate denied super_admin'; end if;
end $$;
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000002','claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for supervisor'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000002',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for supervisor'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000002','ff000000-0000-4000-8000-000000000002') is distinct from 'supervisor' then raise exception 'write gate denied supervisor'; end if;
end $$;
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000003','claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for admin'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000003',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for admin'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000003','ff000000-0000-4000-8000-000000000003') is distinct from 'admin' then raise exception 'write gate denied admin'; end if;
end $$;
rollback to savepoint permission_case;
release savepoint permission_case;
savepoint future_case;
insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date) values('bb000000-0000-4000-8000-000000000001','ab000000-0000-4000-8000-000000000001','leave','individual',(statement_timestamp() at time zone 'Asia/Aden')::date+(1),(statement_timestamp() at time zone 'Asia/Aden')::date+(1));
insert into public.at_leave_permission_members values('bb000000-0000-4000-8000-000000000001','ab000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001'),('bb000000-0000-4000-8000-000000000001','ab000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000002');
update public.at_leave_permission_grants set is_frozen=true where id='ab000000-0000-4000-8000-000000000001';
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000001','claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for super_admin'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000001',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for super_admin'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001','ff000000-0000-4000-8000-000000000001') is distinct from 'super_admin' then raise exception 'write gate denied super_admin'; end if;
end $$;
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000002','claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for supervisor'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000002',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for supervisor'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000002','ff000000-0000-4000-8000-000000000002') is distinct from 'supervisor' then raise exception 'write gate denied supervisor'; end if;
end $$;
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000003','claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for admin'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000003',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for admin'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000003','ff000000-0000-4000-8000-000000000003') is distinct from 'admin' then raise exception 'write gate denied admin'; end if;
end $$;
rollback to savepoint future_case;
release savepoint future_case;
savepoint past_case;
insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date) values('bb000000-0000-4000-8000-000000000001','ab000000-0000-4000-8000-000000000001','leave','individual',(statement_timestamp() at time zone 'Asia/Aden')::date+(-1),(statement_timestamp() at time zone 'Asia/Aden')::date+(-1));
insert into public.at_leave_permission_members values('bb000000-0000-4000-8000-000000000001','ab000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001'),('bb000000-0000-4000-8000-000000000001','ab000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000002');
update public.at_leave_permission_grants set is_frozen=true where id='ab000000-0000-4000-8000-000000000001';
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000001','claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for super_admin'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000001',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for super_admin'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001','ff000000-0000-4000-8000-000000000001') is distinct from 'super_admin' then raise exception 'write gate denied super_admin'; end if;
end $$;
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000002','claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for supervisor'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000002',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for supervisor'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000002','ff000000-0000-4000-8000-000000000002') is distinct from 'supervisor' then raise exception 'write gate denied supervisor'; end if;
end $$;
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000003','claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for admin'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000003',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for admin'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000003','ff000000-0000-4000-8000-000000000003') is distinct from 'admin' then raise exception 'write gate denied admin'; end if;
end $$;
rollback to savepoint past_case;
release savepoint past_case;
savepoint today_case;
insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date) values('bb000000-0000-4000-8000-000000000001','ab000000-0000-4000-8000-000000000001','leave','individual',(statement_timestamp() at time zone 'Asia/Aden')::date+(0),(statement_timestamp() at time zone 'Asia/Aden')::date+(0));
insert into public.at_leave_permission_members values('bb000000-0000-4000-8000-000000000001','ab000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001'),('bb000000-0000-4000-8000-000000000001','ab000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000002');
update public.at_leave_permission_grants set is_frozen=true where id='ab000000-0000-4000-8000-000000000001';
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000001','claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for super_admin'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000001',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for super_admin'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001','ff000000-0000-4000-8000-000000000001') is distinct from 'super_admin' then raise exception 'write gate denied super_admin'; end if;
end $$;
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000002','claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}'::jsonb,'authentication_method',method));
 if (response->'error'->>'http_code') is distinct from '403' or response ? 'claims' then raise exception 'hook policy mismatch for supervisor'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000002',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from false or (exists(select 1 from public.at_attendance)) is distinct from false then raise exception 'read policy mismatch for supervisor'; end if;
end $$;
reset role;
do $$ begin
 begin perform at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000002','ff000000-0000-4000-8000-000000000002'); raise exception 'write gate allowed supervisor'; exception when insufficient_privilege then null; end;
end $$;
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000003','claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}'::jsonb,'authentication_method',method));
 if (response->'error'->>'http_code') is distinct from '403' or response ? 'claims' then raise exception 'hook policy mismatch for admin'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000003',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from false or (exists(select 1 from public.at_attendance)) is distinct from false then raise exception 'read policy mismatch for admin'; end if;
end $$;
reset role;
do $$ begin
 begin perform at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000003','ff000000-0000-4000-8000-000000000003'); raise exception 'write gate allowed admin'; exception when insufficient_privilege then null; end;
end $$;
rollback to savepoint today_case;
release savepoint today_case;
savepoint unlinked_case;
update public.at_memberships set linked_employee_id=null where user_id='aa000000-0000-4000-8000-000000000003';
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000001','claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for super_admin'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000001',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for super_admin'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001','ff000000-0000-4000-8000-000000000001') is distinct from 'super_admin' then raise exception 'write gate denied super_admin'; end if;
end $$;
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000002','claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for supervisor'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000002',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for supervisor'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000002','ff000000-0000-4000-8000-000000000002') is distinct from 'supervisor' then raise exception 'write gate denied supervisor'; end if;
end $$;
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000003','claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}'::jsonb,'authentication_method',method));
 if (response->'error'->>'http_code') is distinct from '403' or response ? 'claims' then raise exception 'hook policy mismatch for admin'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000003',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from false or (exists(select 1 from public.at_attendance)) is distinct from false then raise exception 'read policy mismatch for admin'; end if;
end $$;
reset role;
do $$ begin
 begin perform at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000003','ff000000-0000-4000-8000-000000000003'); raise exception 'write gate allowed admin'; exception when insufficient_privilege then null; end;
end $$;
rollback to savepoint unlinked_case;
release savepoint unlinked_case;
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000001','claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for super_admin'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000001',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for super_admin'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001','ff000000-0000-4000-8000-000000000001') is distinct from 'super_admin' then raise exception 'write gate denied super_admin'; end if;
end $$;
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000002','claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for supervisor'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000002',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for supervisor'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000002','ff000000-0000-4000-8000-000000000002') is distinct from 'supervisor' then raise exception 'write gate denied supervisor'; end if;
end $$;
set local role supabase_auth_admin;
do $$ declare response jsonb; method text; begin
 foreach method in array array['password','token_refresh'] loop
 response:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id','aa000000-0000-4000-8000-000000000003','claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}'::jsonb,'authentication_method',method));
 if response is distinct from jsonb_build_object('claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}'::jsonb) then raise exception 'hook policy mismatch for admin'; end if;
 end loop;
end $$;
reset role;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000003',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000003","session_id":"ff000000-0000-4000-8000-000000000003","role":"authenticated"}',true);
do $$ begin
 if at_access.active_membership('bb000000-0000-4000-8000-000000000001') is distinct from true or (exists(select 1 from public.at_attendance)) is distinct from true then raise exception 'read policy mismatch for admin'; end if;
end $$;
reset role;
do $$ begin
 if at_private.require_active_role('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000003','ff000000-0000-4000-8000-000000000003') is distinct from 'admin' then raise exception 'write gate denied admin'; end if;
end $$;
select 'ADMIN_SUPERVISOR_LEAVE_GATE_PASS';
rollback;
