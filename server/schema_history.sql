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

-- Historical service periods, distinct from login memberships. Import reviewed
-- periods explicitly: joined_date/removed_date cannot reconstruct gaps.
-- Native exclusion checks also protect against concurrent conflicting inserts.
create schema if not exists extensions;
create extension if not exists btree_gist with schema extensions;
create table public.at_employee_membership_periods (
    organization_id uuid not null,
    employee_id uuid not null,
    start_date date not null,
    end_date date,
    primary key (organization_id, employee_id, start_date),
    foreign key (organization_id, employee_id) references public.at_employees(organization_id, id),
    check (start_date between date '0001-01-01' and date '9999-12-31'),
    check (end_date is null or end_date between start_date and date '9999-12-31'),
    constraint at_employee_period_no_overlap exclude using gist
        (organization_id with =, employee_id with =, daterange(start_date, end_date, '[]') with &&)
);
create function public.at_guard_employee_period() returns trigger
language plpgsql security invoker set search_path = '' as $$
begin
    if tg_op = 'DELETE' then
        raise exception 'membership history immutable' using errcode = '23514';
    end if;
    if old.organization_id is distinct from new.organization_id
       or old.employee_id is distinct from new.employee_id
       or old.start_date is distinct from new.start_date
       or old.end_date is not null or new.end_date is null then
        raise exception 'membership history immutable' using errcode = '23514';
    end if;
    return new;
end;
$$;
revoke all on function public.at_guard_employee_period() from public, anon, authenticated, service_role, supabase_auth_admin;
create trigger at_employee_period_immutable before update or delete on public.at_employee_membership_periods
    for each row execute function public.at_guard_employee_period();
alter table public.at_employee_membership_periods enable row level security;
revoke all on table public.at_employee_membership_periods from public, anon, authenticated, service_role, supabase_auth_admin;
grant select on table public.at_employee_membership_periods to authenticated;
create policy at_employee_membership_periods_read on public.at_employee_membership_periods for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_employee_membership_periods.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_employee_membership_periods.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));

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

-- Explicit original membership-period identity for each grant beneficiary.
-- A closed period can precede a scheduled grant after an employee leaves.
-- Preserve that link; never infer a new period from the current employee row.
create table public.at_grant_member_periods (
    organization_id uuid not null,
    grant_id uuid not null,
    employee_id uuid not null,
    period_start date not null,
    primary key (organization_id, grant_id, employee_id),
    foreign key (organization_id, grant_id, employee_id) references public.at_leave_permission_members(organization_id, grant_id, employee_id),
    foreign key (organization_id, employee_id, period_start) references public.at_employee_membership_periods(organization_id, employee_id, start_date)
);
create index at_grant_member_period_lookup on public.at_grant_member_periods(organization_id, employee_id, period_start);
create trigger at_grant_member_period_immutable before update or delete on public.at_grant_member_periods
    for each row execute function public.at_reject_immutable_change();
alter table public.at_grant_member_periods enable row level security;
revoke all on table public.at_grant_member_periods from public, anon, authenticated, service_role, supabase_auth_admin;
grant select on table public.at_grant_member_periods to authenticated;
create policy at_grant_member_periods_read on public.at_grant_member_periods for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_grant_member_periods.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_grant_member_periods.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));

-- Immutable imported evidence, never a live attendance row. Preserve the
-- original local identity and approval snapshots verbatim (including legacy
-- approver IDs and timestamp strings); employee/status/grant IDs are mapped.
-- Multiple archived records for one employee/day can legitimately exist.
create table public.at_excluded_attendance (
    organization_id uuid not null,
    source_id text not null,
    employee_id uuid not null,
    attendance_date date not null check (attendance_date between date '0001-01-01' and date '9999-12-31'),
    status_id uuid not null,
    source_type text not null,
    grant_id uuid,
    pending_origin_type text,
    reason text,
    approved_by_user_id text,
    approved_by_name text,
    approved_at text not null,
    version bigint not null check (version > 0),
    primary key (organization_id, source_id),
    foreign key (organization_id, employee_id) references public.at_employees(organization_id, id),
    foreign key (organization_id, status_id) references public.at_statuses(organization_id, id),
    foreign key (organization_id, grant_id) references public.at_leave_permission_grants(organization_id, id)
);
create index at_excluded_attendance_employee_date on public.at_excluded_attendance(organization_id, employee_id, attendance_date);
create trigger at_excluded_attendance_immutable before update or delete on public.at_excluded_attendance
    for each row execute function public.at_reject_immutable_change();
alter table public.at_excluded_attendance enable row level security;
revoke all on table public.at_excluded_attendance from public, anon, authenticated, service_role, supabase_auth_admin;
grant select on table public.at_excluded_attendance to authenticated;
create policy at_excluded_attendance_read on public.at_excluded_attendance for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_excluded_attendance.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_excluded_attendance.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));

-- Immutable original active attendance snapshot; not a live row or an authorization claim.
-- Keep raw approval metadata even when the live attendance row changes later.
create table public.at_imported_active_attendance (
    organization_id uuid not null,
    source_snapshot_id uuid not null,
    source_id text not null,
    employee_id uuid not null,
    attendance_date date not null check (attendance_date between date '0001-01-01' and date '9999-12-31'),
    status_id uuid not null,
    source_type text not null,
    grant_id uuid,
    pending_origin_type text,
    reason text,
    approved_by_user_id text,
    approved_by_name text,
    approved_at text not null,
    version bigint not null check (version > 0),
    primary key (organization_id, source_snapshot_id, source_id),
    unique (organization_id, source_snapshot_id, employee_id, attendance_date),
    foreign key (organization_id, employee_id) references public.at_employees(organization_id, id),
    foreign key (organization_id, status_id) references public.at_statuses(organization_id, id),
    foreign key (organization_id, grant_id) references public.at_leave_permission_grants(organization_id, id)
);
create index at_imported_active_attendance_employee_date on public.at_imported_active_attendance(organization_id, employee_id, attendance_date);
create trigger at_imported_active_attendance_immutable before update or delete on public.at_imported_active_attendance
    for each row execute function public.at_reject_immutable_change();
alter table public.at_imported_active_attendance enable row level security;
revoke all on table public.at_imported_active_attendance from public, anon, authenticated, service_role, supabase_auth_admin;
grant select on table public.at_imported_active_attendance to authenticated;
create policy at_imported_active_attendance_read on public.at_imported_active_attendance for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_imported_active_attendance.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_imported_active_attendance.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));

-- Original definition history, separate from mutable live revisions.
create table public.at_imported_employee_history (
    organization_id uuid not null,
    source_snapshot_id uuid not null,
    source_id text not null,
    employee_id uuid not null,
    effective_date date not null,
    employee_code text not null,
    full_name text not null,
    rank text not null,
    shift_id uuid not null,
    shift_name_snapshot text,
    changed_by_user_id text,
    changed_by_name text not null,
    created_at text not null,
    source_rowid bigint not null check (source_rowid > 0),
    primary key (organization_id, source_snapshot_id, source_id),
    unique (organization_id, source_snapshot_id, source_rowid),
    foreign key (organization_id, employee_id) references public.at_employees(organization_id, id),
    foreign key (organization_id, shift_id) references public.at_shifts(organization_id, id)
);
create trigger at_imported_employee_history_immutable before update or delete on public.at_imported_employee_history
    for each row execute function public.at_reject_immutable_change();
alter table public.at_imported_employee_history enable row level security;
revoke all on table public.at_imported_employee_history from public, anon, authenticated, service_role, supabase_auth_admin;
grant select on table public.at_imported_employee_history to authenticated;
create policy at_imported_employee_history_read on public.at_imported_employee_history for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_imported_employee_history.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_imported_employee_history.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));

create table public.at_imported_status_history (
    organization_id uuid not null,
    source_snapshot_id uuid not null,
    source_id text not null,
    status_id uuid not null,
    effective_date date not null,
    name text not null,
    symbol text not null,
    color_hex text not null,
    text_color_hex text not null,
    created_at text not null,
    source_rowid bigint not null check (source_rowid > 0),
    primary key (organization_id, source_snapshot_id, source_id),
    unique (organization_id, source_snapshot_id, source_rowid),
    foreign key (organization_id, status_id) references public.at_statuses(organization_id, id)
);
create trigger at_imported_status_history_immutable before update or delete on public.at_imported_status_history
    for each row execute function public.at_reject_immutable_change();
alter table public.at_imported_status_history enable row level security;
revoke all on table public.at_imported_status_history from public, anon, authenticated, service_role, supabase_auth_admin;
grant select on table public.at_imported_status_history to authenticated;
create policy at_imported_status_history_read on public.at_imported_status_history for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_imported_status_history.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_imported_status_history.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));

-- Imported SQLite evidence is deliberately isolated from live audit receipts.
-- Snapshot identifiers scope local integer IDs; the future importer must bind
-- one approved authoritative snapshot per cutover and reconcile all rows.
-- Legacy actor IDs and timestamps are evidence only, not authorization claims.
create table public.at_imported_audit_events (
    organization_id uuid not null references public.at_organizations(id),
    source_snapshot_id uuid not null,
    source_id bigint not null check (source_id > 0),
    action_name text not null,
    actor_user_id text,
    actor_name text not null,
    target_display text not null,
    created_at text not null,
    before_details text not null,
    after_details text not null,
    transaction_id text,
    primary key (organization_id, source_snapshot_id, source_id)
);
-- Preserve the local restore-suppression digest and its multiplicity exactly.
-- Do not rehash with PostgreSQL character lengths (SQLite Kotlin uses UTF-16).
create table public.at_imported_audit_deletions (
    organization_id uuid not null references public.at_organizations(id),
    source_snapshot_id uuid not null,
    event_digest text not null check (event_digest ~ '^[0-9a-f]{64}$'),
    deleted_count bigint not null check (deleted_count between 1 and 2147483647),
    primary key (organization_id, source_snapshot_id, event_digest)
);
create trigger at_imported_audit_events_immutable before update or delete on public.at_imported_audit_events
    for each row execute function public.at_reject_immutable_change();
alter table public.at_imported_audit_events enable row level security;
revoke all on table public.at_imported_audit_events from public, anon, authenticated, service_role, supabase_auth_admin;
grant select on table public.at_imported_audit_events to authenticated;
create policy at_imported_audit_events_read on public.at_imported_audit_events for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_imported_audit_events.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_imported_audit_events.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));
create trigger at_imported_audit_deletions_immutable before update or delete on public.at_imported_audit_deletions
    for each row execute function public.at_reject_immutable_change();
alter table public.at_imported_audit_deletions enable row level security;
revoke all on table public.at_imported_audit_deletions from public, anon, authenticated, service_role, supabase_auth_admin;
grant select on table public.at_imported_audit_deletions to authenticated;
create policy at_imported_audit_deletions_read on public.at_imported_audit_deletions for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_imported_audit_deletions.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_imported_audit_deletions.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));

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
-- Original reminders and delivery evidence; never used to authorize or deliver live notifications.
create table public.at_imported_reminder_notes (
    organization_id uuid not null references public.at_organizations(id),
    source_snapshot_id uuid not null,
    source_id text not null,
    title text not null,
    message text not null,
    author text not null,
    created_at text not null,
    reminder_date date,
    reminder_time text not null check (reminder_time ~ '^([01][0-9]|2[0-3]):[0-5][0-9]$'),
    repeat_count bigint not null check (repeat_count between 1 and 100),
    interval_minutes bigint not null check (interval_minutes in (5,15,30,45,60)),
    stopped boolean not null,
    deleted boolean not null,
    legacy_single boolean not null,
    source_rowid bigint not null check (source_rowid > 0),
    check (not deleted or stopped),
    check (not legacy_single or repeat_count = 1),
    primary key (organization_id, source_snapshot_id, source_id),
    unique (organization_id, source_snapshot_id, source_rowid)
);
create trigger at_imported_reminder_notes_immutable before update or delete on public.at_imported_reminder_notes
    for each row execute function public.at_reject_immutable_change();
alter table public.at_imported_reminder_notes enable row level security;
revoke all on table public.at_imported_reminder_notes from public, anon, authenticated, service_role, supabase_auth_admin;
grant select on table public.at_imported_reminder_notes to authenticated;
create policy at_imported_reminder_notes_read on public.at_imported_reminder_notes for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_imported_reminder_notes.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_imported_reminder_notes.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));

create table public.at_imported_reminder_deliveries (
    organization_id uuid not null,
    source_snapshot_id uuid not null,
    source_note_id text not null,
    source_user_id text not null,
    shown_count bigint not null check (shown_count between 1 and 100),
    next_at_millis bigint not null check (next_at_millis >= 0),
    primary key (organization_id, source_snapshot_id, source_note_id, source_user_id),
    foreign key (organization_id, source_snapshot_id, source_note_id) references public.at_imported_reminder_notes(organization_id, source_snapshot_id, source_id)
);
create trigger at_imported_reminder_deliveries_immutable before update or delete on public.at_imported_reminder_deliveries
    for each row execute function public.at_reject_immutable_change();
alter table public.at_imported_reminder_deliveries enable row level security;
revoke all on table public.at_imported_reminder_deliveries from public, anon, authenticated, service_role, supabase_auth_admin;
grant select on table public.at_imported_reminder_deliveries to authenticated;
create policy at_imported_reminder_deliveries_read on public.at_imported_reminder_deliveries for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_imported_reminder_deliveries.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_imported_reminder_deliveries.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));

-- Original Excel import evidence; never replay the original import.
create table public.at_imported_excel_runs (
    organization_id uuid not null references public.at_organizations(id),
    source_snapshot_id uuid not null,
    source_id text not null,
    source_actor_user_id text not null,
    created_at text not null,
    total_rows bigint not null check (total_rows between 1 and 2147483647),
    imported_count bigint not null check (imported_count between 0 and 2147483647),
    rejected_count bigint not null check (rejected_count between 0 and 2147483647),
    check (imported_count + rejected_count = total_rows),
    primary key (organization_id, source_snapshot_id, source_id)
);
create trigger at_imported_excel_runs_immutable before update or delete on public.at_imported_excel_runs
    for each row execute function public.at_reject_immutable_change();
alter table public.at_imported_excel_runs enable row level security;
revoke all on table public.at_imported_excel_runs from public, anon, authenticated, service_role, supabase_auth_admin;
grant select on table public.at_imported_excel_runs to authenticated;
create policy at_imported_excel_runs_read on public.at_imported_excel_runs for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_imported_excel_runs.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_imported_excel_runs.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));

create table public.at_imported_excel_rows (
    organization_id uuid not null,
    source_snapshot_id uuid not null,
    source_run_id text not null,
    excel_row_number bigint not null check (excel_row_number between 1 and 1048576),
    outcome text not null check (outcome in ('imported','rejected')),
    source_employee_id text,
    details text not null,
    check ((outcome='imported' and source_employee_id is not null) or (outcome='rejected' and source_employee_id is null)),
    primary key (organization_id, source_snapshot_id, source_run_id, excel_row_number),
    foreign key (organization_id, source_snapshot_id, source_run_id) references public.at_imported_excel_runs(organization_id, source_snapshot_id, source_id)
);
create trigger at_imported_excel_rows_immutable before update or delete on public.at_imported_excel_rows
    for each row execute function public.at_reject_immutable_change();
alter table public.at_imported_excel_rows enable row level security;
revoke all on table public.at_imported_excel_rows from public, anon, authenticated, service_role, supabase_auth_admin;
grant select on table public.at_imported_excel_rows to authenticated;
create policy at_imported_excel_rows_read on public.at_imported_excel_rows for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_imported_excel_rows.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_imported_excel_rows.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));

-- Exact non-secret source metadata; not live authorization or rollover state.
create table public.at_imported_source_shifts (
    organization_id uuid not null references public.at_organizations(id),
    source_snapshot_id uuid not null,
    source_id text not null,
    name text not null,
    is_default_unassigned bigint not null check (is_default_unassigned in (0, 1)),
    created_at text not null,
    updated_at text not null,
    primary key (organization_id, source_snapshot_id, source_id)
);
create trigger at_imported_source_shifts_immutable before update or delete on public.at_imported_source_shifts
    for each row execute function public.at_reject_immutable_change();
alter table public.at_imported_source_shifts enable row level security;
revoke all on table public.at_imported_source_shifts from public, anon, authenticated, service_role, supabase_auth_admin;
grant select on table public.at_imported_source_shifts to authenticated;
create policy at_imported_source_shifts_read on public.at_imported_source_shifts for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_imported_source_shifts.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_imported_source_shifts.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));

create table public.at_imported_source_statuses (
    organization_id uuid not null references public.at_organizations(id),
    source_snapshot_id uuid not null,
    source_id text not null,
    code_key text not null,
    name text not null,
    symbol text not null,
    color_hex text not null,
    text_color_hex text not null,
    is_system bigint not null check (is_system in (0, 1)),
    is_smart_pending bigint not null check (is_smart_pending in (0, 1)),
    is_archived bigint not null check (is_archived in (0, 1)),
    sort_order bigint not null,
    created_at text not null,
    updated_at text not null,
    primary key (organization_id, source_snapshot_id, source_id)
);
create trigger at_imported_source_statuses_immutable before update or delete on public.at_imported_source_statuses
    for each row execute function public.at_reject_immutable_change();
alter table public.at_imported_source_statuses enable row level security;
revoke all on table public.at_imported_source_statuses from public, anon, authenticated, service_role, supabase_auth_admin;
grant select on table public.at_imported_source_statuses to authenticated;
create policy at_imported_source_statuses_read on public.at_imported_source_statuses for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_imported_source_statuses.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_imported_source_statuses.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));

create table public.at_imported_source_employees (
    organization_id uuid not null references public.at_organizations(id),
    source_snapshot_id uuid not null,
    source_id text not null,
    employee_code text not null,
    rank text not null,
    full_name text not null,
    shift_id text not null,
    joined_date text not null,
    is_active bigint not null check (is_active in (0, 1)),
    removed_date text,
    imported_unknown_shift_name text,
    version bigint not null check (version >= 1),
    created_at text not null,
    updated_at text not null,
    primary key (organization_id, source_snapshot_id, source_id)
);
create trigger at_imported_source_employees_immutable before update or delete on public.at_imported_source_employees
    for each row execute function public.at_reject_immutable_change();
alter table public.at_imported_source_employees enable row level security;
revoke all on table public.at_imported_source_employees from public, anon, authenticated, service_role, supabase_auth_admin;
grant select on table public.at_imported_source_employees to authenticated;
create policy at_imported_source_employees_read on public.at_imported_source_employees for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_imported_source_employees.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_imported_source_employees.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));

create table public.at_imported_source_users (
    organization_id uuid not null references public.at_organizations(id),
    source_snapshot_id uuid not null,
    source_id text not null,
    username text not null,
    full_name text not null,
    role text not null,
    linked_employee_id text,
    is_active bigint not null check (is_active in (0, 1)),
    is_protected_root bigint not null check (is_protected_root in (0, 1)),
    created_at text not null,
    updated_at text not null,
    primary key (organization_id, source_snapshot_id, source_id)
);
create trigger at_imported_source_users_immutable before update or delete on public.at_imported_source_users
    for each row execute function public.at_reject_immutable_change();
alter table public.at_imported_source_users enable row level security;
revoke all on table public.at_imported_source_users from public, anon, authenticated, service_role, supabase_auth_admin;
grant select on table public.at_imported_source_users to authenticated;
create policy at_imported_source_users_read on public.at_imported_source_users for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_imported_source_users.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_imported_source_users.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));

create table public.at_imported_source_meta (
    organization_id uuid not null references public.at_organizations(id),
    source_snapshot_id uuid not null,
    meta_key text not null check (meta_key in ('dataset_kind','last_rollover_date') or meta_key ~ '^audit_deleted_sha256:[0-9a-f]{64}$'),
    meta_value text not null,
    primary key (organization_id, source_snapshot_id, meta_key)
);
create trigger at_imported_source_meta_immutable before update or delete on public.at_imported_source_meta
    for each row execute function public.at_reject_immutable_change();
alter table public.at_imported_source_meta enable row level security;
revoke all on table public.at_imported_source_meta from public, anon, authenticated, service_role, supabase_auth_admin;
grant select on table public.at_imported_source_meta to authenticated;
create policy at_imported_source_meta_read on public.at_imported_source_meta for select to authenticated
    using (exists (select 1 from public.at_organizations o where o.id = at_imported_source_meta.organization_id and o.active)
        and exists (select 1 from public.at_memberships m where m.organization_id = at_imported_source_meta.organization_id
            and m.user_id = (select auth.uid()) and m.active and m.role in ('super_admin','admin')));

commit;
