-- Owner-only isolated correction primitive. Apply after schema_grant_sync.sql.
-- The complete downstream rollover planner is not implemented: only a verified next-day
-- frozen grant anchor (or today itself) permits a correction. No client/API access.
begin;
create table at_private.correction_receipts (
    organization_id uuid not null,
    operation_id uuid not null,
    actor_user_id uuid not null,
    employee_id uuid not null,
    official_date date not null,
    reviewed_today date not null,
    old_status_id uuid not null,
    new_status_id uuid not null,
    expected_revision bigint not null check (expected_revision > 0),
    revision bigint not null check (revision > 1 and revision - 1 = expected_revision),
    exceptional boolean not null,
    reason text not null check (char_length(reason) <= 4000 and (not exceptional or reason ~ '[^[:space:]]')),
    anchor_grant_id uuid,
    anchor_revision bigint check (anchor_revision > 0),
    audit_id uuid not null,
    created_at timestamptz not null default now(),
    primary key (organization_id, operation_id),
    check (old_status_id <> new_status_id),
    check ((anchor_grant_id is null) = (anchor_revision is null)),
    foreign key (organization_id, actor_user_id) references public.at_memberships(organization_id,user_id),
    foreign key (organization_id, employee_id,official_date) references public.at_attendance(organization_id,employee_id,official_date),
    foreign key (organization_id, old_status_id) references public.at_statuses(organization_id,id),
    foreign key (organization_id, new_status_id) references public.at_statuses(organization_id,id),
    foreign key (organization_id, anchor_grant_id) references public.at_leave_permission_grants(organization_id,id),
    foreign key (organization_id, audit_id) references public.at_audit_logs(organization_id,id)
);
alter table at_private.correction_receipts enable row level security;
revoke all on table at_private.correction_receipts from public, anon, authenticated, service_role;
create trigger at_correction_receipt_immutable before update or delete on at_private.correction_receipts
    for each row execute function public.at_reject_immutable_change();
create function at_private.apply_correction_sync(
    p_org uuid, p_actor uuid, p_operation uuid, p_employee uuid, p_date date,
    p_reviewed_today date, p_old uuid, p_new uuid, p_expected bigint,
    p_exceptional boolean, p_reason text, p_anchor uuid, p_anchor_revision bigint
) returns at_private.correction_receipts
language plpgsql volatile security invoker set search_path = '' as $$
declare
    result at_private.correction_receipts%rowtype;
    actor_role text;
    today date;
    target_month date;
    month_end date;
    month_state text;
    expected_state text;
    audit_key uuid;
begin
    if p_org is null or p_actor is null or p_operation is null or p_employee is null
        or p_date is null or p_reviewed_today is null or p_old is null or p_new is null or p_old = p_new
        or p_date not between date '0001-01-01' and date '9999-12-31'
        or p_reviewed_today not between date '0001-01-01' and date '9999-12-31'
        or p_expected is null or p_expected <= 0 or p_expected = 9223372036854775807
        or p_exceptional is null or p_reason is null or char_length(p_reason) > 4000
        or (p_exceptional and p_reason !~ '[^[:space:]]')
        or ((p_anchor is null) <> (p_anchor_revision is null))
        or (p_anchor_revision is not null and p_anchor_revision <= 0) then
        raise exception 'invalid correction request' using errcode = '22023';
    end if;
    if pg_catalog.current_setting('transaction_isolation') <> 'read committed' then
        raise exception 'pilot requires read committed' using errcode = '25000';
    end if;
    lock table public.at_organizations, public.at_memberships, public.at_employees,
        public.at_employee_history, public.at_statuses, public.at_status_history, public.at_months,
        public.at_leave_permission_grants, public.at_leave_permission_members, at_private.grant_receipts, at_private.grant_receipt_members in share mode nowait;
    lock table public.at_attendance, public.at_audit_logs, at_private.correction_receipts
        in share row exclusive mode nowait;
    select m.role into actor_role from public.at_memberships m join public.at_organizations o
        on o.id = m.organization_id where m.organization_id = p_org and m.user_id = p_actor
        and m.active and o.active;
    if actor_role is null or actor_role not in ('super_admin','admin')
        or (p_exceptional and actor_role <> 'super_admin') then
        raise exception 'correction not authorized' using errcode = '42501';
    end if;
    select r.* into result from at_private.correction_receipts r
        where r.organization_id = p_org and r.operation_id = p_operation;
    if found then
        if result.actor_user_id <> p_actor or result.employee_id <> p_employee or result.official_date <> p_date
            or result.reviewed_today <> p_reviewed_today or result.old_status_id <> p_old or result.new_status_id <> p_new
            or result.expected_revision <> p_expected or result.exceptional <> p_exceptional or result.reason <> p_reason
            or result.anchor_grant_id is distinct from p_anchor or result.anchor_revision is distinct from p_anchor_revision then
            raise exception 'correction replay mismatch' using errcode = '23514';
        end if;
        -- A historical receipt remains valid after later revisions, but never after a
        -- revision rewind or a different status at its own revision.
        if not exists (select 1 from public.at_attendance a where a.organization_id = p_org
            and a.employee_id = p_employee and a.official_date = p_date
            and (a.revision > result.revision or (a.revision = result.revision and a.status_id = result.new_status_id)))
            or not exists (select 1 from public.at_audit_logs l where l.organization_id = p_org
                and l.id = result.audit_id and l.actor_user_id = p_actor and l.target_employee_id = p_employee
                and l.action_name = case when p_exceptional then 'exceptional_correction_sync' else 'correction_sync' end) then
            raise exception 'correction receipt inconsistent' using errcode = '23514';
        end if;
        return result;
    end if;
    today := (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date;
    if p_reviewed_today <> today then raise exception 'correction preview expired' using errcode = '40001'; end if;
    if p_date > today then raise exception 'future correction' using errcode = '23514'; end if;
    target_month := pg_catalog.date_trunc('month',p_date::timestamp)::date;
    month_end := (target_month + interval '1 month' - interval '1 day')::date;
    expected_state := case when month_end >= today then 'OPEN' when today - month_end <= 9 then 'PRELIM_CLOSED' else 'LOCKED' end;
    select m.state into month_state from public.at_months m where m.organization_id = p_org and m.month_start = target_month;
    if month_state is distinct from expected_state or (p_exceptional and month_state <> 'LOCKED')
        or (not p_exceptional and (p_date < today - 9 or month_state not in ('OPEN','PRELIM_CLOSED'))) then
        raise exception 'correction month or window denied' using errcode = '23514';
    end if;
    -- The pilot only handles active employees with historical identity, and ordinary states.
    if not exists (select 1 from public.at_employees e where e.organization_id = p_org and e.id = p_employee
        and e.active and e.joined_date <= p_date and (e.removed_date is null or e.removed_date > today))
        or not exists (select 1 from public.at_employee_history h where h.organization_id = p_org
            and h.employee_id = p_employee and h.effective_date <= p_date) then
        raise exception 'employee history not confirmed' using errcode = '23514';
    end if;
    if (select count(*) from public.at_statuses s where s.organization_id = p_org and s.id in (p_old,p_new)
        and s.code_key in ('present','absent') and not s.archived and exists (select 1 from public.at_status_history h
            where h.organization_id = p_org and h.status_id = s.id and h.effective_date <= p_date)) <> 2 then
        raise exception 'correction status not eligible' using errcode = '23514';
    end if;
    if exists (select 1 from public.at_leave_permission_members m join public.at_leave_permission_grants g
        on g.organization_id = m.organization_id and g.id = m.grant_id
        where m.organization_id = p_org and m.employee_id = p_employee and p_date between g.start_date and g.end_date) then
        raise exception 'approved grant protected' using errcode = '23514';
    end if;
    -- The next day must be a verified immutable grant boundary, not a guessed manual/automatic row.
    if p_date = today then
        if p_anchor is not null then raise exception 'unexpected anchor' using errcode = '22023'; end if;
    elsif p_anchor is null or (select count(*) from public.at_leave_permission_members m
        join public.at_leave_permission_grants g on g.organization_id = m.organization_id and g.id = m.grant_id
        where m.organization_id = p_org and m.employee_id = p_employee
            and p_date + 1 between g.start_date and g.end_date) <> 1 or not exists (
        select 1 from public.at_leave_permission_members m join public.at_leave_permission_grants g
            on g.organization_id = m.organization_id and g.id = m.grant_id
        join public.at_attendance a on a.organization_id = m.organization_id and a.employee_id = m.employee_id
            and a.official_date = p_date + 1 and a.revision = p_anchor_revision
        join public.at_statuses s on s.organization_id = a.organization_id and s.id = a.status_id and s.code_key = g.grant_type
        where m.organization_id = p_org and m.employee_id = p_employee and g.id = p_anchor and g.is_frozen
            and p_date + 1 between g.start_date and g.end_date
            and at_private.has_grant_member_audit(g.organization_id,g.id,m.employee_id)
    ) then raise exception 'downstream recalculation requires review' using errcode = '23514'; end if;
    if (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date <> today then
        raise exception 'official day changed' using errcode = '40001';
    end if;
    update public.at_attendance set status_id = p_new, revision = p_expected + 1
        where organization_id = p_org and employee_id = p_employee and official_date = p_date
            and revision = p_expected and status_id = p_old;
    if not found then raise exception 'correction revision conflict' using errcode = '40001'; end if;
    insert into public.at_audit_logs(organization_id,actor_user_id,action_name,target_employee_id)
        values(p_org,p_actor,case when p_exceptional then 'exceptional_correction_sync' else 'correction_sync' end,p_employee)
        returning id into audit_key;
    insert into at_private.correction_receipts(organization_id,operation_id,actor_user_id,employee_id,official_date,
        reviewed_today,old_status_id,new_status_id,expected_revision,revision,exceptional,reason,anchor_grant_id,anchor_revision,audit_id)
        values(p_org,p_operation,p_actor,p_employee,p_date,p_reviewed_today,p_old,p_new,p_expected,p_expected+1,
            p_exceptional,p_reason,p_anchor,p_anchor_revision,audit_key) returning * into result;
    -- A new mutation must not cross the official-day boundary during writes.
    if (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date <> today then
        raise exception 'official day changed' using errcode = '40001';
    end if;
    return result;
end;
$$;
revoke all on function at_private.apply_correction_sync(uuid,uuid,uuid,uuid,date,date,uuid,uuid,bigint,boolean,text,uuid,bigint)
    from public, anon, authenticated, service_role;
commit;
