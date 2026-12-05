-- Replacement staging fixture only: mdsgceocupnlqawyfael.supabase.co.
-- Independently verify the dashboard host. Exact fixture IDs are a second guard,
-- not proof of host identity. Never run against production or an unrelated project.
-- One owner-approved manually created test account only. Not for production.
-- Set the placeholder to the approved email in a private administrative session.
-- No writes to auth.users/auth.sessions, no passwords, no privileges or schema changes.
begin;
set transaction isolation level serializable;
set local lock_timeout = '5s';
set local statement_timeout = '30s';
set local altamam.pilot_root_email = 'REPLACE_WITH_APPROVED_TEST_EMAIL';
lock table public.at_organizations, public.at_shifts, public.at_employees,
    public.at_memberships, public.at_supervisor_scope in share row exclusive mode;
do $pilot$
declare
    primary_org uuid; foreign_org uuid; supervisor_employee uuid; allowed_employee uuid;
    root_id uuid; approved_email text := current_setting('altamam.pilot_root_email');
begin
    if (select count(*) from public.at_organizations) <> 2
       or (select count(*) from public.at_shifts) <> 2
       or (select count(*) from public.at_employees) <> 4
       or exists (select 1 from public.at_memberships)
       or exists (select 1 from public.at_supervisor_scope)
       or exists (select 1 from public.at_attendance)
       or exists (select 1 from public.at_leave_permission_grants)
       or (select count(*) from auth.users) <> 1 then
        raise exception 'synthetic binding requires the exact unbound staging fixture';
    end if;
    select id into strict primary_org from public.at_organizations
        where name='ALTAMAM-PILOT-PRIMARY' and active;
    select id into strict foreign_org from public.at_organizations
        where name='ALTAMAM-PILOT-FOREIGN' and active;
    if (select count(*) from public.at_shifts where organization_id=primary_org and name='PILOT-SHIFT') <> 1
       or (select count(*) from public.at_shifts where organization_id=foreign_org and name='PILOT-SHIFT') <> 1
       or (select count(*) from public.at_employees where organization_id=primary_org and active
           and employee_code in ('PILOT-SUP','PILOT-ALLOW','PILOT-DENY') and rank='TEST'
           and removed_date is null) <> 3
       or (select count(*) from public.at_employees where organization_id=foreign_org and active
           and employee_code='PILOT-FOREIGN' and rank='TEST' and removed_date is null) <> 1 then
        raise exception 'synthetic fixture identity mismatch';
    end if;
    select id into strict supervisor_employee from public.at_employees
        where organization_id=primary_org and employee_code='PILOT-SUP';
    select id into strict allowed_employee from public.at_employees
        where organization_id=primary_org and employee_code='PILOT-ALLOW';
    -- Exact replacement staging UUIDs independently read after the approved seed.
    if primary_org <> 'b6b6027f-2dcf-4d22-a148-3580042c2594'::uuid
       or foreign_org <> 'e429d37c-7fa6-4eef-9ef7-4ce7c62b01e8'::uuid
       or supervisor_employee <> 'c819ef6c-3d26-4ceb-9a40-5d1c3cb1611f'::uuid
       or allowed_employee <> '1d716dd8-65d1-4f1d-a1a3-c0d2e5fc1d19'::uuid
       or not exists(select 1 from public.at_employees where organization_id=primary_org
           and employee_code='PILOT-DENY' and id='3f8203fc-d892-4898-88a9-d4cb829323fc'::uuid)
       or not exists(select 1 from public.at_employees where organization_id=foreign_org
           and employee_code='PILOT-FOREIGN' and id='c95134c9-07b1-4f9b-a263-554b7f95c763'::uuid) then
        raise exception 'replacement staging binding identity mismatch' using errcode='42501';
    end if;
    -- Require confirmed, permanent, non-banned Auth accounts. Resolve real IDs;
    -- never synthesize Auth rows or trust a client-supplied ID/role.
    if approved_email !~ '^[a-z]{3,}@bingattban[.]com$' then
        raise exception 'explicit approved test email required';
    end if;
    select id into strict root_id from auth.users where email=approved_email
        and email_confirmed_at is not null and deleted_at is null and is_anonymous is false
        and (banned_until is null or banned_until<=statement_timestamp()) for share;
    insert into public.at_memberships(organization_id,user_id,role,linked_employee_id,active)
        values (primary_org,root_id,'super_admin',null,true);
    if (select count(*) from public.at_memberships) <> 1
       or not exists (select 1 from public.at_memberships
           where organization_id=primary_org and user_id=root_id and role='super_admin'
             and active and linked_employee_id is null)
       or exists(select 1 from public.at_supervisor_scope) then
        raise exception 'manual pilot root binding postcondition failed';
    end if;
end $pilot$;
commit;
