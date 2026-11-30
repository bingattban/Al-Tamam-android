-- Disposable database only; run after schema_rollover_sync.sql.
begin;
do $$
declare
    org uuid:=gen_random_uuid(); actor uuid:=gen_random_uuid(); supervisor uuid:=gen_random_uuid();
    emp uuid:=gen_random_uuid(); ordinary uuid:=gen_random_uuid(); gap uuid:=gen_random_uuid();
    unknown_pending uuid:=gen_random_uuid(); permission_emp uuid:=gen_random_uuid();
    shift uuid:=gen_random_uuid(); present uuid:=gen_random_uuid(); absent uuid:=gen_random_uuid();
    leave_status uuid:=gen_random_uuid(); permission_status uuid:=gen_random_uuid(); pending uuid:=gen_random_uuid();
    grant_key uuid:=gen_random_uuid(); permit_key uuid:=gen_random_uuid();
    today date:=(clock_timestamp() at time zone 'Asia/Aden')::date;
    custom_emp uuid:=gen_random_uuid(); invalid_emp uuid:=gen_random_uuid(); missing_emp uuid:=gen_random_uuid();
    custom_status uuid:=gen_random_uuid(); invalid_status uuid:=gen_random_uuid(); missing_status uuid:=gen_random_uuid();
    d date; overlap_key uuid;
begin
    insert into auth.users(id) values(actor),(supervisor);
    insert into public.at_organizations(id,name) values(org,'rollover test');
    insert into public.at_shifts(organization_id,id,name) values(org,shift,'shift');
    insert into public.at_employees(organization_id,id,employee_code,full_name,rank,shift_id,joined_date)
        values(org,emp,'001','leave employee','rank',shift,today-30),
            (org,ordinary,'002','ordinary employee','rank',shift,today-30),
            (org,gap,'003','gap employee','rank',shift,today-30),
            (org,unknown_pending,'004','unknown pending','rank',shift,today-30),
            (org,permission_emp,'005','permission employee','rank',shift,today-30);
    insert into public.at_employee_history select e.organization_id,e.id,e.joined_date,1,e.employee_code,e.full_name,e.rank,e.shift_id
        from public.at_employees e where e.organization_id=org;
    insert into public.at_memberships(organization_id,user_id,role,linked_employee_id,active)
        values(org,actor,'super_admin',null,true),(org,supervisor,'supervisor',emp,true);
    insert into public.at_statuses(organization_id,id,code_key,name,symbol,color_hex)
        values(org,present,'present','present','P','#0000FF'),(org,absent,'absent','absent','A','#FF0000'),
            (org,leave_status,'leave','leave','L','#FFFF00'),(org,permission_status,'permission','permission','N','#00FF00'),
            (org,pending,'pending_confirm','pending','?','#000000');
    insert into public.at_status_history select s.organization_id,s.id,today-30,1,s.name,s.symbol,s.color_hex
        from public.at_statuses s where s.organization_id=org;
    for d in select distinct date_trunc('month',(today-n)::timestamp)::date from generate_series(0,20) x(n) loop
        insert into public.at_months values(org,d,case when d=date_trunc('month',today::timestamp)::date then 'OPEN'
            when today-(d+interval '1 month'-interval '1 day')::date<=9 then 'PRELIM_CLOSED' else 'LOCKED' end);
    end loop;
    insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date,created_by_user_id)
        values(org,grant_key,'leave','individual',today-3,today-2,actor),
            (org,permit_key,'permission','individual',today-1,today-1,actor);
    insert into public.at_leave_permission_members values(org,grant_key,emp),(org,permit_key,permission_emp);
    update public.at_leave_permission_grants set is_frozen=true where organization_id=org;
    -- Synthetic fixture evidence, created explicitly for these test grants.
    insert into at_private.grant_receipts values(org,grant_key);
    with evidence as (insert into public.at_audit_logs(organization_id,actor_user_id,action_name,target_employee_id)
        values(org,actor,'grant_sync',emp) returning id)
    insert into at_private.grant_receipt_members select org,grant_key,emp,id from evidence;
    insert into at_private.grant_receipts values(org,permit_key);
    with evidence as (insert into public.at_audit_logs(organization_id,actor_user_id,action_name,target_employee_id)
        values(org,actor,'grant_sync',permission_emp) returning id)
    insert into at_private.grant_receipt_members select org,permit_key,permission_emp,id from evidence;

    insert into public.at_attendance values(org,emp,today-3,leave_status,1),
        (org,ordinary,today-1,absent,3),(org,unknown_pending,today-1,pending,1),
        (org,permission_emp,today-1,permission_status,1);
    begin
        perform at_private.apply_rollover_sync(org,supervisor,emp,today-2);
        raise exception 'supervisor rollover accepted';
    exception when insufficient_privilege then null; end;
    begin
        perform at_private.apply_rollover_sync(org,actor,emp,today+1);
        raise exception 'future rollover accepted';
    exception when check_violation then null; end;
    begin
        perform at_private.apply_rollover_sync(org,actor,gap,today);
        raise exception 'missing previous accepted';
    exception when check_violation then null; end;
    begin
        perform at_private.apply_rollover_sync(org,actor,unknown_pending,today);
        raise exception 'unknown pending accepted';
    exception when check_violation then null; end;
    begin
        perform at_private.apply_rollover_sync(org,actor,gap,today-10);
        raise exception 'outside window accepted';
    exception when check_violation then null; end;
    -- An otherwise valid historical grant without a member audit cannot authorize this operation.
    begin
        alter table at_private.grant_receipt_members disable trigger at_grant_receipt_member_immutable;
        delete from at_private.grant_receipt_members where organization_id=org and grant_id=grant_key and employee_id=emp;
        perform at_private.apply_rollover_sync(org,actor,emp,today-2);
        raise exception 'unverified grant audit accepted';
    exception when check_violation then
        if sqlerrm <> 'covering grant audit not confirmed' then raise; end if;
    end;
    if not at_private.apply_rollover_sync(org,actor,emp,today-2) then raise exception 'covering grant not created'; end if;
    if not at_private.apply_rollover_sync(org,actor,emp,today-1) then raise exception 'leave end not created'; end if;
    -- Imported overlapping grant data must not extend an existing pending chain.
    begin
        insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date,created_by_user_id)
            values(org,gen_random_uuid(),'permission','individual',today-2,today-2,actor) returning id into overlap_key;
        insert into public.at_leave_permission_members values(org,overlap_key,emp);
        perform at_private.apply_rollover_sync(org,actor,emp,today);
        raise exception 'ambiguous historical pending grant accepted';
    exception when check_violation then
        if sqlerrm <> 'ambiguous historical pending grant' then raise; end if;
    end;
    if exists(select 1 from public.at_attendance a where a.organization_id=org and a.employee_id=emp and a.official_date=today)
        or exists(select 1 from at_private.rollover_provenance r where r.organization_id=org and r.employee_id=emp and r.official_date=today) then
        raise exception 'ambiguous historical rollover changed data'; end if;
    if not at_private.apply_rollover_sync(org,actor,emp,today) then raise exception 'pending continuation not created'; end if;
    if not exists(select 1 from at_private.rollover_provenance r where r.organization_id=org and r.employee_id=emp
        and r.official_date=today-2 and r.source_type='grant_auto' and r.status_id=leave_status and r.grant_id=grant_key)
        or (select count(*) from at_private.rollover_provenance r where r.organization_id=org and r.employee_id=emp
            and r.source_type='smart_pending' and r.status_id=pending and r.pending_origin_type='leave' and r.grant_id=grant_key)<>2 then
        raise exception 'incorrect leave provenance'; end if;
    if at_private.apply_rollover_sync(org,actor,emp,today) then raise exception 'duplicate rollover'; end if;
    -- A later correction is not overwritten; an inconsistent original revision fails.
    begin
        update public.at_attendance set status_id=present where organization_id=org and employee_id=emp and official_date=today;
        perform at_private.apply_rollover_sync(org,actor,emp,today);
        raise exception 'inconsistent rollover replay accepted';
    exception when check_violation then
        if sqlerrm <> 'rollover provenance inconsistent' then raise; end if;
    end;
    begin
        update public.at_attendance set status_id=present,revision=2 where organization_id=org and employee_id=emp and official_date=today;
        if at_private.apply_rollover_sync(org,actor,emp,today) or not exists(select 1 from public.at_attendance a
            where a.organization_id=org and a.employee_id=emp and a.official_date=today and a.revision=2 and a.status_id=present) then
            raise exception 'rollover replay rewrote later revision'; end if;
        raise exception 'rollback sentinel' using errcode='P0123';
    exception when sqlstate 'P0123' then null; end;
    -- A manual row without rollover provenance remains a no-op.
    if at_private.apply_rollover_sync(org,actor,ordinary,today-1) then raise exception 'manual anchor overwritten'; end if;
    -- Foreign employee audit IDs are valid foreign keys but not valid provenance.
    begin
        insert into public.at_attendance values(org,gap,today-1,absent,1);
        insert into at_private.rollover_provenance(organization_id,employee_id,official_date,status_id,revision,source_type,previous_revision,audit_id)
            select org,gap,today-1,absent,1,'auto_rollover',1,r.audit_id from at_private.rollover_provenance r
            where r.organization_id=org and r.employee_id=emp and r.official_date=today;
        perform at_private.apply_rollover_sync(org,actor,gap,today-1);
        raise exception 'wrong rollover audit accepted';
    exception when check_violation then
        if sqlerrm <> 'rollover provenance inconsistent' then raise; end if;
    end;
    -- Reject a pending predecessor with an audit for a different employee.
    begin
        insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date,created_by_user_id)
            values(org,gen_random_uuid(),'leave','individual',today-2,today-2,actor) returning id into overlap_key;
        insert into public.at_leave_permission_members values(org,overlap_key,unknown_pending);
        update public.at_leave_permission_grants set is_frozen=true where organization_id=org and id=overlap_key;
        insert into at_private.rollover_provenance(organization_id,employee_id,official_date,status_id,revision,source_type,grant_id,pending_origin_type,previous_revision,audit_id)
            select org,unknown_pending,today-1,pending,1,'smart_pending',overlap_key,'leave',1,r.audit_id
            from at_private.rollover_provenance r where r.organization_id=org and r.employee_id=emp and r.official_date=today;
        perform at_private.apply_rollover_sync(org,actor,unknown_pending,today);
        raise exception 'wrong predecessor audit accepted';
    exception when check_violation then
        if sqlerrm <> 'unknown pending origin' then raise; end if;
    end;
    if not at_private.apply_rollover_sync(org,actor,permission_emp,today) then raise exception 'permission end not created'; end if;
    if not exists(select 1 from at_private.rollover_provenance r where r.organization_id=org and r.employee_id=permission_emp
        and r.official_date=today and r.pending_origin_type='permission' and r.grant_id=permit_key) then
        raise exception 'incorrect permission provenance'; end if;
    begin
        perform at_private.apply_rollover_sync(org,actor,ordinary,today);
        raise exception 'rollback sentinel' using errcode='P0123';
    exception when sqlstate 'P0123' then null; end;
    if exists(select 1 from public.at_attendance a where a.organization_id=org and a.employee_id=ordinary and a.official_date=today)
        or exists(select 1 from public.at_audit_logs a where a.organization_id=org and a.target_employee_id=ordinary)
        or exists(select 1 from at_private.rollover_provenance r where r.organization_id=org and r.employee_id=ordinary) then
        raise exception 'rollover rollback failed'; end if;
    if not at_private.apply_rollover_sync(org,actor,ordinary,today) then raise exception 'ordinary carry not created'; end if;
    if not exists(select 1 from at_private.rollover_provenance r where r.organization_id=org and r.employee_id=ordinary
        and r.official_date=today and r.source_type='auto_rollover' and r.status_id=absent and r.previous_revision=3) then
        raise exception 'incorrect ordinary provenance'; end if;
    begin
        perform at_private.apply_rollover_sync(org,actor,ordinary,today-2);
        raise exception 'downstream gap accepted';
    exception when check_violation then null; end;
    if (select count(*) from public.at_audit_logs a where a.organization_id=org and a.action_name='rollover_sync')<>5 then raise exception 'duplicate rollover audit'; end if;
    begin
        update at_private.rollover_provenance set previous_revision=99 where organization_id=org and employee_id=ordinary;
        raise exception 'rollover provenance mutated';
    exception when check_violation then null; end;
    -- An archived custom state remains a valid historical carry-forward, never a new selection.
    insert into public.at_employees(organization_id,id,employee_code,full_name,rank,shift_id,joined_date)
        values(org,custom_emp,'006','custom employee','rank',shift,today-30),
            (org,invalid_emp,'007','invalid custom employee','rank',shift,today-30),
            (org,missing_emp,'008','missing history employee','rank',shift,today-30);
    insert into public.at_employee_history select e.organization_id,e.id,e.joined_date,1,e.employee_code,e.full_name,e.rank,e.shift_id
        from public.at_employees e where e.organization_id=org and e.id in (custom_emp,invalid_emp,missing_emp);
    insert into public.at_statuses(organization_id,id,code_key,name,symbol,color_hex,archived)
        values(org,custom_status,'custom_'||left(custom_status::text,8),'custom','C','#123456',true),
            (org,invalid_status,'custom_invalid','invalid','I','#123456',false),
            (org,missing_status,'custom_'||left(missing_status::text,8),'missing','M','#123456',false);
    insert into public.at_status_history select s.organization_id,s.id,
        case when s.id=missing_status then today else today-30 end,1,s.name,s.symbol,s.color_hex
        from public.at_statuses s where s.organization_id=org and s.id in (custom_status,invalid_status,missing_status);
    insert into public.at_attendance values(org,custom_emp,today-2,custom_status,2),
        (org,invalid_emp,today-1,invalid_status,1),(org,missing_emp,today-1,missing_status,1);
    if not at_private.apply_rollover_sync(org,actor,custom_emp,today-1)
        or not at_private.apply_rollover_sync(org,actor,custom_emp,today) then
        raise exception 'archived custom carry failed'; end if;
    if (select count(*) from at_private.rollover_provenance r where r.organization_id=org and r.employee_id=custom_emp
        and r.status_id=custom_status and r.source_type='auto_rollover')<>2 then raise exception 'custom provenance missing'; end if;
    begin
        perform at_private.apply_rollover_sync(org,actor,invalid_emp,today);
        raise exception 'invalid custom code accepted';
    exception when check_violation then null; end;
    begin
        perform at_private.apply_rollover_sync(org,actor,missing_emp,today);
        raise exception 'missing custom history accepted';
    exception when check_violation then null; end;
    if exists(select 1 from public.at_attendance a where a.organization_id=org and a.employee_id in (invalid_emp,missing_emp)
        and a.official_date=today) then raise exception 'rejected custom row persisted'; end if;
    update public.at_memberships set active=false where organization_id=org and user_id=actor;
    begin
        perform at_private.apply_rollover_sync(org,actor,emp,today);
        raise exception 'disabled actor replay accepted';
    exception when insufficient_privilege then null; end;
    if has_function_privilege('authenticated','at_private.apply_rollover_sync(uuid,uuid,uuid,date)','EXECUTE')
        or has_function_privilege('anon','at_private.apply_rollover_sync(uuid,uuid,uuid,date)','EXECUTE')
        or has_function_privilege('service_role','at_private.apply_rollover_sync(uuid,uuid,uuid,date)','EXECUTE') then
        raise exception 'rollover function exposed'; end if;
end;
$$;
rollback;
