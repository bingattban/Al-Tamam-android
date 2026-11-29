-- Owner-only pilot. Apply after schema_sync.sql in a disposable database.
begin;
create table at_private.grant_receipts (
    organization_id uuid not null,
    grant_id uuid not null,
    primary key (organization_id, grant_id),
    foreign key (organization_id, grant_id) references public.at_leave_permission_grants(organization_id, id)
);
alter table at_private.grant_receipts enable row level security;
revoke all on table at_private.grant_receipts from public, anon, authenticated, service_role;
create trigger at_grant_receipt_immutable before update or delete on at_private.grant_receipts
    for each row execute function public.at_reject_immutable_change();
-- One immutable audit link per original grant beneficiary. No inferred historical links.
create table at_private.grant_receipt_members (
    organization_id uuid not null,
    grant_id uuid not null,
    employee_id uuid not null,
    audit_id uuid not null,
    primary key (organization_id, grant_id, employee_id),
    unique (organization_id, audit_id),
    foreign key (organization_id, grant_id) references at_private.grant_receipts(organization_id, grant_id),
    foreign key (organization_id, grant_id, employee_id) references public.at_leave_permission_members(organization_id, grant_id, employee_id),
    foreign key (organization_id, audit_id) references public.at_audit_logs(organization_id, id)
);
alter table at_private.grant_receipt_members enable row level security;
revoke all on table at_private.grant_receipt_members from public, anon, authenticated, service_role;
create trigger at_grant_receipt_member_immutable before update or delete on at_private.grant_receipt_members
    for each row execute function public.at_reject_immutable_change();
-- Positive historical evidence for one beneficiary; callers retain existing locks.
-- No inferred links for imported/legacy grants, and no privilege elevation.
create function at_private.has_grant_member_audit(p_org uuid,p_grant uuid,p_employee uuid)
returns boolean language sql stable security invoker set search_path = '' as $$
    select exists (
        select 1 from public.at_leave_permission_grants g
        join public.at_leave_permission_members m on m.organization_id=g.organization_id and m.grant_id=g.id
        join at_private.grant_receipts r on r.organization_id=g.organization_id and r.grant_id=g.id
        join at_private.grant_receipt_members rm on rm.organization_id=m.organization_id
            and rm.grant_id=m.grant_id and rm.employee_id=m.employee_id
        join public.at_audit_logs l on l.organization_id=rm.organization_id and l.id=rm.audit_id
        where g.organization_id=p_org and g.id=p_grant and m.employee_id=p_employee and g.is_frozen
            and l.actor_user_id=g.created_by_user_id and l.target_employee_id=m.employee_id
            and l.action_name='grant_sync'
    );
$$;
revoke all on function at_private.has_grant_member_audit(uuid,uuid,uuid) from public,anon,authenticated,service_role;

create function at_private.apply_grant_sync(
    p_org uuid, p_actor uuid, p_grant uuid, p_type text,
    p_shift uuid, p_members uuid[], p_start date, p_end date, p_reason text
) returns uuid
language plpgsql volatile security invoker set search_path = '' as $$
declare
    old_grant public.at_leave_permission_grants%rowtype;
    member_ids uuid[];
    actual_ids uuid[];
    shift_name text;
    status_key uuid;
    today date;
    day_count integer;
    linked_count integer;
begin
    if p_org is null or p_actor is null or p_grant is null or p_type is null
        or p_type not in ('leave','permission') or (p_shift is not null and p_type <> 'leave')
        or p_start is null or p_end is null or p_start < date '0001-01-01'
        or p_end > date '9999-12-31' or p_end < p_start
        or p_reason is null or char_length(p_reason) > 4000
        or p_members is null or array_ndims(p_members) is distinct from 1
        or cardinality(p_members) not between 1 and 500 then
        raise exception 'invalid grant request' using errcode = '22023';
    end if;
    day_count := p_end - p_start + 1;
    if day_count > 366 or day_count::bigint * cardinality(p_members) > 20000 then
        raise exception 'pilot grant limit exceeded' using errcode = '22023';
    end if;
    select array_agg(distinct x order by x) into member_ids from unnest(p_members) as u(x) where x is not null;
    if cardinality(member_ids) is distinct from cardinality(p_members) then
        raise exception 'duplicate or null member' using errcode = '22023';
    end if;
    if pg_catalog.current_setting('transaction_isolation') <> 'read committed' then
        raise exception 'pilot requires read committed' using errcode = '25000';
    end if;
    -- Conflicts with ordinary attendance sync and concurrent grant writes; never wait on maintenance.
    lock table public.at_organizations, public.at_memberships, public.at_employees,
        public.at_employee_history, public.at_shifts, public.at_statuses, public.at_status_history,
        public.at_months in share mode nowait;
    lock table public.at_leave_permission_grants, public.at_leave_permission_members,
        public.at_attendance, public.at_audit_logs, at_private.grant_receipts,
        at_private.grant_receipt_members in share row exclusive mode nowait;
    if not exists (select 1 from public.at_memberships m join public.at_organizations o
        on o.id = m.organization_id where m.organization_id = p_org and m.user_id = p_actor
        and m.active and o.active and m.role in ('super_admin','admin')) then
        raise exception 'grant not authorized' using errcode = '42501';
    end if;
    -- Idempotent replay: exact same actor, identifier, immutable parameters and member set.
    select g.* into old_grant from public.at_leave_permission_grants g
        where g.organization_id = p_org and g.id = p_grant;
    if found then
        select array_agg(m.employee_id order by m.employee_id) into actual_ids
            from public.at_leave_permission_members m where m.organization_id = p_org and m.grant_id = p_grant;
        if not exists (select 1 from at_private.grant_receipts r where r.organization_id = p_org and r.grant_id = p_grant)
            or not old_grant.is_frozen or old_grant.created_by_user_id is distinct from p_actor
            or old_grant.grant_type <> p_type or old_grant.source_shift_id is distinct from p_shift
            or old_grant.scope_type <> (case when p_shift is null then 'individual' else 'shift_group' end)
            or old_grant.start_date <> p_start or old_grant.end_date <> p_end
            or old_grant.reason <> p_reason or actual_ids is distinct from member_ids then
            raise exception 'grant replay mismatch' using errcode = '23514';
        end if;
        -- Verify exactly one matching audit link for every original beneficiary.
        if (select count(*) from at_private.grant_receipt_members rm join public.at_audit_logs l
            on l.organization_id = rm.organization_id and l.id = rm.audit_id
            where rm.organization_id = p_org and rm.grant_id = p_grant
            and rm.employee_id = any(member_ids) and l.target_employee_id = rm.employee_id
            and l.actor_user_id = p_actor and l.action_name = 'grant_sync') <> cardinality(member_ids) then
            raise exception 'grant receipt audit inconsistent' using errcode = '23514';
        end if;
        -- All original member-days must survive; later revisions are historical successors.
        if (select count(*) from public.at_attendance a join public.at_statuses s
            on s.organization_id = a.organization_id and s.id = a.status_id
            where a.organization_id = p_org and a.employee_id = any(member_ids)
            and a.official_date between p_start and p_end
            and (a.revision > 1 or (a.revision = 1 and s.code_key = p_type)))
            <> day_count::bigint * cardinality(member_ids) then
            raise exception 'grant receipt inconsistent' using errcode = '23514';
        end if;
        return p_grant;
    end if;
    today := (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date;
    -- This pilot does not replace existing attendance or backdate grants. Unknown months fail closed.
    if p_start < today or exists (select 1 from generate_series(0, day_count - 1) d(n)
        where not exists (select 1 from public.at_months m where m.organization_id = p_org
        and m.month_start = pg_catalog.date_trunc('month', (p_start + d.n)::timestamp)::date and m.state = 'OPEN')) then
        raise exception 'grant period requires review' using errcode = '23514';
    end if;
    if exists (select 1 from unnest(member_ids) u(id) where not exists (
        select 1 from public.at_employees e where e.organization_id = p_org and e.id = u.id
            and e.active and e.joined_date <= p_start and (e.removed_date is null or e.removed_date > p_end))
        or not exists (select 1 from public.at_employee_history h where h.organization_id = p_org
            and h.employee_id = u.id and h.effective_date <= p_start)) then
        raise exception 'grant member not eligible' using errcode = '23514';
    end if;
    if p_shift is not null then
        select s.name into shift_name from public.at_shifts s where s.organization_id = p_org and s.id = p_shift;
        select array_agg(e.id order by e.id) into actual_ids from public.at_employees e
            where e.organization_id = p_org and e.shift_id = p_shift and e.active;
        if shift_name is null or actual_ids is distinct from member_ids then
            raise exception 'shift roster changed' using errcode = '23514';
        end if;
    end if;
    if exists (select 1 from public.at_leave_permission_members m join public.at_leave_permission_grants g
        on g.organization_id = m.organization_id and g.id = m.grant_id
        where m.organization_id = p_org and m.employee_id = any(member_ids)
        and g.start_date <= p_end and g.end_date >= p_start) then
        raise exception 'overlapping grant' using errcode = '23514';
    end if;
    if exists (select 1 from public.at_attendance a where a.organization_id = p_org
        and a.employee_id = any(member_ids) and a.official_date between p_start and p_end) then
        raise exception 'existing attendance requires revision review' using errcode = '23514';
    end if;
    select s.id into status_key from public.at_statuses s where s.organization_id = p_org
        and s.code_key = p_type and not s.archived;
    if status_key is null or not exists (select 1 from public.at_status_history h
        where h.organization_id = p_org and h.status_id = status_key and h.effective_date <= p_start) then
        raise exception 'grant status not confirmed' using errcode = '23514';
    end if;
    -- SHARE table locks do not exclude a concurrent SELECT FOR UPDATE on parent rows.
    -- Reserve the existing FK parents before writes, in a fixed order; replays do not write.
    perform 1 from public.at_organizations o where o.id=p_org for key share nowait;
    perform 1 from public.at_memberships m where m.organization_id=p_org and m.user_id=p_actor for key share nowait;
    perform 1 from public.at_employees e where e.organization_id=p_org and e.id=any(member_ids)
        order by e.id for key share nowait;
    if p_shift is not null then
        perform 1 from public.at_shifts s where s.organization_id=p_org and s.id=p_shift for key share nowait;
    end if;
    perform 1 from public.at_statuses s where s.organization_id=p_org and s.id=status_key for key share nowait;
    if (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date <> today then
        raise exception 'official day changed' using errcode = '40001';
    end if;
    insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,source_shift_id,
        source_shift_name_snapshot,start_date,end_date,reason,created_by_user_id)
        values(p_org,p_grant,p_type,case when p_shift is null then 'individual' else 'shift_group' end,
            p_shift,shift_name,p_start,p_end,p_reason,p_actor);
    insert into public.at_leave_permission_members(organization_id,grant_id,employee_id)
        select p_org,p_grant,u.id from unnest(member_ids) u(id);
    insert into public.at_attendance(organization_id,employee_id,official_date,status_id,revision)
        select p_org,u.id,p_start + d.n,status_key,1 from unnest(member_ids) u(id)
        cross join generate_series(0,day_count - 1) d(n);
    update public.at_leave_permission_grants set is_frozen = true where organization_id = p_org and id = p_grant;
    insert into at_private.grant_receipts(organization_id,grant_id) values(p_org,p_grant);
    -- Capture identifiers from the actual insert, not by matching timestamps or names.
    with written_audits as (
        insert into public.at_audit_logs(organization_id,actor_user_id,action_name,target_employee_id)
            select p_org,p_actor,'grant_sync',u.id from unnest(member_ids) u(id)
            returning organization_id, target_employee_id, id
    )
    insert into at_private.grant_receipt_members(organization_id,grant_id,employee_id,audit_id)
        select organization_id,p_grant,target_employee_id,id from written_audits;
    get diagnostics linked_count = row_count;
    if linked_count <> cardinality(member_ids) then
        raise exception 'grant audit link count inconsistent' using errcode = '23514';
    end if;
    -- A new mutation must not cross the official-day boundary during writes.
    if (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date <> today then
        raise exception 'official day changed' using errcode = '40001';
    end if;
    return p_grant;
end;
$$;
revoke all on function at_private.apply_grant_sync(uuid,uuid,uuid,text,uuid,uuid[],date,date,text)
    from public, anon, authenticated, service_role;
commit;
