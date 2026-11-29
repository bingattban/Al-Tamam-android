-- Disposable database only; run after schema_correction_sync.sql.
begin;
do $$
declare
    org uuid := gen_random_uuid(); root_actor uuid := gen_random_uuid(); admin_actor uuid := gen_random_uuid();
    supervisor_actor uuid := gen_random_uuid(); employee uuid := gen_random_uuid(); shift uuid := gen_random_uuid();
    present uuid := gen_random_uuid(); absent uuid := gen_random_uuid(); leave_status uuid := gen_random_uuid();
    grant_key uuid := gen_random_uuid(); op uuid := gen_random_uuid(); historic_op uuid := gen_random_uuid();
    today date := (clock_timestamp() at time zone 'Asia/Aden')::date;
    old_day date := (date_trunc('month',today::timestamp)::date - interval '2 months')::date + 2;
    result at_private.correction_receipts%rowtype;
    overlapping_key uuid := gen_random_uuid();
begin
    insert into auth.users(id) values(root_actor),(admin_actor),(supervisor_actor);
    insert into public.at_organizations(id,name) values(org,'correction test');
    insert into public.at_shifts(organization_id,id,name) values(org,shift,'test shift');
    insert into public.at_employees(organization_id,id,employee_code,full_name,rank,shift_id,joined_date)
        values(org,employee,'001','test employee','test',shift,old_day-1);
    insert into public.at_employee_history values(org,employee,old_day-1,1,'001','test employee','test',shift);
    insert into public.at_memberships(organization_id,user_id,role,linked_employee_id,active)
        values(org,root_actor,'super_admin',null,true),(org,admin_actor,'admin',null,true),(org,supervisor_actor,'supervisor',employee,true);
    insert into public.at_statuses(organization_id,id,code_key,name,symbol,color_hex)
        values(org,present,'present','present','P','#0000FF'),(org,absent,'absent','absent','A','#FF0000'),
            (org,leave_status,'leave','leave','L','#FFFF00');
    insert into public.at_status_history values(org,present,old_day-1,1,'present','P','#0000FF'),
        (org,absent,old_day-1,1,'absent','A','#FF0000'),(org,leave_status,old_day-1,1,'leave','L','#FFFF00');
    insert into public.at_months values(org,date_trunc('month',today::timestamp)::date,'OPEN'),
        (org,date_trunc('month',old_day::timestamp)::date,'LOCKED');
    insert into public.at_attendance values(org,employee,today,present,1),
        (org,employee,old_day,present,1),(org,employee,old_day+1,leave_status,1),
        (org,employee,old_day+3,present,1);
    insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date,created_by_user_id)
        values(org,grant_key,'leave','individual',old_day+1,old_day+1,root_actor);
    insert into public.at_leave_permission_members values(org,grant_key,employee);
    update public.at_leave_permission_grants set is_frozen=true where organization_id=org and id=grant_key;
    -- Synthetic fixture evidence, created explicitly for these test grants.
    insert into at_private.grant_receipts values(org,grant_key);
    with evidence as (insert into public.at_audit_logs(organization_id,actor_user_id,action_name,target_employee_id)
        values(org,root_actor,'grant_sync',employee) returning id)
    insert into at_private.grant_receipt_members select org,grant_key,employee,id from evidence;

    begin
        perform at_private.apply_correction_sync(org,supervisor_actor,op,employee,today,today,present,absent,1,false,'',null,null);
        raise exception 'supervisor correction accepted';
    exception when insufficient_privilege then null; end;
    begin
        perform at_private.apply_correction_sync(org,admin_actor,op,employee,old_day,today,present,absent,1,true,'reason',grant_key,1);
        raise exception 'admin exceptional correction accepted';
    exception when insufficient_privilege then null; end;
    begin
        perform at_private.apply_correction_sync(org,root_actor,op,employee,old_day,today,present,absent,1,true,E' \t\n',grant_key,1);
        raise exception 'blank exceptional reason accepted';
    exception when invalid_parameter_value then null; end;
    begin
        perform at_private.apply_correction_sync(org,root_actor,op,employee,old_day,today,present,absent,1,false,'reason',grant_key,1);
        raise exception 'ordinary locked correction accepted';
    exception when check_violation then null; end;
    begin
        perform at_private.apply_correction_sync(org,root_actor,op,employee,old_day+3,today,present,absent,1,true,'reason',null,null);
        raise exception 'unproven downstream accepted';
    exception when check_violation then null; end;
    begin
        perform at_private.apply_correction_sync(org,root_actor,op,employee,old_day,today,present,absent,1,true,'reason',grant_key,2);
        raise exception 'stale anchor accepted';
    exception when check_violation then null; end;
    begin
        perform at_private.apply_correction_sync(org,admin_actor,op,employee,today,today-1,present,absent,1,false,'',null,null);
        raise exception 'expired preview accepted';
    exception when serialization_failure then null; end;
    begin
        perform at_private.apply_correction_sync(org,admin_actor,op,employee,today,today,present,absent,2,false,'',null,null);
        raise exception 'stale correction accepted';
    exception when serialization_failure then null; end;
    begin
        perform at_private.apply_correction_sync(org,admin_actor,op,employee,today,today,present,absent,1,false,'',null,null);
        raise exception 'rollback sentinel' using errcode='P0123';
    exception when sqlstate 'P0123' then null; end;
    if exists (select 1 from at_private.correction_receipts where organization_id=org)
        or exists (select 1 from public.at_audit_logs where organization_id=org and action_name in ('correction_sync','exceptional_correction_sync'))
        or (select revision from public.at_attendance where organization_id=org and employee_id=employee and official_date=today) <> 1 then
        raise exception 'correction rollback failed'; end if;
    result := at_private.apply_correction_sync(org,admin_actor,op,employee,today,today,present,absent,1,false,'reviewed',null,null);
    if result.revision <> 2 or result.old_status_id <> present or result.reason <> 'reviewed' then raise exception 'incorrect correction receipt'; end if;
    result := at_private.apply_correction_sync(org,admin_actor,op,employee,today,today,present,absent,1,false,'reviewed',null,null);
    if (select count(*) from public.at_audit_logs where organization_id=org and action_name in ('correction_sync','exceptional_correction_sync')) <> 1 then raise exception 'duplicate correction audit'; end if;
    begin
        perform at_private.apply_correction_sync(org,admin_actor,op,employee,today,today,present,absent,1,false,'changed',null,null);
        raise exception 'changed correction replay accepted';
    exception when check_violation then null; end;
    -- Corrupt current state inside a reversible subtransaction; receipt must fail closed.
    begin
        update public.at_attendance set revision=1 where organization_id=org and employee_id=employee and official_date=today;
        perform at_private.apply_correction_sync(org,admin_actor,op,employee,today,today,present,absent,1,false,'reviewed',null,null);
        raise exception 'rewound receipt accepted';
    exception when check_violation then
        if sqlerrm <> 'correction receipt inconsistent' then raise; end if;
    end;
    begin
        update public.at_attendance set status_id=present where organization_id=org and employee_id=employee and official_date=today;
        perform at_private.apply_correction_sync(org,admin_actor,op,employee,today,today,present,absent,1,false,'reviewed',null,null);
        raise exception 'same revision inconsistent receipt accepted';
    exception when check_violation then
        if sqlerrm <> 'correction receipt inconsistent' then raise; end if;
    end;
    begin
        update public.at_attendance set revision=3,status_id=present where organization_id=org and employee_id=employee and official_date=today;
        perform at_private.apply_correction_sync(org,admin_actor,op,employee,today,today,present,absent,1,false,'reviewed',null,null);
        if not exists(select 1 from public.at_attendance where organization_id=org and employee_id=employee and official_date=today and revision=3 and status_id=present) then
            raise exception 'replay rewrote later revision'; end if;
        raise exception 'restore later revision fixture' using errcode='P0141';
    exception when sqlstate 'P0141' then null; end;
    -- Legacy/imported overlapping grants make a downstream anchor ambiguous.
    -- Keep the overlap isolated in a subtransaction so the original valid fixture remains intact.
    begin
        insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date,created_by_user_id)
            values(org,overlapping_key,'leave','individual',old_day+1,old_day+1,root_actor);
        insert into public.at_leave_permission_members values(org,overlapping_key,employee);
        update public.at_leave_permission_grants set is_frozen=true where organization_id=org and id=overlapping_key;
        begin
            perform at_private.apply_correction_sync(org,root_actor,historic_op,employee,old_day,today,present,absent,1,true,'historic reason',grant_key,1);
            raise exception 'ambiguous correction anchor accepted';
        exception when check_violation then null; end;
        if exists(select 1 from at_private.correction_receipts where organization_id=org and operation_id=historic_op)
            or (select revision from public.at_attendance where organization_id=org and employee_id=employee and official_date=old_day) <> 1
            or (select count(*) from public.at_audit_logs where organization_id=org and action_name in ('correction_sync','exceptional_correction_sync')) <> 1 then
            raise exception 'ambiguous correction changed data'; end if;
        raise exception 'remove isolated overlap' using errcode='P0124';
    exception when sqlstate 'P0124' then null; end;
    -- An otherwise valid historical grant without a member audit cannot authorize this operation.
    begin
        alter table at_private.grant_receipt_members disable trigger at_grant_receipt_member_immutable;
        delete from at_private.grant_receipt_members where organization_id=org and grant_id=grant_key and employee_id=employee;
        perform at_private.apply_correction_sync(org,root_actor,historic_op,employee,old_day,today,present,absent,1,true,'historic reason',grant_key,1);
        raise exception 'unverified grant audit accepted';
    exception when check_violation then
        if sqlerrm <> 'downstream recalculation requires review' then raise; end if;
    end;
    result := at_private.apply_correction_sync(org,root_actor,historic_op,employee,old_day,today,present,absent,1,true,'historic reason',grant_key,1);
    if not result.exceptional or result.revision <> 2 or result.anchor_grant_id <> grant_key then raise exception 'incorrect exceptional receipt'; end if;
    if (select state from public.at_months where organization_id=org and month_start=date_trunc('month',old_day::timestamp)::date) <> 'LOCKED'
        or (select revision from public.at_attendance where organization_id=org and employee_id=employee and official_date=old_day+1) <> 1 then
        raise exception 'locked month or grant altered'; end if;
    begin
        update at_private.correction_receipts set reason='tampered' where organization_id=org and operation_id=historic_op;
        raise exception 'correction receipt mutated';
    exception when check_violation then null; end;
    update public.at_memberships set active=false where organization_id=org and user_id=admin_actor;
    begin
        perform at_private.apply_correction_sync(org,admin_actor,op,employee,today,today,present,absent,1,false,'reviewed',null,null);
        raise exception 'disabled actor replay accepted';
    exception when insufficient_privilege then null; end;
    if has_function_privilege('authenticated','at_private.apply_correction_sync(uuid,uuid,uuid,uuid,date,date,uuid,uuid,bigint,boolean,text,uuid,bigint)','EXECUTE')
        or has_function_privilege('anon','at_private.apply_correction_sync(uuid,uuid,uuid,uuid,date,date,uuid,uuid,bigint,boolean,text,uuid,bigint)','EXECUTE')
        or has_function_privilege('service_role','at_private.apply_correction_sync(uuid,uuid,uuid,uuid,date,date,uuid,uuid,bigint,boolean,text,uuid,bigint)','EXECUTE') then
        raise exception 'correction function exposed'; end if;
end;
$$;
rollback;
