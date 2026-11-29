-- Disposable database only; run after schema_pending_resolution.sql.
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
    d date;
    boundary_grant uuid:=gen_random_uuid(); manual_operation text; overlap_key uuid; second_overlap uuid;
    op uuid:=gen_random_uuid(); receipt at_private.pending_resolution_receipts%rowtype;
    boundary_kind text; boundary_valid boolean; boundary_audit uuid;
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
    perform at_private.apply_rollover_sync(org,actor,emp,today-2);
    perform at_private.apply_rollover_sync(org,actor,emp,today-1);
    perform at_private.apply_rollover_sync(org,actor,emp,today);
    perform at_private.apply_rollover_sync(org,actor,permission_emp,today);
    -- A same-organization audit foreign key does not prove the employee or action.
    -- Use a reversible fixture, never modify existing immutable references.
    for d in select today-1 union all select today loop
        begin
            insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date,created_by_user_id)
                values(org,gen_random_uuid(),'leave','individual',today-2,today-2,actor) returning id into overlap_key;
            insert into public.at_leave_permission_members values(org,overlap_key,gap);
            update public.at_leave_permission_grants set is_frozen=true where organization_id=org and id=overlap_key;
            -- Synthetic fixture evidence, created explicitly for these test grants.
            insert into at_private.grant_receipts values(org,overlap_key);
            with evidence as (insert into public.at_audit_logs(organization_id,actor_user_id,action_name,target_employee_id)
                values(org,actor,'grant_sync',gap) returning id)
            insert into at_private.grant_receipt_members select org,overlap_key,gap,id from evidence;

            insert into public.at_attendance values(org,gap,today-2,leave_status,1),
                (org,gap,today-1,pending,1),(org,gap,today,pending,1);
            insert into at_private.rollover_provenance(organization_id,employee_id,official_date,status_id,revision,source_type,grant_id,pending_origin_type,previous_revision,audit_id)
                select org,gap,x.day,pending,1,'smart_pending',overlap_key,'leave',1,r.audit_id
                from (values(today-1),(today)) x(day) cross join at_private.rollover_provenance r
                where r.organization_id=org and r.employee_id=emp and r.official_date=today;
            perform at_private.resolve_pending_sync(org,actor,gen_random_uuid(),gap,d,today,today,pending,present,overlap_key,null,'review');
            raise exception 'wrong pending provenance audit accepted';
        exception when check_violation or serialization_failure then
            if (d=today and sqlerrm <> 'pending predecessor not proven')
                or (d=today-1 and sqlerrm <> 'pending chain changed or incomplete') then raise; end if;
        end;
    end loop;
    -- An otherwise valid historical grant without a member audit cannot authorize this operation.
    begin
        alter table at_private.grant_receipt_members disable trigger at_grant_receipt_member_immutable;
        delete from at_private.grant_receipt_members where organization_id=org and grant_id=grant_key and employee_id=emp;
        perform at_private.resolve_pending_sync(org,actor,gen_random_uuid(),emp,today-1,today,today,pending,present,grant_key,null,'review');
        raise exception 'unverified grant audit accepted';
    exception when check_violation then
        if sqlerrm <> 'pending origin audit not confirmed' then raise; end if;
    end;
    begin
        perform at_private.resolve_pending_sync(org,supervisor,op,emp,today-1,today,today,pending,present,grant_key,null,'review');
        raise exception 'supervisor resolution accepted';
    exception when insufficient_privilege then null; end;
    begin
        perform at_private.resolve_pending_sync(org,actor,op,emp,today-1,today,today,pending,present,permit_key,null,'review');
        raise exception 'wrong origin accepted';
    exception when check_violation then null; end;
    begin
        perform at_private.resolve_pending_sync(org,actor,op,emp,today-1,today-1,today,pending,present,grant_key,1,'review');
        raise exception 'automatic boundary accepted';
    exception when check_violation then null; end;
    begin
        perform at_private.resolve_pending_sync(org,actor,op,emp,today-1,today,today-1,pending,present,grant_key,null,'review');
        raise exception 'future preview range accepted';
    exception when invalid_parameter_value then null; end;
    begin
        update public.at_attendance set revision=2 where organization_id=org and employee_id=emp and official_date=today;
        perform at_private.resolve_pending_sync(org,actor,op,emp,today-1,today,today,pending,present,grant_key,null,'review');
        raise exception 'stale pending chain accepted';
    exception when serialization_failure then null; end;
    begin
        insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date,created_by_user_id)
            values(org,gen_random_uuid(),'permission','individual',today-2,today-2,actor) returning id into overlap_key;
        insert into public.at_leave_permission_members values(org,overlap_key,emp);
        perform at_private.resolve_pending_sync(org,actor,op,emp,today-1,today,today,pending,present,grant_key,null,'review');
        raise exception 'ambiguous pending origin accepted';
    exception when check_violation then
        if sqlerrm <> 'ambiguous pending origin grant' then raise; end if;
    end;
    begin
        perform at_private.resolve_pending_sync(org,actor,op,emp,today-1,today,today,pending,present,grant_key,null,'review');
        raise exception 'rollback sentinel' using errcode='P0123';
    exception when sqlstate 'P0123' then null; end;
    if (select count(*) from public.at_attendance a where a.organization_id=org and a.employee_id=emp
        and a.official_date between today-1 and today and a.status_id=pending and a.revision=1)<>2
        or exists(select 1 from at_private.pending_resolution_receipts r where r.organization_id=org)
        or exists(select 1 from public.at_audit_logs a where a.organization_id=org and a.action_name='pending_resolution_sync') then
        raise exception 'pending resolution rollback failed'; end if;
    select r.* into receipt from at_private.resolve_pending_sync(org,actor,op,emp,today-1,today,today,pending,present,grant_key,null,'review') r;
    if receipt.operation_id is distinct from op or (select count(*) from public.at_attendance a where a.organization_id=org
        and a.employee_id=emp and a.official_date between today-1 and today and a.status_id=present and a.revision=2)<>2
        or (select count(*) from public.at_attendance a where a.organization_id=org and a.employee_id=emp
        and a.official_date between today-3 and today-2 and a.status_id=leave_status and a.revision=1)<>2 then
        raise exception 'pending resolution wrong rows'; end if;
    if (select count(*) from at_private.rollover_provenance r where r.organization_id=org and r.employee_id=emp and r.source_type='smart_pending')<>2 then
        raise exception 'pending original provenance lost'; end if;
    perform at_private.resolve_pending_sync(org,actor,op,emp,today-1,today,today,pending,present,grant_key,null,'review');
    if (select count(*) from public.at_audit_logs a where a.organization_id=org and a.action_name='pending_resolution_sync')<>1 then
        raise exception 'duplicate pending resolution audit'; end if;
    begin
        perform at_private.resolve_pending_sync(org,actor,op,emp,today-1,today,today,pending,absent,grant_key,null,'review');
        raise exception 'changed pending replay accepted';
    exception when check_violation then null; end;
    begin
        update at_private.pending_resolution_receipts set reason='changed' where organization_id=org and operation_id=op;
        raise exception 'pending receipt mutated';
    exception when check_violation then null; end;
    -- Corrupt current state inside a reversible subtransaction; receipt must fail closed.
    begin
        update public.at_attendance set revision=1 where organization_id=org and employee_id=emp and official_date=today;
        perform at_private.resolve_pending_sync(org,actor,op,emp,today-1,today,today,pending,present,grant_key,null,'review');
        raise exception 'rewound receipt accepted';
    exception when check_violation then
        if sqlerrm <> 'pending receipt inconsistent' then raise; end if;
    end;
    begin
        update public.at_attendance set status_id=absent where organization_id=org and employee_id=emp and official_date=today;
        perform at_private.resolve_pending_sync(org,actor,op,emp,today-1,today,today,pending,present,grant_key,null,'review');
        raise exception 'same revision inconsistent receipt accepted';
    exception when check_violation then
        if sqlerrm <> 'pending receipt inconsistent' then raise; end if;
    end;
    begin
        update public.at_attendance set revision=3,status_id=absent where organization_id=org and employee_id=emp and official_date=today;
        perform at_private.resolve_pending_sync(org,actor,op,emp,today-1,today,today,pending,present,grant_key,null,'review');
        if not exists(select 1 from public.at_attendance where organization_id=org and employee_id=emp and official_date=today and revision=3 and status_id=absent) then
            raise exception 'replay rewrote later revision'; end if;
        raise exception 'restore later revision fixture' using errcode='P0141';
    exception when sqlstate 'P0141' then null; end;
    -- Independent permission chain can be resolved without touching the leave chain.
    perform at_private.resolve_pending_sync(org,actor,gen_random_uuid(),permission_emp,today,today,today,pending,absent,permit_key,null,'review');
    if not exists(select 1 from public.at_attendance a where a.organization_id=org and a.employee_id=permission_emp
        and a.official_date=today and a.status_id=absent and a.revision=2) then raise exception 'permission resolution failed'; end if;
    -- A genuine manual receipt is an independent boundary: resolve only the preceding pending day.
    insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date,created_by_user_id)
        values(org,boundary_grant,'leave','individual',today-2,today-2,actor);
    insert into public.at_leave_permission_members values(org,boundary_grant,gap);
    update public.at_leave_permission_grants set is_frozen=true where organization_id=org and id=boundary_grant;
    -- Synthetic fixture evidence, created explicitly for these test grants.
    insert into at_private.grant_receipts values(org,boundary_grant);
    with evidence as (insert into public.at_audit_logs(organization_id,actor_user_id,action_name,target_employee_id)
        values(org,actor,'grant_sync',gap) returning id)
    insert into at_private.grant_receipt_members select org,boundary_grant,gap,id from evidence;

    insert into public.at_attendance values(org,gap,today-2,leave_status,1);
    perform at_private.apply_rollover_sync(org,actor,gap,today-1);
    manual_operation:=at_private.framed_digest(array['attendance-sync-v1',org::text,gap::text,to_char(today,'YYYY-MM-DD'),'0',
        at_private.framed_digest(array['attendance-status-v1',absent::text])]);
    perform at_private.apply_attendance_sync(org,actor,gap,today,absent,0,manual_operation);
    begin
        perform at_private.resolve_pending_sync(org,actor,gen_random_uuid(),gap,today-1,today-1,today,pending,present,boundary_grant,2,'review');
        raise exception 'stale manual boundary accepted';
    exception when check_violation then null; end;
    begin
        update public.at_months set state='LOCKED' where organization_id=org and month_start=date_trunc('month',(today-1)::timestamp)::date;
        perform at_private.resolve_pending_sync(org,actor,gen_random_uuid(),gap,today-1,today-1,today,pending,present,boundary_grant,1,'review');
        raise exception 'locked pending month accepted';
    exception when check_violation then null; end;
    begin
        insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date,created_by_user_id)
            values(org,gen_random_uuid(),'leave','individual',today,today,actor) returning id into overlap_key;
        insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date,created_by_user_id)
            values(org,gen_random_uuid(),'permission','individual',today,today,actor) returning id into second_overlap;
        insert into public.at_leave_permission_members values(org,overlap_key,gap),(org,second_overlap,gap);
        perform at_private.resolve_pending_sync(org,actor,gen_random_uuid(),gap,today-1,today-1,today,pending,present,boundary_grant,1,'review');
        raise exception 'ambiguous pending boundary accepted';
    exception when check_violation then
        if sqlerrm <> 'pending boundary not confirmed' then raise; end if;
    end;
    -- Exercise receipt-based independent boundaries at revision 2. Synthetic receipts
    -- isolate the audit predicate; each fixture (including successful writes) rolls back.
    for boundary_kind in select unnest(array['correction_sync','exceptional_correction_sync','pending_resolution_sync']) loop
        for boundary_valid in select unnest(array[false,true]) loop
            begin
                update public.at_attendance set revision=2 where organization_id=org and employee_id=gap and official_date=today;
                insert into public.at_audit_logs(organization_id,actor_user_id,action_name,target_employee_id)
                    values(org,actor,boundary_kind,case when boundary_valid then gap else emp end) returning id into boundary_audit;
                if boundary_kind='pending_resolution_sync' then
                    insert into at_private.pending_resolution_receipts(organization_id,operation_id,actor_user_id,employee_id,
                        first_date,through_date,reviewed_today,pending_status_id,new_status_id,origin_grant_id,boundary_revision,reason,audit_id)
                        values(org,gen_random_uuid(),actor,gap,today,today,today,pending,absent,boundary_grant,null,'fixture',boundary_audit);
                else
                    insert into at_private.correction_receipts(organization_id,operation_id,actor_user_id,employee_id,
                        official_date,reviewed_today,old_status_id,new_status_id,expected_revision,revision,exceptional,reason,audit_id)
                        values(org,gen_random_uuid(),actor,gap,today,today,present,absent,1,2,
                            boundary_kind='exceptional_correction_sync','fixture',boundary_audit);
                end if;
                perform at_private.resolve_pending_sync(org,actor,gen_random_uuid(),gap,today-1,today-1,today,pending,present,boundary_grant,2,'review');
                if not boundary_valid then raise exception 'wrong receipt boundary audit accepted'; end if;
                if not exists(select 1 from public.at_attendance where organization_id=org and employee_id=gap
                    and official_date=today and status_id=absent and revision=2) then raise exception 'receipt boundary rewritten'; end if;
                raise exception 'restore boundary fixture' using errcode='P0145';
            exception when check_violation then
                if boundary_valid or sqlerrm<>'pending boundary not confirmed' then raise; end if;
            when sqlstate 'P0145' then null;
            end;
        end loop;
    end loop;
    perform at_private.resolve_pending_sync(org,actor,gen_random_uuid(),gap,today-1,today-1,today,pending,present,boundary_grant,1,'review');
    if not exists(select 1 from public.at_attendance a where a.organization_id=org and a.employee_id=gap
        and a.official_date=today and a.status_id=absent and a.revision=1)
        or not exists(select 1 from public.at_attendance a where a.organization_id=org and a.employee_id=gap
        and a.official_date=today-1 and a.status_id=present and a.revision=2) then
        raise exception 'manual boundary not preserved'; end if;
    update public.at_memberships set active=false where organization_id=org and user_id=actor;
    begin
        perform at_private.resolve_pending_sync(org,actor,op,emp,today-1,today,today,pending,present,grant_key,null,'review');
        raise exception 'disabled actor replay accepted';
    exception when insufficient_privilege then null; end;
    if has_function_privilege('authenticated','at_private.resolve_pending_sync(uuid,uuid,uuid,uuid,date,date,date,uuid,uuid,uuid,bigint,text)','EXECUTE')
        or has_function_privilege('anon','at_private.resolve_pending_sync(uuid,uuid,uuid,uuid,date,date,date,uuid,uuid,uuid,bigint,text)','EXECUTE')
        or has_function_privilege('service_role','at_private.resolve_pending_sync(uuid,uuid,uuid,uuid,date,date,date,uuid,uuid,uuid,bigint,text)','EXECUTE') then
        raise exception 'pending resolution function exposed'; end if;
end;
$$;
rollback;
