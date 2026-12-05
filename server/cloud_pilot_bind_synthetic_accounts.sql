-- Synthetic staging fixture only. Never run against production or an unrelated project.
-- First create the three test accounts using the official Supabase Auth dashboard.
-- No writes to auth.users/auth.sessions, no passwords, no privileges or schema changes.
begin;
set transaction isolation level serializable;
lock table public.at_organizations, public.at_shifts, public.at_employees,
    public.at_memberships, public.at_supervisor_scope in share row exclusive mode;
do $pilot$
declare
    primary_org uuid; foreign_org uuid; supervisor_employee uuid; allowed_employee uuid;
    root_id uuid; admin_id uuid; supervisor_id uuid;
begin
    if (select count(*) from public.at_organizations) <> 2
       or (select count(*) from public.at_shifts) <> 2
       or (select count(*) from public.at_employees) <> 4
       or exists (select 1 from public.at_memberships)
       or exists (select 1 from public.at_supervisor_scope)
       or exists (select 1 from public.at_attendance)
       or exists (select 1 from public.at_leave_permission_grants)
       or (select count(*) from auth.users) <> 3 then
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
    -- Require confirmed, permanent, non-banned Auth accounts. Resolve real IDs;
    -- never synthesize Auth rows or trust a client-supplied ID/role.
    select id into strict root_id from auth.users where email='pilotroot@bingattban.com'
        and email_confirmed_at is not null and deleted_at is null and is_anonymous is false
        and (banned_until is null or banned_until<=statement_timestamp()) for share;
    select id into strict admin_id from auth.users where email='pilotadmin@bingattban.com'
        and email_confirmed_at is not null and deleted_at is null and is_anonymous is false
        and (banned_until is null or banned_until<=statement_timestamp()) for share;
    select id into strict supervisor_id from auth.users where email='pilotsupervisor@bingattban.com'
        and email_confirmed_at is not null and deleted_at is null and is_anonymous is false
        and (banned_until is null or banned_until<=statement_timestamp()) for share;
    if root_id=admin_id or root_id=supervisor_id or admin_id=supervisor_id then
        raise exception 'synthetic account identity mismatch';
    end if;
    insert into public.at_memberships(organization_id,user_id,role,linked_employee_id,active) values
        (primary_org,root_id,'super_admin',null,true),
        (primary_org,admin_id,'admin',null,true),
        (primary_org,supervisor_id,'supervisor',supervisor_employee,true);
    insert into public.at_supervisor_scope(organization_id,user_id,employee_id)
        values(primary_org,supervisor_id,allowed_employee);
    if (select count(*) from public.at_memberships where organization_id=primary_org and active) <> 3
       or (select count(*) from public.at_supervisor_scope) <> 1 then
        raise exception 'synthetic binding postcondition failed';
    end if;
end $pilot$;
commit;
