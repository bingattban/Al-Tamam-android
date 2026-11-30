-- Disposable cluster only. Seed synthetic parent rows for independent row lockers.
\if :seed
begin;
do $$ declare
    org uuid := '60000000-0000-4000-8000-000000000001';
    actor uuid := '60000000-0000-4000-8000-000000000002';
    shift uuid := '60000000-0000-4000-8000-000000000003';
    e1 uuid := '60000000-0000-4000-8000-000000000004';
    e2 uuid := '60000000-0000-4000-8000-000000000005';
    st uuid := '60000000-0000-4000-8000-000000000006';
    d date := (clock_timestamp() at time zone 'Asia/Aden')::date + 1;
begin
    insert into auth.users(id) values(actor);
    insert into public.at_organizations(id,name) values(org,'grant contention');
    insert into public.at_shifts(organization_id,id,name) values(org,shift,'test shift');
    insert into public.at_employees(organization_id,id,employee_code,full_name,rank,shift_id,joined_date)
        values(org,e1,'1','test one','test',shift,d-30),(org,e2,'2','test two','test',shift,d-30);
    insert into public.at_employee_history(organization_id,employee_id,effective_date,revision,employee_code,full_name,rank,shift_id)
        select organization_id,id,d-30,1,employee_code,full_name,rank,shift_id from public.at_employees where organization_id=org;
    insert into public.at_memberships(organization_id,user_id,role,active) values(org,actor,'super_admin',true);
    insert into public.at_statuses(organization_id,id,code_key,name,symbol,color_hex) values(org,st,'leave','leave','L','#FFFF00');
    insert into public.at_status_history(organization_id,status_id,effective_date,revision,name,symbol,color_hex)
        values(org,st,d-30,1,'leave','L','#FFFF00');
    insert into public.at_months(organization_id,month_start,state)
        select distinct org,date_trunc('month',(d+n)::timestamp)::date,'OPEN' from generate_series(0,2) s(n);
end $$;
commit;
\else
begin;
set local statement_timeout = '5s';
set local lock_timeout = 0;
set local altamam.grant_probe_blocker = :'blocker';
do $$ declare
    org uuid := '60000000-0000-4000-8000-000000000001';
    actor uuid := '60000000-0000-4000-8000-000000000002';
    shift uuid := '60000000-0000-4000-8000-000000000003';
    e1 uuid := '60000000-0000-4000-8000-000000000004';
    e2 uuid := '60000000-0000-4000-8000-000000000005';
    gid uuid := '60000000-0000-4000-8000-000000000007';
    d date := (clock_timestamp() at time zone 'Asia/Aden')::date + 1;
    blocker text := current_setting('altamam.grant_probe_blocker');
    result uuid;
begin
    if blocker not in ('at_organizations','at_memberships','at_employees','at_shifts','at_statuses','none') then
        raise exception 'invalid grant probe'; end if;
    begin
        result := at_private.apply_grant_sync(org,actor,gid,'leave',shift,array[e2,e1],d,d+1,'test');
        if blocker<>'none' then raise exception 'blocked grant accepted'; end if;
        if result is distinct from gid then raise exception 'grant not committed'; end if;
    exception when lock_not_available then
        if blocker='none' or SQLERRM not like '%'||blocker||'%' then raise; end if;
    end;
    if blocker<>'none' then
        if exists(select 1 from public.at_leave_permission_grants) or exists(select 1 from public.at_leave_permission_members)
            or exists(select 1 from public.at_attendance) or exists(select 1 from public.at_audit_logs)
            or exists(select 1 from at_private.grant_receipts) or exists(select 1 from at_private.grant_receipt_members)
            then raise exception 'grant contention left partial changes'; end if;
    else
        result := at_private.apply_grant_sync(org,actor,gid,'leave',shift,array[e1,e2],d,d+1,'test');
        if result is distinct from gid or (select count(*) from public.at_leave_permission_grants where is_frozen)<>1
            or (select count(*) from public.at_leave_permission_members)<>2 or (select count(*) from public.at_attendance)<>4
            or (select count(*) from public.at_audit_logs)<>2 or (select count(*) from at_private.grant_receipts)<>1
            or (select count(*) from at_private.grant_receipt_members)<>2 then raise exception 'unblocked grant replay failed'; end if;
    end if;
end $$;
rollback;
\endif
