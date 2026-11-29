-- Isolated owner-only pilot. Apply after schema_history.sql on a disposable database.
begin;
create schema at_private;
revoke all on schema at_private from public, anon, authenticated, service_role;
create table at_private.attendance_receipts (
    organization_id uuid not null,
    operation_id text not null check (operation_id ~ '^[0-9a-f]{64}$'),
    actor_user_id uuid not null,
    employee_id uuid not null,
    official_date date not null,
    status_id uuid not null,
    expected_revision bigint not null check (expected_revision >= 0),
    revision bigint not null check (revision > 0 and revision - 1 = expected_revision),
    content_digest text not null check (content_digest ~ '^[0-9a-f]{64}$'),
    audit_id uuid not null,
    created_at timestamptz not null default now(),
    primary key (organization_id, operation_id),
    unique (organization_id, audit_id),
    foreign key (organization_id, audit_id) references public.at_audit_logs(organization_id, id),
    foreign key (organization_id, actor_user_id) references public.at_memberships(organization_id, user_id),
    foreign key (organization_id, employee_id, official_date) references public.at_attendance(organization_id, employee_id, official_date),
    foreign key (organization_id, status_id) references public.at_statuses(organization_id, id)
);
alter table at_private.attendance_receipts enable row level security;
revoke all on table at_private.attendance_receipts from public, anon, authenticated, service_role;
create trigger at_receipt_immutable before update or delete on at_private.attendance_receipts
    for each row execute function public.at_reject_immutable_change();
-- Permanent actor-scoped negative evidence, including requests for absent rows.
create table at_private.attendance_operation_fences (
    organization_id uuid not null,
    actor_user_id uuid not null,
    operation_id text not null check (operation_id ~ '^[0-9a-f]{64}$'),
    employee_id uuid not null,
    official_date date not null,
    expected_revision bigint not null check (expected_revision >= 0 and expected_revision < 9223372036854775807),
    content_digest text not null check (content_digest ~ '^[0-9a-f]{64}$'),
    created_at timestamptz not null default clock_timestamp(),
    primary key (organization_id, actor_user_id, operation_id),
    foreign key (organization_id, actor_user_id) references public.at_memberships(organization_id, user_id),
    foreign key (organization_id, employee_id) references public.at_employees(organization_id, id)
);
alter table at_private.attendance_operation_fences enable row level security;
revoke all on table at_private.attendance_operation_fences from public, anon, authenticated, service_role, supabase_auth_admin;
create trigger at_operation_fence_immutable before update or delete on at_private.attendance_operation_fences
    for each row execute function public.at_reject_immutable_change();
-- Length-framed UTF-8 strings match AttendanceSyncPreflight.operationId.
create function at_private.framed_digest(fields text[]) returns text
language plpgsql immutable strict security invoker set search_path = '' as $$
declare item text; bytes bytea; payload bytea := ''::bytea;
begin
    foreach item in array fields loop
        if item is null then raise exception 'invalid digest field' using errcode = '22023'; end if;
        bytes := pg_catalog.convert_to(item, 'UTF8');
        payload := payload || pg_catalog.int4send(pg_catalog.octet_length(bytes)) || bytes;
    end loop;
    return pg_catalog.encode(pg_catalog.sha256(payload), 'hex');
end;
$$;
revoke all on function at_private.framed_digest(text[]) from public, anon, authenticated, service_role;
-- Caller must be the trusted database owner in the pilot. The future adapter must authenticate
-- the actor, validate the live session and derive actor UUID server-side before invoking this.
-- Revision 0 means confirmed absence; positive revisions mean compare-and-set updates.
create function at_private.apply_attendance_sync(
    p_org uuid, p_actor uuid, p_employee uuid, p_date date, p_status uuid,
    p_expected bigint, p_operation text
) returns at_private.attendance_receipts
language plpgsql volatile security invoker set search_path = '' as $$
declare
    receipt at_private.attendance_receipts%rowtype;
    actor_role text;
    actor_employee uuid;
    prior_revision bigint;
    prior_status uuid;
    digest text;
    expected_operation text;
    today date;
    written_audit uuid;
begin
    if p_org is null or p_actor is null or p_employee is null or p_date is null or p_status is null
        or p_expected is null or p_expected < 0 or p_expected = 9223372036854775807
        or p_operation is null or p_operation !~ '^[0-9a-f]{64}$'
        or p_date not between date '0001-01-01' and date '9999-12-31' then
        raise exception 'invalid sync request' using errcode = '22023';
    end if;
    if pg_catalog.current_setting('transaction_isolation') <> 'read committed' then
        raise exception 'pilot requires read committed' using errcode = '25000';
    end if;
    -- Conservative pilot: freeze policy evidence and serialize writes including missing rows.
    -- NOWAIT avoids waiting on maintenance or another write; retry is a future adapter concern.
    lock table public.at_organizations, public.at_memberships, public.at_employees,
        public.at_employee_history, public.at_supervisor_scope, public.at_statuses, public.at_status_history,
        public.at_months, public.at_leave_permission_grants, public.at_leave_permission_members
        in share mode nowait;
    lock table public.at_attendance, public.at_audit_logs, at_private.attendance_receipts
        in share row exclusive mode nowait;
    select m.role, m.linked_employee_id into actor_role, actor_employee from public.at_memberships m
        join public.at_organizations o on o.id = m.organization_id
        where m.organization_id = p_org and m.user_id = p_actor and m.active and o.active;
    if actor_role is null or actor_role not in ('super_admin','admin','supervisor') then
        raise exception 'sync not authorized' using errcode = '42501';
    end if;
    -- Revalidate scope and linked active employee even for a previously issued receipt.
    if actor_role = 'supervisor' and (
        not exists (select 1 from public.at_employees e where e.organization_id = p_org
            and e.id = actor_employee and e.active)
        or exists (select 1 from public.at_leave_permission_members gm join public.at_leave_permission_grants g
            on g.organization_id=gm.organization_id and g.id=gm.grant_id
            where gm.organization_id=p_org and gm.employee_id=actor_employee and g.is_frozen and g.grant_type='leave'
              and (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date between g.start_date and g.end_date)
        or not exists (select 1 from public.at_supervisor_scope s where s.organization_id = p_org
            and s.user_id = p_actor and s.employee_id = p_employee)
    ) then raise exception 'supervisor scope not authorized' using errcode = '42501'; end if;
    digest := at_private.framed_digest(array['attendance-status-v1', p_status::text]);
    expected_operation := at_private.framed_digest(array['attendance-sync-v1', p_org::text,
        p_employee::text, pg_catalog.to_char(p_date, 'YYYY-MM-DD'), p_expected::text, digest]);
    if p_operation <> expected_operation then raise exception 'operation fingerprint mismatch' using errcode = '22023'; end if;
    -- Cancellation holds the same mutually exclusive receipt-table lock until commit.
    if exists(select 1 from at_private.attendance_operation_fences f
        where f.organization_id=p_org and f.actor_user_id=p_actor and f.operation_id=p_operation) then
        raise exception 'attendance operation fenced' using errcode='23514';
    end if;
    select r.* into receipt from at_private.attendance_receipts r
        where r.organization_id = p_org and r.operation_id = p_operation;
    if found then
        if receipt.actor_user_id <> p_actor or receipt.employee_id <> p_employee or receipt.official_date <> p_date
            or receipt.status_id <> p_status or receipt.expected_revision <> p_expected or receipt.content_digest <> digest then
            raise exception 'receipt mismatch' using errcode = '42501';
        end if;
        if not exists (select 1 from public.at_attendance a where a.organization_id = p_org
            and a.employee_id = p_employee and a.official_date = p_date
            and (a.revision > receipt.revision or (a.revision = receipt.revision and a.status_id = receipt.status_id))) then
            raise exception 'attendance receipt inconsistent' using errcode = '23514';
        end if;
        if not exists (select 1 from public.at_audit_logs l where l.organization_id = p_org
            and l.id = receipt.audit_id and l.actor_user_id = receipt.actor_user_id
            and l.target_employee_id = receipt.employee_id and l.action_name = 'attendance_sync') then
            raise exception 'attendance receipt audit inconsistent' using errcode = '23514';
        end if;
        return receipt; -- replay returns the original receipt, not a new mutation
    end if;
    today := (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date;
    -- A supervisor pilot may submit today's ordinary attendance only; past correction is separate.
    if actor_role = 'supervisor' and p_date <> today then
        raise exception 'supervisor correction requires review' using errcode = '42501';
    end if;
    if p_date < today - 9 or p_date > today or not exists (
        select 1 from public.at_months m where m.organization_id = p_org
        and m.month_start = pg_catalog.date_trunc('month', p_date::timestamp)::date and m.state = 'OPEN'
    ) then raise exception 'correction window or month closed' using errcode = '23514'; end if;
    if not exists (select 1 from public.at_employees e where e.organization_id = p_org and e.id = p_employee
        and e.active and e.joined_date <= p_date and (e.removed_date is null or e.removed_date > p_date))
       or not exists (select 1 from public.at_employee_history h where h.organization_id = p_org
        and h.employee_id = p_employee and h.effective_date <= p_date) then
        raise exception 'employee history not confirmed' using errcode = '23514';
    end if;
    -- Until the interval/exception workflow is implemented, only ordinary present/absent writes.
    if not exists (select 1 from public.at_statuses s where s.organization_id = p_org and s.id = p_status
        and not s.archived and s.code_key in ('present','absent'))
       or not exists (select 1 from public.at_status_history h where h.organization_id = p_org
        and h.status_id = p_status and h.effective_date <= p_date) then
        raise exception 'status not eligible' using errcode = '23514';
    end if;
    if exists (select 1 from public.at_leave_permission_members m join public.at_leave_permission_grants g
        on g.organization_id = m.organization_id and g.id = m.grant_id
        where m.organization_id = p_org and m.employee_id = p_employee and p_date between g.start_date and g.end_date) then
        raise exception 'grant conflict' using errcode = '23514';
    end if;
    select a.revision, a.status_id into prior_revision, prior_status from public.at_attendance a
        where a.organization_id = p_org and a.employee_id = p_employee and a.official_date = p_date;
    if coalesce(prior_revision, 0) <> p_expected then raise exception 'revision conflict' using errcode = '40001'; end if;
    if prior_revision is not null and not exists (select 1 from public.at_statuses s
        where s.organization_id = p_org and s.id = prior_status and s.code_key in ('present','absent')) then
        raise exception 'existing status requires review' using errcode = '23514';
    end if;
    if (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date <> today then
        raise exception 'official day changed' using errcode = '40001';
    end if;
    if prior_revision is null then
        insert into public.at_attendance(organization_id, employee_id, official_date, status_id, revision)
        values(p_org, p_employee, p_date, p_status, 1);
    else
        update public.at_attendance set status_id = p_status, revision = p_expected + 1
        where organization_id = p_org and employee_id = p_employee and official_date = p_date and revision = p_expected;
        if not found then raise exception 'revision conflict' using errcode = '40001'; end if;
    end if;
    insert into public.at_audit_logs(organization_id, actor_user_id, action_name, target_employee_id)
        values(p_org, p_actor, 'attendance_sync', p_employee) returning id into written_audit;
    insert into at_private.attendance_receipts(organization_id, operation_id, actor_user_id, employee_id,
        official_date, status_id, expected_revision, revision, content_digest, audit_id)
        values(p_org, p_operation, p_actor, p_employee, p_date, p_status, p_expected, p_expected + 1, digest, written_audit)
        returning * into receipt;
    return receipt;
end;
$$;
revoke all on function at_private.apply_attendance_sync(uuid, uuid, uuid, date, uuid, bigint, text)
    from public, anon, authenticated, service_role;
commit;
