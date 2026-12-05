-- Replacement staging fixture only: mdsgceocupnlqawyfael.supabase.co.
-- Independently verify the dashboard host. Exact fixture IDs are a second guard,
-- not proof of host identity. Never run against production or an unrelated project.
-- Preserve the owner-approved manual test root; add exactly the two remaining pilot roles.
-- Create the two owner-approved test accounts in the official Auth dashboard first.
-- Replace all three email placeholders only in a private administrative session.
-- No writes to auth.users/auth.sessions, no passwords, no privileges or schema changes.
begin;
set transaction isolation level serializable;
set local lock_timeout = '5s';
set local statement_timeout = '30s';
set local altamam.pilot_root_email = 'REPLACE_WITH_APPROVED_TEST_EMAIL';
set local altamam.pilot_admin_email = 'REPLACE_WITH_APPROVED_ADMIN_EMAIL';
set local altamam.pilot_supervisor_email = 'REPLACE_WITH_APPROVED_SUPERVISOR_EMAIL';
lock table public.at_organizations, public.at_shifts, public.at_employees,
    public.at_memberships, public.at_supervisor_scope, public.at_attendance,
    public.at_leave_permission_grants in share row exclusive mode;
do $pilot$
declare
    primary_org uuid; foreign_org uuid; supervisor_employee uuid; allowed_employee uuid;
    root_id uuid; admin_id uuid; supervisor_id uuid;
    approved_email text := current_setting('altamam.pilot_root_email');
    approved_admin_email text := current_setting('altamam.pilot_admin_email');
    approved_supervisor_email text := current_setting('altamam.pilot_supervisor_email');
begin
    if (select count(*) from public.at_organizations) <> 2
       or (select count(*) from public.at_shifts) <> 2
       or (select count(*) from public.at_employees) <> 4
       or (select count(*) from public.at_memberships) <> 1
       or exists (select 1 from public.at_supervisor_scope)
       or exists (select 1 from public.at_attendance)
       or exists (select 1 from public.at_leave_permission_grants)
       or (select count(*) from auth.users) <> 3 then
        raise exception 'supplemental binding requires exact staging fixture with one root membership';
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
    if approved_email !~ '^[a-z]{3,}[a-z0-9]*@bingattban[.]com$'
       or approved_admin_email !~ '^[a-z]{3,}[a-z0-9]*@bingattban[.]com$'
       or approved_supervisor_email !~ '^[a-z]{3,}[a-z0-9]*@bingattban[.]com$'
       or approved_email in (approved_admin_email,approved_supervisor_email)
       or approved_admin_email=approved_supervisor_email then
        raise exception 'three distinct explicit approved test emails required';
    end if;
    select id into strict root_id from auth.users where email=approved_email
        and email_confirmed_at is not null and deleted_at is null and is_anonymous is false
        and (banned_until is null or banned_until<=statement_timestamp()) for share;
    select id into strict admin_id from auth.users where email=approved_admin_email
        and email_confirmed_at is not null and deleted_at is null and is_anonymous is false
        and (banned_until is null or banned_until<=statement_timestamp()) for share;
    select id into strict supervisor_id from auth.users where email=approved_supervisor_email
        and email_confirmed_at is not null and deleted_at is null and is_anonymous is false
        and (banned_until is null or banned_until<=statement_timestamp()) for share;
    if root_id=admin_id or root_id=supervisor_id or admin_id=supervisor_id then
        raise exception 'synthetic account identity mismatch';
    end if;
    if not exists (select 1 from public.at_memberships
        where organization_id=primary_org and user_id=root_id and role='super_admin'
          and active and linked_employee_id is null) then
        raise exception 'approved existing root membership mismatch';
    end if;
    insert into public.at_memberships(organization_id,user_id,role,linked_employee_id,active) values
        (primary_org,admin_id,'admin',null,true),
        (primary_org,supervisor_id,'supervisor',supervisor_employee,true);
    insert into public.at_supervisor_scope(organization_id,user_id,employee_id)
        values(primary_org,supervisor_id,allowed_employee);
    if (select count(*) from public.at_memberships where organization_id=primary_org and active) <> 3
       or (select count(*) from public.at_memberships) <> 3
       or not exists (select 1 from public.at_memberships where organization_id=primary_org
           and user_id=root_id and role='super_admin' and active and linked_employee_id is null)
       or not exists (select 1 from public.at_memberships where organization_id=primary_org
           and user_id=admin_id and role='admin' and active and linked_employee_id is null)
       or not exists (select 1 from public.at_memberships where organization_id=primary_org
           and user_id=supervisor_id and role='supervisor' and active and linked_employee_id=supervisor_employee)
       or (select count(*) from public.at_supervisor_scope) <> 1
       or not exists (select 1 from public.at_supervisor_scope where organization_id=primary_org
           and user_id=supervisor_id and employee_id=allowed_employee) then
        raise exception 'synthetic binding postcondition failed';
    end if;
end $pilot$;
commit;
