-- Disposable database only; run after schema.sql, schema_history.sql and schema_sync.sql.
begin;
do $$
declare
    org uuid := 'bb000000-0000-4000-8000-000000000001';
    other_org uuid := 'bb000000-0000-4000-8000-000000000002';
    actor uuid := 'aa000000-0000-4000-8000-000000000001';
    disabled_actor uuid := 'aa000000-0000-4000-8000-000000000002';
    supervisor uuid := 'aa000000-0000-4000-8000-000000000003';
    employee uuid := 'dd000000-0000-4000-8000-000000000001';
    other_employee uuid := 'dd000000-0000-4000-8000-000000000002';
    shift uuid := 'cc000000-0000-4000-8000-000000000001';
    present uuid := 'ee000000-0000-4000-8000-000000000001';
    absent uuid := 'ee000000-0000-4000-8000-000000000002';
    test_grant_id uuid := 'ff000000-0000-4000-8000-000000000001';
    day date := (clock_timestamp() at time zone 'Asia/Aden')::date;
    month_day date := date_trunc('month', day::timestamp)::date;
    supervisor_operation text;
    operation text; next_operation text; stale_operation text; denied_operation text;
    receipt at_private.attendance_receipts%rowtype;
    present_digest text; absent_digest text;
begin
    if at_private.framed_digest(array['attendance-status-v1', present::text]) <>
      'f7b75d6b40308767906a4a6c306521df01f28d6f9eb3a6b92992d508ce0c3d49' then
      raise exception 'digest framing incompatible'; end if;
    if at_private.framed_digest(array['attendance-sync-v1',org::text,employee::text,'2026-11-27','0',
      'f7b75d6b40308767906a4a6c306521df01f28d6f9eb3a6b92992d508ce0c3d49']) <>
      'b0653bae852104f3f9ef3a580f7aa7af450d96b494e20582aa4659adc152584f' then
      raise exception 'operation framing incompatible'; end if;
    insert into auth.users(id) values(actor),(disabled_actor),(supervisor);
    insert into public.at_organizations(id,name) values(org,'test A'),(other_org,'test B');
    insert into public.at_shifts(organization_id,id,name) values(org,shift,'test shift');
    insert into public.at_employees(organization_id,id,employee_code,full_name,rank,shift_id,joined_date)
        values(org,employee,'001','test employee','test',shift,day-30);
    insert into public.at_employees(organization_id,id,employee_code,full_name,rank,shift_id,joined_date)
        values(org,other_employee,'002','other employee','test',shift,day-30);
    insert into public.at_employee_history values(org,employee,day-30,1,'001','test employee','test',shift),
        (org,other_employee,day-30,1,'002','other employee','test',shift);
    insert into public.at_memberships(organization_id,user_id,role,linked_employee_id,active)
        values(org,actor,'super_admin',null,true),(org,disabled_actor,'admin',null,false),
            (org,supervisor,'supervisor',employee,true);
    insert into public.at_supervisor_scope values(org,supervisor,other_employee);
    insert into public.at_statuses(organization_id,id,code_key,name,symbol,color_hex)
        values(org,present,'present','present','P','#0000FF'),(org,absent,'absent','absent','A','#FF0000');
    insert into public.at_status_history values(org,present,day-30,1,'present','P','#0000FF'),
        (org,absent,day-30,1,'absent','A','#FF0000');
    insert into public.at_months values(org,month_day,'OPEN');
    present_digest := at_private.framed_digest(array['attendance-status-v1',present::text]);
    absent_digest := at_private.framed_digest(array['attendance-status-v1',absent::text]);
    operation := at_private.framed_digest(array['attendance-sync-v1',org::text,employee::text,to_char(day,'YYYY-MM-DD'),'0',present_digest]);
    next_operation := at_private.framed_digest(array['attendance-sync-v1',org::text,employee::text,to_char(day,'YYYY-MM-DD'),'1',absent_digest]);
    stale_operation := at_private.framed_digest(array['attendance-sync-v1',org::text,employee::text,to_char(day,'YYYY-MM-DD'),'0',absent_digest]);
    begin
        perform at_private.apply_attendance_sync(org,disabled_actor,employee,day,present,0,operation);
        raise exception 'disabled actor accepted';
    exception when insufficient_privilege then null; end;
    begin
        perform at_private.apply_attendance_sync(org,supervisor,employee,day,present,0,operation);
        raise exception 'out of scope supervisor write accepted';
    exception when insufficient_privilege then null; end;
    begin
        perform at_private.apply_attendance_sync(other_org,actor,employee,day,present,0,operation);
        raise exception 'cross tenant accepted';
    exception when insufficient_privilege then null; end;
    begin
        perform at_private.apply_attendance_sync(org,actor,employee,day,present,0,repeat('a',64));
        raise exception 'forged operation accepted';
    exception when invalid_parameter_value then null; end;
    receipt := at_private.apply_attendance_sync(org,actor,employee,day,present,0,operation);
    if receipt.revision <> 1 or receipt.content_digest <> present_digest then raise exception 'incorrect initial receipt'; end if;
    if not exists(select 1 from public.at_audit_logs l where l.organization_id=org and l.id=receipt.audit_id
        and l.actor_user_id=actor and l.target_employee_id=employee and l.action_name='attendance_sync') then
        raise exception 'receipt audit link missing'; end if;
    -- Corrupt audit semantics only inside a rollback fixture.
    begin
        alter table public.at_audit_logs disable trigger at_audit_immutable;
        update public.at_audit_logs set target_employee_id=other_employee where organization_id=org and id=receipt.audit_id;
        perform at_private.apply_attendance_sync(org,actor,employee,day,present,0,operation);
        raise exception 'wrong receipt audit accepted';
    exception when check_violation then
        if sqlerrm <> 'attendance receipt audit inconsistent' then raise; end if;
    end;
    begin
        update public.at_attendance set status_id=absent where organization_id=org and employee_id=employee and official_date=day;
        perform at_private.apply_attendance_sync(org,actor,employee,day,present,0,operation);
        raise exception 'inconsistent attendance replay accepted';
    exception when check_violation then
        if sqlerrm <> 'attendance receipt inconsistent' then raise; end if;
    end;
    receipt := at_private.apply_attendance_sync(org,actor,employee,day,present,0,operation);
    if receipt.revision <> 1 or (select count(*) from public.at_audit_logs where organization_id=org) <> 1 then
        raise exception 'replay duplicated audit'; end if;
    begin
        perform at_private.apply_attendance_sync(org,actor,employee,day,absent,0,stale_operation);
        raise exception 'stale revision accepted';
    exception when serialization_failure then null; end;
    update public.at_months set state='LOCKED' where organization_id=org and month_start=month_day;
    begin
        perform at_private.apply_attendance_sync(org,actor,employee,day,absent,1,next_operation);
        raise exception 'locked month accepted';
    exception when check_violation then null; end;
    update public.at_months set state='OPEN' where organization_id=org and month_start=month_day;
    insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date)
        values(org,test_grant_id,'leave','individual',day,day);
    insert into public.at_leave_permission_members values(org,test_grant_id,employee);
    begin
        perform at_private.apply_attendance_sync(org,actor,employee,day,absent,1,next_operation);
        raise exception 'grant overwritten';
    exception when check_violation then null; end;
    delete from public.at_leave_permission_members where organization_id=org and at_leave_permission_members.grant_id=test_grant_id;
    delete from public.at_leave_permission_grants where organization_id=org and id=test_grant_id;
    denied_operation := at_private.framed_digest(array['attendance-sync-v1',org::text,employee::text,to_char(day+1,'YYYY-MM-DD'),'0',present_digest]);
    begin
        perform at_private.apply_attendance_sync(org,actor,employee,day+1,present,0,denied_operation);
        raise exception 'future date accepted';
    exception when check_violation then null; end;
    -- Force an outer subtransaction abort after successful mutation; all three writes must roll back.
    begin
        perform at_private.apply_attendance_sync(org,actor,employee,day,absent,1,next_operation);
        raise exception 'rollback probe' using errcode='P0002';
    exception when no_data_found then null; end;
    if (select a.revision from public.at_attendance a where a.organization_id=org and a.employee_id=employee and a.official_date=day) <> 1
        or exists(select 1 from at_private.attendance_receipts r where r.organization_id=org and r.operation_id=next_operation)
        or (select count(*) from public.at_audit_logs where organization_id=org) <> 1 then
        raise exception 'partial write survived rollback'; end if;
    receipt := at_private.apply_attendance_sync(org,actor,employee,day,absent,1,next_operation);
    if receipt.revision <> 2 or receipt.content_digest <> absent_digest then raise exception 'incorrect updated receipt'; end if;
    receipt := at_private.apply_attendance_sync(org,actor,employee,day,present,0,operation);
    if receipt.revision <> 1 or (select a.revision from public.at_attendance a where a.organization_id=org and a.employee_id=employee and a.official_date=day) <> 2
        or (select count(*) from public.at_audit_logs where organization_id=org) <> 2 then raise exception 'old receipt rewound state'; end if;
    supervisor_operation := at_private.framed_digest(array['attendance-sync-v1',org::text,other_employee::text,to_char(day,'YYYY-MM-DD'),'0',present_digest]);
    receipt := at_private.apply_attendance_sync(org,supervisor,other_employee,day,present,0,supervisor_operation);
    if receipt.revision <> 1 or receipt.actor_user_id <> supervisor then raise exception 'incorrect supervisor receipt'; end if;
    receipt := at_private.apply_attendance_sync(org,supervisor,other_employee,day,present,0,supervisor_operation);
    if receipt.revision <> 1 or (select count(*) from public.at_audit_logs where organization_id=org) <> 3 then
        raise exception 'supervisor replay duplicated audit'; end if;
    delete from public.at_supervisor_scope where organization_id=org and user_id=supervisor;
    begin
        perform at_private.apply_attendance_sync(org,supervisor,other_employee,day,present,0,supervisor_operation);
        raise exception 'revoked scope replay accepted';
    exception when insufficient_privilege then null; end;
    insert into public.at_supervisor_scope values(org,supervisor,other_employee);
    update public.at_employees set active=false where organization_id=org and id=employee;
    begin
        perform at_private.apply_attendance_sync(org,supervisor,other_employee,day,present,0,supervisor_operation);
        raise exception 'inactive linked employee replay accepted';
    exception when insufficient_privilege then null; end;
    update public.at_employees set active=true where organization_id=org and id=employee;
    denied_operation := at_private.framed_digest(array['attendance-sync-v1',org::text,other_employee::text,to_char(day-1,'YYYY-MM-DD'),'0',present_digest]);
    begin
        perform at_private.apply_attendance_sync(org,supervisor,other_employee,day-1,present,0,denied_operation);
        raise exception 'supervisor past write accepted';
    exception when insufficient_privilege then null; end;
    begin
        delete from at_private.attendance_receipts where organization_id=org;
        raise exception 'receipt deleted';
    exception when check_violation then null; end;
end $$;
do $$
declare role_name text;
begin
    foreach role_name in array array['anon','authenticated','service_role'] loop
        if has_schema_privilege(role_name,'at_private','USAGE')
           or has_function_privilege(role_name,'at_private.apply_attendance_sync(uuid,uuid,uuid,date,uuid,bigint,text)','EXECUTE')
           or has_table_privilege(role_name,'at_private.attendance_receipts','SELECT') then
            raise exception 'pilot exposed to API role'; end if;
    end loop;
end $$;
rollback;
