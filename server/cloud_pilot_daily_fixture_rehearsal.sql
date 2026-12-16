-- REVIEW ONLY: rollback rehearsal for the dedicated Al-Tamamtest synthetic fixture.
-- Never run on production. No persistent installation or authorization implied.
-- Execute as one transaction in a reviewed staging session only; no COMMIT.
begin;
set local lock_timeout = '5s';
set local statement_timeout = '30s';
lock table public.at_organizations, public.at_employees, public.at_memberships,
    public.at_supervisor_scope, public.at_statuses, public.at_status_history,
    public.at_attendance, public.at_months, public.at_leave_permission_grants,
    public.at_audit_logs in share row exclusive mode;

do $pilot$
declare
    primary_org constant uuid := 'b6b6027f-2dcf-4d22-a148-3580042c2594';
    foreign_org constant uuid := 'e429d37c-7fa6-4eef-9ef7-4ce7c62b01e8';
    allowed_employee constant uuid := '1d716dd8-65d1-4f1d-a1a3-c0d2e5fc1d19';
    denied_employee constant uuid := '3f8203fc-d892-4898-88a9-d4cb829323fc';
    supervisor_employee constant uuid := 'c819ef6c-3d26-4ceb-9a40-5d1c3cb1611f';
    foreign_employee constant uuid := 'c95134c9-07b1-4f9b-a263-554b7f95c763';
    official_day constant date := (pg_catalog.statement_timestamp() at time zone 'Asia/Aden')::date;
    present_id uuid;
    absent_id uuid;
    foreign_status_id uuid;
begin
    if (select count(*) from public.at_organizations) <> 2
       or not exists(select 1 from public.at_organizations where id=primary_org and name='ALTAMAM-PILOT-PRIMARY' and active)
       or not exists(select 1 from public.at_organizations where id=foreign_org and name='ALTAMAM-PILOT-FOREIGN' and active)
       or (select count(*) from public.at_employees) <> 4
       or not exists(select 1 from public.at_employees where organization_id=primary_org and id=allowed_employee and employee_code='PILOT-ALLOW' and active)
       or not exists(select 1 from public.at_employees where organization_id=primary_org and id=denied_employee and employee_code='PILOT-DENY' and active)
       or not exists(select 1 from public.at_employees where organization_id=primary_org and id=supervisor_employee and employee_code='PILOT-SUP' and active)
       or not exists(select 1 from public.at_employees where organization_id=foreign_org and id=foreign_employee and employee_code='PILOT-FOREIGN' and active)
       or (select count(*) from public.at_memberships) <> 3
       or (select count(distinct role) from public.at_memberships where organization_id=primary_org and active) <> 3
       or (select count(*) from auth.users) <> 3
       or (select count(*) from public.at_supervisor_scope) <> 1
       or not exists(select 1 from public.at_supervisor_scope s join public.at_memberships m using(organization_id,user_id)
                     where s.organization_id=primary_org and s.employee_id=allowed_employee
                       and m.role='supervisor' and m.active and m.linked_employee_id=supervisor_employee)
       or exists(select 1 from public.at_statuses)
       or exists(select 1 from public.at_status_history)
       or exists(select 1 from public.at_attendance)
       or exists(select 1 from public.at_months)
       or exists(select 1 from public.at_leave_permission_grants)
       or exists(select 1 from public.at_audit_logs)
       or exists(select 1 from pg_namespace where nspname='at_pilot_exec') then
        raise exception 'exact empty synthetic daily fixture required';
    end if;

    insert into public.at_statuses(organization_id,code_key,name,symbol,color_hex)
      values(primary_org,'present','حاضر - تجريبي','ح','#15803D') returning id into present_id;
    insert into public.at_statuses(organization_id,code_key,name,symbol,color_hex)
      values(primary_org,'absent','غائب - تجريبي','غ','#B91C1C') returning id into absent_id;
    insert into public.at_statuses(organization_id,code_key,name,symbol,color_hex)
      values(foreign_org,'present','حاضر - مؤسسة تجريبية أخرى','ح','#15803D') returning id into foreign_status_id;
    insert into public.at_status_history(organization_id,status_id,effective_date,revision,name,symbol,color_hex)
      select organization_id,id,official_day,1,name,symbol,color_hex from public.at_statuses
      where (organization_id=primary_org and id in(present_id,absent_id))
         or (organization_id=foreign_org and id=foreign_status_id);
    insert into public.at_attendance(organization_id,employee_id,official_date,status_id,revision) values
      (primary_org,allowed_employee,official_day,present_id,1),
      (primary_org,denied_employee,official_day,absent_id,1),
      (foreign_org,foreign_employee,official_day,foreign_status_id,1);
    if (select count(*) from public.at_statuses) <> 3
       or (select count(*) from public.at_status_history) <> 3
       or (select count(*) from public.at_attendance) <> 3
       or (select count(*) from public.at_attendance where organization_id=primary_org and official_date=official_day) <> 2
       or (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date <> official_day then
        raise exception 'synthetic daily rehearsal count or date mismatch';
    end if;
    raise notice 'PILOT_DAILY_FIXTURE_REHEARSED_ROLLBACK_ONLY day=%', official_day;
end $pilot$;
rollback;
