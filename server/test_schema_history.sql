-- Run only after schema.sql and schema_history.sql in a disposable database; fixtures roll back.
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
update public.at_employees set employee_code='003'
 where organization_id='bb000000-0000-4000-8000-000000000001' and id='dd000000-0000-4000-8000-000000000001';
do $$ begin
    if (select count(*) from public.at_employee_code_registry where organization_id='bb000000-0000-4000-8000-000000000001') <> 3 then
      raise exception 'historical code was lost'; end if;
    begin
      update public.at_employees set employee_code='001' where organization_id='bb000000-0000-4000-8000-000000000001' and id='dd000000-0000-4000-8000-000000000002';
      raise exception 'historical code reused';
    exception when unique_violation then null; end;
    begin
      delete from public.at_employee_code_registry where employee_code='001';
      raise exception 'registry deleted';
    exception when check_violation then null; end;
end $$;
insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date)
 select id,'ff000000-0000-4000-8000-000000000001','leave','individual','2026-02-01','2026-02-02' from public.at_organizations;
insert into public.at_leave_permission_members values
 ('bb000000-0000-4000-8000-000000000001','ff000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001');
update public.at_leave_permission_grants set is_frozen=true where organization_id='bb000000-0000-4000-8000-000000000001';
insert into public.at_audit_logs(organization_id,action_name) select id,'test' from public.at_organizations;
do $$ begin
    begin
      insert into public.at_leave_permission_members values ('bb000000-0000-4000-8000-000000000001','ff000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000002');
      raise exception 'frozen roster expanded';
    exception when check_violation then null; end;
    begin
      update public.at_leave_permission_grants set is_frozen=false where is_frozen;
      raise exception 'grant unfrozen';
    exception when check_violation then null; end;
    begin
      delete from public.at_leave_permission_members;
      raise exception 'frozen member removed';
    exception when check_violation then null; end;
    begin
      update public.at_audit_logs set action_name='changed';
      raise exception 'audit modified';
    exception when check_violation then null; end;
    begin
      insert into public.at_leave_permission_members values ('bb000000-0000-4000-8000-000000000002','ff000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000002');
      raise exception 'cross tenant grant member accepted';
    exception when foreign_key_violation then null; end;
end $$;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000001',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000001","role":"authenticated","session_id":"fa000000-0000-4000-8000-000000000001"}',true);
do $$ begin
    if (select count(*) from public.at_employee_code_registry) <> 3 or
       (select count(*) from public.at_leave_permission_grants) <> 1 or
       (select count(*) from public.at_leave_permission_members) <> 1 or
       (select count(*) from public.at_audit_logs) <> 1 then raise exception 'admin history scope incorrect'; end if;
    begin
      insert into public.at_audit_logs(organization_id,action_name) values ('bb000000-0000-4000-8000-000000000001','forged');
      raise exception 'client audit write accepted';
    exception when insufficient_privilege then null; end;
end $$;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000002',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000002","role":"authenticated","session_id":"fa000000-0000-4000-8000-000000000002"}',true);
do $$ begin
    if exists(select 1 from public.at_employee_code_registry) or exists(select 1 from public.at_leave_permission_grants)
       or exists(select 1 from public.at_leave_permission_members) or exists(select 1 from public.at_audit_logs)
    then raise exception 'supervisor history disclosure'; end if;
end $$;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000003',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000003","role":"authenticated","session_id":"fa000000-0000-4000-8000-000000000003"}',true);
do $$ begin
    if exists(select 1 from public.at_audit_logs) then raise exception 'disabled account audit disclosure'; end if;
end $$;
reset role;
set local role anon;
do $$ begin
    begin
      perform 1 from public.at_leave_permission_grants;
      raise exception 'anonymous grant read accepted';
    exception when insufficient_privilege then null; end;
end $$;
reset role;
rollback;
