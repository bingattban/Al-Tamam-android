-- Run only in a disposable database after schema.sql; fixtures always roll back.
begin;
insert into auth.users(id) values
 ('aa000000-0000-4000-8000-000000000001'),
 ('aa000000-0000-4000-8000-000000000002'),
 ('aa000000-0000-4000-8000-000000000003'),
 ('aa000000-0000-4000-8000-000000000004');
insert into auth.sessions(id,user_id) values
 ('fa000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001'),
 ('fa000000-0000-4000-8000-000000000002','aa000000-0000-4000-8000-000000000002'),
 ('fa000000-0000-4000-8000-000000000003','aa000000-0000-4000-8000-000000000003'),
 ('fa000000-0000-4000-8000-000000000004','aa000000-0000-4000-8000-000000000004');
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
-- Constraints checked under owner; policy checks below use API roles.
do $$ begin
  begin
    insert into public.at_attendance values ('bb000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001','2026-01-01','ee000000-0000-4000-8000-000000000001',2);
    raise exception 'duplicate accepted';
  exception when unique_violation then null; end;
  begin
    insert into public.at_attendance values ('bb000000-0000-4000-8000-000000000002','dd000000-0000-4000-8000-000000000002','2026-01-01','ee000000-0000-4000-8000-000000000001',1);
    raise exception 'cross-tenant reference accepted';
  exception when foreign_key_violation then null; end;
end $$;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000001',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000001","role":"authenticated","session_id":"fa000000-0000-4000-8000-000000000001"}',true);
do $$ begin
  if (select count(*) from public.at_attendance) <> 2 then raise exception 'admin scope incorrect'; end if;
  if (select count(*) from public.at_organizations) <> 1 then raise exception 'tenant scope incorrect'; end if;
  begin
    update public.at_attendance set revision=2;
    raise exception 'client write accepted';
  exception when insufficient_privilege then null; end;
  begin
    update public.at_memberships set role='super_admin';
    raise exception 'role mutation accepted';
  exception when insufficient_privilege then null; end;
end $$;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000002',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000002","role":"authenticated","session_id":"fa000000-0000-4000-8000-000000000002"}',true);
do $$ begin
  if (select count(*) from public.at_attendance) <> 1 then raise exception 'supervisor attendance scope incorrect'; end if;
  if (select count(*) from public.at_employees) <> 1 then raise exception 'supervisor employee scope incorrect'; end if;
end $$;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000003',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000003","role":"authenticated","session_id":"fa000000-0000-4000-8000-000000000003"}',true);
do $$ begin
  if exists (select 1 from public.at_attendance) then raise exception 'disabled user access'; end if;
end $$;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000004',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000004","role":"authenticated","session_id":"fa000000-0000-4000-8000-000000000004"}',true);
do $$ begin
  if exists (select 1 from public.at_attendance) then raise exception 'nonmember access'; end if;
end $$;
reset role;
set local role anon;
do $$ begin
  begin
    perform 1 from public.at_attendance;
    raise exception 'anonymous read accepted';
  exception when insufficient_privilege then null; end;
end $$;
reset role;
rollback;
