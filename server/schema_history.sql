-- Apply after schema.sql in a disposable test database before any production deployment.
begin;
lock table public.at_employees, public.at_employee_history in share row exclusive mode;
create table public.at_employee_code_registry (
    organization_id uuid not null,
    employee_code text not null check (char_length(btrim(employee_code)) between 1 and 128),
    employee_id uuid not null,
    registered_at timestamptz not null default now(),
    primary key (organization_id, employee_code),
    foreign key (organization_id, employee_id) references public.at_employees(organization_id, id)
);
-- Conflicting legacy ownership aborts the entire installation rather than silently picking a winner.
insert into public.at_employee_code_registry(organization_id, employee_code, employee_id)
select organization_id, employee_code, id from public.at_employees
union
select organization_id, employee_code, employee_id from public.at_employee_history;
create function public.at_reserve_employee_code() returns trigger
language plpgsql security invoker set search_path = '' as $$
declare owner_id uuid; target_id uuid;
begin
    if tg_table_name = 'at_employees' then target_id := new.id;
    else target_id := new.employee_id; end if;
    insert into public.at_employee_code_registry(organization_id, employee_code, employee_id)
        values (new.organization_id, new.employee_code, target_id)
        on conflict (organization_id, employee_code) do nothing;
    select employee_id into owner_id from public.at_employee_code_registry
        where organization_id = new.organization_id and employee_code = new.employee_code;
    if owner_id is distinct from target_id then
        raise exception 'employee code already reserved' using errcode = '23505';
    end if;
    return new;
end;
$$;
revoke all on function public.at_reserve_employee_code() from public, anon, authenticated;
create trigger at_reserve_current_code after insert or update of employee_code, organization_id, id on public.at_employees
    for each row execute function public.at_reserve_employee_code();
create trigger at_reserve_historical_code after insert or update of employee_code, organization_id, employee_id on public.at_employee_history
    for each row execute function public.at_reserve_employee_code();
create function public.at_reject_immutable_change() returns trigger
language plpgsql security invoker set search_path = '' as $$
begin
    raise exception 'immutable history' using errcode = '23514';
end;
$$;
revoke all on function public.at_reject_immutable_change() from public, anon, authenticated;
create trigger at_registry_immutable before update or delete on public.at_employee_code_registry
    for each row execute function public.at_reject_immutable_change();

create table public.at_leave_permission_grants (
    organization_id uuid not null references public.at_organizations(id),
    id uuid not null default gen_random_uuid(),
    grant_type text not null check (grant_type in ('leave','permission')),
    scope_type text not null check (scope_type in ('individual','shift_group')),
    source_shift_id uuid,
    source_shift_name_snapshot text,
    start_date date not null,
    end_date date not null,
    reason text not null default '' check (char_length(reason) <= 4000),
    created_by_user_id uuid,
    created_at timestamptz not null default now(),
    is_frozen boolean not null default false,
    primary key (organization_id, id),
    foreign key (organization_id, source_shift_id) references public.at_shifts(organization_id, id),
    foreign key (organization_id, created_by_user_id) references public.at_memberships(organization_id, user_id),
    check (start_date between date '0001-01-01' and date '9999-12-31' and end_date between start_date and date '9999-12-31'),
    check (scope_type <> 'shift_group' or (grant_type = 'leave' and source_shift_id is not null and source_shift_name_snapshot is not null and char_length(btrim(source_shift_name_snapshot)) > 0))
);
create table public.at_leave_permission_members (
    organization_id uuid not null,
    grant_id uuid not null,
    employee_id uuid not null,
    primary key (organization_id, grant_id, employee_id),
    foreign key (organization_id, grant_id) references public.at_leave_permission_grants(organization_id, id),
    foreign key (organization_id, employee_id) references public.at_employees(organization_id, id)
);
create index at_grant_members_employee on public.at_leave_permission_members(organization_id, employee_id);
-- Serialize member changes against freezing the grant. No app role receives write privileges.
create function public.at_guard_grant_members() returns trigger
language plpgsql security invoker set search_path = '' as $$
declare frozen boolean;
begin
    if tg_op <> 'INSERT' then
        select is_frozen into frozen from public.at_leave_permission_grants
          where organization_id = old.organization_id and id = old.grant_id for update;
        if frozen is distinct from false then raise exception 'frozen grant' using errcode = '23514'; end if;
    end if;
    if tg_op <> 'DELETE' then
        select is_frozen into frozen from public.at_leave_permission_grants
          where organization_id = new.organization_id and id = new.grant_id for update;
        if frozen is distinct from false then raise exception 'frozen or absent grant' using errcode = '23514'; end if;
        return new;
    end if;
    return old;
end;
$$;
revoke all on function public.at_guard_grant_members() from public, anon, authenticated;
create trigger at_frozen_members before insert or update or delete on public.at_leave_permission_members
    for each row execute function public.at_guard_grant_members();
create trigger at_frozen_grant before update or delete on public.at_leave_permission_grants
    for each row when (old.is_frozen) execute function public.at_reject_immutable_change();

create table public.at_audit_logs (
    organization_id uuid not null references public.at_organizations(id),
    id uuid not null default gen_random_uuid(),
    actor_user_id uuid,
    action_name text not null check (char_length(btrim(action_name)) between 1 and 128),
    target_employee_id uuid,
    created_at timestamptz not null default now(),
    primary key (organization_id, id),
    foreign key (organization_id, actor_user_id) references public.at_memberships(organization_id, user_id),
    foreign key (organization_id, target_employee_id) references public.at_employees(organization_id, id)
);
create index at_audit_org_time on public.at_audit_logs(organization_id, created_at, id);
create trigger at_audit_immutable before update or delete on public.at_audit_logs
    for each row execute function public.at_reject_immutable_change();
alter table public.at_employee_code_registry enable row level security;
revoke all on table public.at_employee_code_registry from public, anon, authenticated;
grant select on table public.at_employee_code_registry to authenticated;
create policy at_employee_code_registry_read on public.at_employee_code_registry for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_employee_code_registry.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_employee_code_registry.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));
alter table public.at_leave_permission_grants enable row level security;
revoke all on table public.at_leave_permission_grants from public, anon, authenticated;
grant select on table public.at_leave_permission_grants to authenticated;
create policy at_leave_permission_grants_read on public.at_leave_permission_grants for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_leave_permission_grants.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_leave_permission_grants.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));
alter table public.at_leave_permission_members enable row level security;
revoke all on table public.at_leave_permission_members from public, anon, authenticated;
grant select on table public.at_leave_permission_members to authenticated;
create policy at_leave_permission_members_read on public.at_leave_permission_members for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_leave_permission_members.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_leave_permission_members.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));
alter table public.at_audit_logs enable row level security;
revoke all on table public.at_audit_logs from public, anon, authenticated;
grant select on table public.at_audit_logs to authenticated;
create policy at_audit_logs_read on public.at_audit_logs for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_audit_logs.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_audit_logs.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));
commit;
