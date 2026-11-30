-- Run after schema_grant_sync.sql in a disposable database. All fixtures roll back.
begin;
do $$
declare
    org uuid := gen_random_uuid(); actor uuid := gen_random_uuid(); disabled uuid := gen_random_uuid();
    shift uuid := gen_random_uuid(); emp uuid := gen_random_uuid(); emp2 uuid := gen_random_uuid();
    leave_status uuid := gen_random_uuid(); permission_status uuid := gen_random_uuid();
    gid uuid := gen_random_uuid(); other_gid uuid := gen_random_uuid();
    d date := (clock_timestamp() at time zone 'Asia/Aden')::date + 1;
begin
    insert into auth.users(id) values(actor),(disabled);
    insert into public.at_organizations(id,name) values(org,'grant test');
    insert into public.at_shifts(organization_id,id,name) values(org,shift,'test shift');
    insert into public.at_employees(organization_id,id,employee_code,full_name,rank,shift_id,joined_date)
        values(org,emp,'1','test member','test',shift,d-10),(org,emp2,'2','test member two','test',shift,d-10);
    insert into public.at_employee_history(organization_id,employee_id,effective_date,revision,employee_code,full_name,rank,shift_id)
        select organization_id,id,d-10,1,employee_code,full_name,rank,shift_id from public.at_employees where organization_id=org;
    insert into public.at_memberships(organization_id,user_id,role,active) values(org,actor,'super_admin',true),(org,disabled,'admin',false);
    insert into public.at_statuses(organization_id,id,code_key,name,symbol,color_hex)
        values(org,leave_status,'leave','leave','L','#FFFF00'),(org,permission_status,'permission','permission','P','#00FF00');
    insert into public.at_status_history(organization_id,status_id,effective_date,revision,name,symbol,color_hex)
        select organization_id,id,d-10,1,name,symbol,color_hex from public.at_statuses where organization_id=org;
    insert into public.at_months(organization_id,month_start,state)
        select distinct org,date_trunc('month',(d+n)::timestamp)::date,'OPEN' from generate_series(0,4) s(n);
    begin
        perform at_private.apply_grant_sync(org,disabled,gid,'leave',null,array[emp],d,d,'');
        raise exception 'disabled grant actor accepted';
    exception when insufficient_privilege then null; end;
    begin
        perform at_private.apply_grant_sync(org,actor,gid,'leave',shift,array[emp],d,d,'');
        raise exception 'incomplete shift roster accepted';
    exception when check_violation then null; end;
    if at_private.apply_grant_sync(org,actor,gid,'leave',shift,array[emp,emp2],d,d+1,'test') <> gid then
        raise exception 'incorrect grant id'; end if;
    perform at_private.apply_grant_sync(org,actor,gid,'leave',shift,array[emp2,emp],d,d+1,'test');
    if (select count(*) from public.at_attendance where organization_id=org) <> 4
        or (select count(*) from public.at_audit_logs where organization_id=org) <> 2
        or (select count(*) from at_private.grant_receipts where organization_id=org) <> 1
        or not exists(select 1 from public.at_leave_permission_grants where organization_id=org and id=gid and is_frozen)
        then raise exception 'grant replay or atomic write incorrect'; end if;
    if (select count(*) from at_private.grant_receipt_members rm join public.at_audit_logs l
        on l.organization_id=rm.organization_id and l.id=rm.audit_id
        where rm.organization_id=org and rm.grant_id=gid and l.target_employee_id=rm.employee_id
          and l.actor_user_id=actor and l.action_name='grant_sync') <> 2 then
        raise exception 'grant audit links missing'; end if;
    if not at_private.has_grant_member_audit(org,gid,emp)
        or not at_private.has_grant_member_audit(org,gid,emp2)
        or at_private.has_grant_member_audit(org,gid,gen_random_uuid()) then
        raise exception 'grant member audit verification incorrect'; end if;

    begin
        alter table at_private.grant_receipt_members disable trigger at_grant_receipt_member_immutable;
        delete from at_private.grant_receipt_members where organization_id=org and grant_id=gid and employee_id=emp2;
        perform at_private.apply_grant_sync(org,actor,gid,'leave',shift,array[emp,emp2],d,d+1,'test');
        raise exception 'missing grant audit link accepted';
    exception when check_violation then
        if sqlerrm <> 'grant receipt audit inconsistent' then raise; end if;
    end;
    begin
        alter table public.at_audit_logs disable trigger at_audit_immutable;
        update public.at_audit_logs set target_employee_id=emp where organization_id=org and target_employee_id=emp2;
        perform at_private.apply_grant_sync(org,actor,gid,'leave',shift,array[emp,emp2],d,d+1,'test');
        raise exception 'wrong grant audit target accepted';
    exception when check_violation then
        if sqlerrm <> 'grant receipt audit inconsistent' then raise; end if;
    end;
    begin
        update at_private.grant_receipt_members set audit_id=audit_id where organization_id=org and grant_id=gid;
        raise exception 'grant audit link update accepted';
    exception when check_violation then null; end;
    begin
        delete from public.at_attendance where organization_id=org and employee_id=emp2 and official_date=d+1;
        perform at_private.apply_grant_sync(org,actor,gid,'leave',shift,array[emp,emp2],d,d+1,'test');
        raise exception 'missing grant day accepted';
    exception when check_violation then
        if sqlerrm <> 'grant receipt inconsistent' then raise; end if;
    end;
    begin
        update public.at_attendance set status_id=permission_status where organization_id=org and employee_id=emp2 and official_date=d+1;
        perform at_private.apply_grant_sync(org,actor,gid,'leave',shift,array[emp,emp2],d,d+1,'test');
        raise exception 'inconsistent grant replay accepted';
    exception when check_violation then
        if sqlerrm <> 'grant receipt inconsistent' then raise; end if;
    end;
    begin
        update public.at_attendance set status_id=permission_status,revision=2 where organization_id=org and employee_id=emp2 and official_date=d+1;
        perform at_private.apply_grant_sync(org,actor,gid,'leave',shift,array[emp,emp2],d,d+1,'test');
        if not exists(select 1 from public.at_attendance where organization_id=org and employee_id=emp2 and official_date=d+1
            and revision=2 and status_id=permission_status) or (select count(*) from public.at_audit_logs where organization_id=org)<>2 then
            raise exception 'grant replay rewrote later revision'; end if;
        raise exception 'rollback later grant fixture' using errcode='P0002';
    exception when no_data_found then
        if sqlerrm <> 'rollback later grant fixture' then raise; end if;
    end;
    begin
        perform at_private.apply_grant_sync(org,actor,gid,'leave',shift,array[emp,emp2],d,d+1,'changed');
        raise exception 'changed replay accepted';
    exception when check_violation then null; end;
    begin
        perform at_private.apply_grant_sync(org,actor,other_gid,'permission',null,array[emp],d+1,d+2,'');
        raise exception 'inclusive overlap accepted';
    exception when check_violation then null; end;
    insert into public.at_attendance(organization_id,employee_id,official_date,status_id,revision) values(org,emp,d+2,permission_status,1);
    begin
        perform at_private.apply_grant_sync(org,actor,other_gid,'permission',null,array[emp],d+2,d+2,'');
        raise exception 'existing attendance overwritten';
    exception when check_violation then null; end;
    update public.at_months set state='LOCKED' where organization_id=org;
    begin
        perform at_private.apply_grant_sync(org,actor,other_gid,'permission',null,array[emp],d+3,d+3,'');
        raise exception 'locked month accepted';
    exception when check_violation then null; end;
    if exists(select 1 from public.at_leave_permission_grants where organization_id=org and id=other_gid)
        or exists(select 1 from at_private.grant_receipts where organization_id=org and grant_id=other_gid)
        or exists(select 1 from at_private.grant_receipt_members where organization_id=org and grant_id=other_gid)
        then raise exception 'rejected grant partially persisted'; end if;
    if has_function_privilege('authenticated','at_private.apply_grant_sync(uuid,uuid,uuid,text,uuid,uuid[],date,date,text)','execute')
        or has_function_privilege('anon','at_private.apply_grant_sync(uuid,uuid,uuid,text,uuid,uuid[],date,date,text)','execute')
        or has_function_privilege('service_role','at_private.apply_grant_sync(uuid,uuid,uuid,text,uuid,uuid[],date,date,text)','execute')
        then raise exception 'grant function exposed'; end if;
end $$;
rollback;
