-- Disposable PostgreSQL cluster only. Every scenario rolls back.
begin;
set local statement_timeout = '5s';
set local lock_timeout = 0;
set local altamam.edit_probe_blocker = :'blocker';
do $$ declare
    org uuid := 'bb000000-0000-4000-8000-000000000001';
    actor uuid := 'aa000000-0000-4000-8000-000000000001';
    employee uuid := 'dd000000-0000-4000-8000-000000000001';
    shift uuid := 'cc000000-0000-4000-8000-000000000001';
    present uuid := 'ee000000-0000-4000-8000-000000000001';
    sid uuid := 'ff000000-0000-4000-8000-000000000010';
    day date := (clock_timestamp() at time zone 'Asia/Aden')::date;
    issuer text := 'https://test.invalid/auth/v1';
    n bigint := floor(extract(epoch from clock_timestamp()));
    blocker text := current_setting('altamam.edit_probe_blocker');
    claims jsonb; ticket uuid; response jsonb; operation text;
begin
    insert into auth.users(id) values(actor);
    insert into auth.sessions(id,user_id) values(sid,actor);
    insert into public.at_organizations(id,name) values(org,'edit contention');
    insert into public.at_shifts(organization_id,id,name) values(org,shift,'test shift');
    insert into public.at_employees(organization_id,id,employee_code,full_name,rank,shift_id,joined_date)
        values(org,employee,'001','test employee','test',shift,day-30);
    insert into public.at_employee_history values(org,employee,day-30,1,'001','test employee','test',shift);
    insert into public.at_memberships(organization_id,user_id,role,active) values(org,actor,'super_admin',true);
    insert into public.at_statuses(organization_id,id,code_key,name,symbol,color_hex)
        values(org,present,'present','present','P','#0000FF');
    insert into public.at_status_history values(org,present,day-30,1,'present','P','#0000FF');
    insert into public.at_months values(org,date_trunc('month',day::timestamp)::date,'OPEN');
    claims := jsonb_build_object('iss',issuer,'sub',actor,'session_id',sid,'aud','authenticated',
        'role','authenticated','is_anonymous',false,'iat',n-10,'exp',n+600);
    if blocker not in ('attendance_edit_tickets','attendance_edit_roles','none') then raise exception 'invalid probe'; end if;
    if blocker='attendance_edit_tickets' then
        begin
            perform at_private.begin_attendance_edit(org,claims,issuer,employee,day);
            raise exception 'blocked begin accepted';
        exception when lock_not_available then
            if SQLERRM not like '%attendance_edit_tickets%' then raise; end if;
        end;
        ticket := sid;
    else
        ticket := (at_private.begin_attendance_edit(org,claims,issuer,employee,day)->>'ticket_id')::uuid;
    end if;
    begin
        response := at_private.submit_attendance_edit(org,claims,issuer,ticket,present);
        if blocker<>'none' then raise exception 'blocked submit accepted'; end if;
        if response->>'result' is distinct from 'committed' then raise exception 'submit failed'; end if;
    exception when lock_not_available then
        if blocker='none' or SQLERRM not like '%'||blocker||'%' then raise; end if;
    end;
    if blocker='attendance_edit_roles' then
        operation := at_private.framed_digest(array['attendance-sync-v1',org::text,employee::text,to_char(day,'YYYY-MM-DD'),'0',at_private.framed_digest(array['attendance-status-v1',present::text])]);
        begin
            perform at_private.apply_attendance_sync(org,actor,employee,day,present,0,operation);
            raise exception 'blocked role capture accepted';
        exception when lock_not_available then
            if SQLERRM not like '%attendance_edit_roles%' then raise; end if;
        end;
    end if;
    if blocker<>'none' then
        if exists(select 1 from public.at_attendance) or exists(select 1 from public.at_audit_logs)
            or exists(select 1 from at_private.attendance_receipts) or exists(select 1 from at_private.attendance_edit_roles)
            or exists(select 1 from at_private.attendance_edit_tickets where committed_operation is not null or reviewed_revision is not null)
            or (select count(*) from at_private.attendance_edit_tickets)<>(case when blocker='attendance_edit_roles' then 1 else 0 end)
            then raise exception 'contention left partial changes'; end if;
    else
        response := at_private.submit_attendance_edit(org,claims,issuer,ticket,present);
        if response->>'result' is distinct from 'committed' or (response->>'revision')::bigint is distinct from 1::bigint
            or (select count(*) from public.at_attendance)<>1 or (select count(*) from public.at_audit_logs)<>1
            or (select count(*) from at_private.attendance_receipts)<>1 or (select count(*) from at_private.attendance_edit_roles)<>1
            then raise exception 'unblocked replay failed'; end if;
    end if;
end $$;
rollback;
