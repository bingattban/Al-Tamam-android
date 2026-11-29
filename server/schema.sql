-- Initial cloud schema. Apply only to a dedicated test Supabase database first.
-- Read-only client contract; mutations and historical grant resolution are not enabled.
begin;
create table public.at_organizations (
    id uuid primary key default gen_random_uuid(),
    name text not null check (char_length(btrim(name)) between 1 and 200),
    active boolean not null default true
);
create table public.at_shifts (
    organization_id uuid not null references public.at_organizations(id),
    id uuid not null default gen_random_uuid(),
    name text not null check (char_length(btrim(name)) between 1 and 200),
    primary key (organization_id, id), unique (organization_id, name)
);
create table public.at_employees (
    organization_id uuid not null references public.at_organizations(id),
    id uuid not null default gen_random_uuid(),
    employee_code text not null check (char_length(btrim(employee_code)) between 1 and 128),
    full_name text not null check (char_length(btrim(full_name)) between 1 and 300),
    rank text not null,
    shift_id uuid not null,
    joined_date date not null,
    removed_date date,
    active boolean not null default true,
    primary key (organization_id, id), unique (organization_id, employee_code),
    foreign key (organization_id, shift_id) references public.at_shifts(organization_id, id),
    check (removed_date is null or removed_date >= joined_date)
);
create table public.at_memberships (
    organization_id uuid not null references public.at_organizations(id),
    user_id uuid not null references auth.users(id),
    role text not null check (role in ('super_admin','admin','supervisor')),
    linked_employee_id uuid,
    active boolean not null default false,
    primary key (organization_id, user_id),
    foreign key (organization_id, linked_employee_id) references public.at_employees(organization_id, id),
    check (role <> 'super_admin' or linked_employee_id is null),
    check (role <> 'supervisor' or not active or linked_employee_id is not null)
);
create unique index at_one_root_per_org on public.at_memberships(organization_id) where role = 'super_admin';
create index at_memberships_user on public.at_memberships(user_id, organization_id) where active;
create table public.at_supervisor_scope (
    organization_id uuid not null,
    user_id uuid not null,
    employee_id uuid not null,
    primary key (organization_id, user_id, employee_id),
    foreign key (organization_id, user_id) references public.at_memberships(organization_id, user_id),
    foreign key (organization_id, employee_id) references public.at_employees(organization_id, id)
);
create table public.at_statuses (
    organization_id uuid not null references public.at_organizations(id),
    id uuid not null default gen_random_uuid(),
    code_key text not null,
    name text not null,
    symbol text not null,
    color_hex text not null check (color_hex ~ '^#[0-9A-Fa-f]{6}$'),
    archived boolean not null default false,
    primary key (organization_id, id), unique (organization_id, code_key),
    unique (organization_id, name), unique (organization_id, symbol)
);
create table public.at_employee_history (
    organization_id uuid not null,
    employee_id uuid not null,
    effective_date date not null,
    revision bigint not null check (revision > 0),
    employee_code text not null,
    full_name text not null,
    rank text not null,
    shift_id uuid not null,
    primary key (organization_id, employee_id, effective_date, revision),
    foreign key (organization_id, employee_id) references public.at_employees(organization_id, id),
    foreign key (organization_id, shift_id) references public.at_shifts(organization_id, id)
);
create table public.at_status_history (
    organization_id uuid not null,
    status_id uuid not null,
    effective_date date not null,
    revision bigint not null check (revision > 0),
    name text not null, symbol text not null,
    color_hex text not null check (color_hex ~ '^#[0-9A-Fa-f]{6}$'),
    primary key (organization_id, status_id, effective_date, revision),
    foreign key (organization_id, status_id) references public.at_statuses(organization_id, id)
);
create table public.at_attendance (
    organization_id uuid not null,
    employee_id uuid not null,
    official_date date not null check (official_date between date '0001-01-01' and date '9999-12-31'),
    status_id uuid not null,
    revision bigint not null check (revision > 0),
    primary key (organization_id, employee_id, official_date),
    foreign key (organization_id, employee_id) references public.at_employees(organization_id, id),
    foreign key (organization_id, status_id) references public.at_statuses(organization_id, id)
);
create index at_attendance_org_date on public.at_attendance(organization_id, official_date);
create table public.at_months (
    organization_id uuid not null references public.at_organizations(id),
    month_start date not null check (extract(day from month_start) = 1),
    state text not null check (state in ('OPEN','PRELIM_CLOSED','LOCKED')),
    primary key (organization_id, month_start)
);
-- All tables explicitly restrict API grants, even on projects with legacy default grants.
alter table public.at_organizations enable row level security;
revoke all on table public.at_organizations from public, anon, authenticated;
grant select on table public.at_organizations to authenticated;
alter table public.at_shifts enable row level security;
revoke all on table public.at_shifts from public, anon, authenticated;
grant select on table public.at_shifts to authenticated;
alter table public.at_employees enable row level security;
revoke all on table public.at_employees from public, anon, authenticated;
grant select on table public.at_employees to authenticated;
alter table public.at_memberships enable row level security;
revoke all on table public.at_memberships from public, anon, authenticated;
grant select on table public.at_memberships to authenticated;
alter table public.at_supervisor_scope enable row level security;
revoke all on table public.at_supervisor_scope from public, anon, authenticated;
grant select on table public.at_supervisor_scope to authenticated;
alter table public.at_statuses enable row level security;
revoke all on table public.at_statuses from public, anon, authenticated;
grant select on table public.at_statuses to authenticated;
alter table public.at_employee_history enable row level security;
revoke all on table public.at_employee_history from public, anon, authenticated;
grant select on table public.at_employee_history to authenticated;
alter table public.at_status_history enable row level security;
revoke all on table public.at_status_history from public, anon, authenticated;
grant select on table public.at_status_history to authenticated;
alter table public.at_attendance enable row level security;
revoke all on table public.at_attendance from public, anon, authenticated;
grant select on table public.at_attendance to authenticated;
alter table public.at_months enable row level security;
revoke all on table public.at_months from public, anon, authenticated;
grant select on table public.at_months to authenticated;
create policy at_memberships_read on public.at_memberships for select to authenticated
    using (user_id = (select auth.uid()) and active);
create policy at_organizations_read on public.at_organizations for select to authenticated
    using (active and exists (select 1 from public.at_memberships m
        where m.organization_id = at_organizations.id and m.user_id = (select auth.uid()) and m.active));
create policy at_scope_read on public.at_supervisor_scope for select to authenticated
    using (user_id = (select auth.uid()) and exists (select 1 from public.at_memberships m
        where m.organization_id = at_supervisor_scope.organization_id and m.user_id = (select auth.uid())
        and m.active and m.role = 'supervisor') and exists (select 1 from public.at_organizations o
        where o.id = at_supervisor_scope.organization_id and o.active));
create policy at_shifts_read on public.at_shifts for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_shifts.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_shifts.organization_id
            and m.user_id = (select auth.uid()) and m.active ));
create policy at_statuses_read on public.at_statuses for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_statuses.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_statuses.organization_id
            and m.user_id = (select auth.uid()) and m.active ));
create policy at_status_history_read on public.at_status_history for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_status_history.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_status_history.organization_id
            and m.user_id = (select auth.uid()) and m.active ));
create policy at_months_read on public.at_months for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_months.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_months.organization_id
            and m.user_id = (select auth.uid()) and m.active ));
create policy at_employees_read on public.at_employees for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_employees.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_employees.organization_id
            and m.user_id = (select auth.uid()) and m.active and (m.role in ('super_admin','admin') or (m.role = 'supervisor' and exists (
            select 1 from public.at_supervisor_scope s where s.organization_id = at_employees.organization_id
            and s.user_id = (select auth.uid()) and s.employee_id = at_employees.id)))));
create policy at_employee_history_read on public.at_employee_history for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_employee_history.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_employee_history.organization_id
            and m.user_id = (select auth.uid()) and m.active and (m.role in ('super_admin','admin') or (m.role = 'supervisor' and exists (
            select 1 from public.at_supervisor_scope s where s.organization_id = at_employee_history.organization_id
            and s.user_id = (select auth.uid()) and s.employee_id = at_employee_history.employee_id)))));
create policy at_attendance_read on public.at_attendance for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_attendance.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_attendance.organization_id
            and m.user_id = (select auth.uid()) and m.active and (m.role in ('super_admin','admin') or (m.role = 'supervisor' and exists (
            select 1 from public.at_supervisor_scope s where s.organization_id = at_attendance.organization_id
            and s.user_id = (select auth.uid()) and s.employee_id = at_attendance.employee_id)))));
commit;
