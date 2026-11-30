-- Owner-only insert-only rollover pilot. Apply after schema_correction_sync.sql.
-- No scheduler/API access. Each call handles one employee/day, preserving existing rows.
begin;
create table at_private.rollover_provenance (
    organization_id uuid not null,
    employee_id uuid not null,
    official_date date not null,
    status_id uuid not null,
    revision bigint not null check (revision = 1),
    source_type text not null check (source_type in ('grant_auto','auto_rollover','smart_pending')),
    grant_id uuid,
    pending_origin_type text check (pending_origin_type in ('leave','permission')),
    previous_revision bigint check (previous_revision > 0),
    audit_id uuid not null,
    primary key (organization_id,employee_id,official_date,revision),
    check ((source_type = 'smart_pending') = (pending_origin_type is not null)),
    check ((source_type = 'auto_rollover' and grant_id is null and previous_revision is not null)
        or (source_type = 'grant_auto' and grant_id is not null and previous_revision is null)
        or (source_type = 'smart_pending' and grant_id is not null and previous_revision is not null)),
    foreign key (organization_id,employee_id,official_date) references public.at_attendance(organization_id,employee_id,official_date),
    foreign key (organization_id,status_id) references public.at_statuses(organization_id,id),
    foreign key (organization_id,grant_id,employee_id) references public.at_leave_permission_members(organization_id,grant_id,employee_id),
    foreign key (organization_id,audit_id) references public.at_audit_logs(organization_id,id)
);
alter table at_private.rollover_provenance enable row level security;
revoke all on table at_private.rollover_provenance from public,anon,authenticated,service_role;
create trigger at_rollover_provenance_immutable before update or delete on at_private.rollover_provenance
    for each row execute function public.at_reject_immutable_change();
create function at_private.apply_rollover_sync(p_org uuid,p_actor uuid,p_employee uuid,p_date date)
returns boolean language plpgsql volatile security invoker set search_path = '' as $$
declare
    today date;
    target_month date;
    month_end date;
    month_state text;
    expected_state text;
    selected_grant public.at_leave_permission_grants%rowtype;
    prev public.at_attendance%rowtype;
    prior_origin at_private.rollover_provenance%rowtype;
    next_status uuid;
    previous_code text;
    source_kind text;
    origin_kind text;
    origin_grant uuid;
    previous_rev bigint;
    audit_key uuid;
    grant_count bigint;
begin
    if p_org is null or p_actor is null or p_employee is null or p_date is null
        or p_date not between date '0001-01-02' and date '9999-12-31' then
        raise exception 'invalid rollover request' using errcode='22023';
    end if;
    if pg_catalog.current_setting('transaction_isolation') <> 'read committed' then
        raise exception 'pilot requires read committed' using errcode='25000';
    end if;
    lock table public.at_organizations,public.at_memberships,public.at_employees,
        public.at_employee_history,public.at_statuses,public.at_status_history,public.at_months,
        public.at_leave_permission_grants,public.at_leave_permission_members, at_private.grant_receipts, at_private.grant_receipt_members in share mode nowait;
    lock table public.at_attendance,public.at_audit_logs,at_private.rollover_provenance in share row exclusive mode nowait;
    if not exists (select 1 from public.at_memberships m join public.at_organizations o on o.id=m.organization_id
        where m.organization_id=p_org and m.user_id=p_actor and m.active and o.active and m.role in ('super_admin','admin')) then
        raise exception 'rollover not authorized' using errcode='42501';
    end if;
    today := (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date;
    if p_date > today then raise exception 'future rollover denied' using errcode='23514'; end if;
    if not exists (select 1 from public.at_employees e where e.organization_id=p_org and e.id=p_employee
        and e.active and e.joined_date<=p_date and (e.removed_date is null or e.removed_date>today))
        or not exists (select 1 from public.at_employee_history h where h.organization_id=p_org
            and h.employee_id=p_employee and h.effective_date<=p_date) then
        raise exception 'employee history not confirmed' using errcode='23514';
    end if;
    -- Existing manual/grant rows remain independent anchors. If rollover provenance
    -- exists, validate its historical status and audit before reporting a no-op.
    -- A different authorized administrator may retry; the original actor need not match.
    if exists (select 1 from public.at_attendance a where a.organization_id=p_org and a.employee_id=p_employee
        and a.official_date=p_date) then
        if exists (select 1 from at_private.rollover_provenance r
            where r.organization_id=p_org and r.employee_id=p_employee and r.official_date=p_date
            and (not exists (select 1 from public.at_attendance a where a.organization_id=r.organization_id
                and a.employee_id=r.employee_id and a.official_date=r.official_date
                and (a.revision>r.revision or (a.revision=r.revision and a.status_id=r.status_id)))
                or not exists (select 1 from public.at_audit_logs l where l.organization_id=r.organization_id
                    and l.id=r.audit_id and l.target_employee_id=r.employee_id
                    and l.action_name='rollover_sync' and l.actor_user_id is not null)
                or (r.grant_id is not null and not at_private.has_grant_member_audit(r.organization_id,r.grant_id,r.employee_id)))) then
            raise exception 'rollover provenance inconsistent' using errcode='23514'; end if;
        if (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date<>today then
            raise exception 'official day changed' using errcode='40001'; end if;
        return false;
    end if;
    target_month := pg_catalog.date_trunc('month',p_date::timestamp)::date;
    month_end := (target_month+interval '1 month'-interval '1 day')::date;
    expected_state := case when month_end>=today then 'OPEN' when today-month_end<=9 then 'PRELIM_CLOSED' else 'LOCKED' end;
    select m.state into month_state from public.at_months m where m.organization_id=p_org and m.month_start=target_month;
    if p_date<today-9 or month_state is distinct from expected_state or month_state not in ('OPEN','PRELIM_CLOSED') then
        raise exception 'rollover month or window denied' using errcode='23514';
    end if;
    -- Do not fill a gap behind unknown/manual descendants. Pre-materialized frozen grants are independent anchors.
    if exists (select 1 from public.at_attendance a where a.organization_id=p_org and a.employee_id=p_employee
        and a.official_date>p_date and not exists (select 1 from public.at_leave_permission_members m
        join public.at_leave_permission_grants g on g.organization_id=m.organization_id and g.id=m.grant_id
        join public.at_statuses s on s.organization_id=a.organization_id and s.id=a.status_id and s.code_key=g.grant_type
        where m.organization_id=a.organization_id and m.employee_id=a.employee_id and g.is_frozen
        and a.official_date between g.start_date and g.end_date
        and at_private.has_grant_member_audit(g.organization_id,g.id,m.employee_id)
        and (select count(*) from public.at_leave_permission_members cm join public.at_leave_permission_grants cg
            on cg.organization_id=cm.organization_id and cg.id=cm.grant_id
            where cm.organization_id=a.organization_id and cm.employee_id=a.employee_id
            and a.official_date between cg.start_date and cg.end_date)=1)) then
        raise exception 'downstream attendance requires review' using errcode='23514';
    end if;
    select count(*) into grant_count from public.at_leave_permission_members m join public.at_leave_permission_grants g
        on g.organization_id=m.organization_id and g.id=m.grant_id where m.organization_id=p_org
        and m.employee_id=p_employee and p_date between g.start_date and g.end_date;
    if grant_count>1 then raise exception 'ambiguous covering grant' using errcode='23514'; end if;
    if grant_count=1 then
        select g.* into selected_grant from public.at_leave_permission_members m join public.at_leave_permission_grants g
            on g.organization_id=m.organization_id and g.id=m.grant_id where m.organization_id=p_org
            and m.employee_id=p_employee and p_date between g.start_date and g.end_date;
        if not selected_grant.is_frozen then raise exception 'unfrozen covering grant' using errcode='23514'; end if;
        if not at_private.has_grant_member_audit(p_org,selected_grant.id,p_employee) then
            raise exception 'covering grant audit not confirmed' using errcode='23514'; end if;
        source_kind:='grant_auto'; origin_grant:=selected_grant.id;
        select s.id into next_status from public.at_statuses s where s.organization_id=p_org
            and s.code_key=selected_grant.grant_type and not s.archived;
    else
        -- Require an actual preceding service day; never invent a first-day status.
        if not exists (select 1 from public.at_employees e where e.organization_id=p_org and e.id=p_employee
            and e.joined_date<p_date) then raise exception 'missing first-day approval' using errcode='23514'; end if;
        select a.* into prev from public.at_attendance a where a.organization_id=p_org and a.employee_id=p_employee
            and a.official_date=p_date-1;
        if not found then raise exception 'missing previous attendance' using errcode='23514'; end if;
        previous_rev:=prev.revision;
        select s.code_key into previous_code from public.at_statuses s where s.organization_id=p_org and s.id=prev.status_id;
        select count(*) into grant_count from public.at_leave_permission_members m join public.at_leave_permission_grants g
            on g.organization_id=m.organization_id and g.id=m.grant_id where m.organization_id=p_org
            and m.employee_id=p_employee and p_date-1 between g.start_date and g.end_date;
        if grant_count>1 then raise exception 'ambiguous preceding grant' using errcode='23514'; end if;
        if grant_count=1 then
            select g.* into selected_grant from public.at_leave_permission_members m join public.at_leave_permission_grants g
                on g.organization_id=m.organization_id and g.id=m.grant_id where m.organization_id=p_org
                and m.employee_id=p_employee and p_date-1 between g.start_date and g.end_date;
            if not selected_grant.is_frozen or selected_grant.end_date<>p_date-1
                or previous_code is distinct from selected_grant.grant_type then
                raise exception 'preceding grant inconsistent' using errcode='23514'; end if;
            if not at_private.has_grant_member_audit(p_org,selected_grant.id,p_employee) then
                raise exception 'preceding grant audit not confirmed' using errcode='23514'; end if;
            source_kind:='smart_pending'; origin_kind:=selected_grant.grant_type; origin_grant:=selected_grant.id;
        elsif previous_code='pending_confirm' then
            select r.* into prior_origin from at_private.rollover_provenance r where r.organization_id=p_org
                and r.employee_id=p_employee and r.official_date=p_date-1 and r.revision=prev.revision
                and r.status_id=prev.status_id and r.source_type='smart_pending'
                and exists (select 1 from public.at_audit_logs l where l.organization_id=r.organization_id
                    and l.id=r.audit_id and l.target_employee_id=r.employee_id
                    and l.action_name='rollover_sync' and l.actor_user_id is not null);
            if not found then raise exception 'unknown pending origin' using errcode='23514'; end if;
            -- Revalidate the historical grant even when the immediate predecessor was pending.
            select g.* into selected_grant from public.at_leave_permission_grants g join public.at_leave_permission_members m
                on m.organization_id=g.organization_id and m.grant_id=g.id where g.organization_id=p_org
                and g.id=prior_origin.grant_id and m.employee_id=p_employee and g.is_frozen
                and g.grant_type=prior_origin.pending_origin_type and g.end_date<p_date-1;
            if not found then raise exception 'pending historical grant inconsistent' using errcode='23514'; end if;
            select count(*) into grant_count from public.at_leave_permission_members m join public.at_leave_permission_grants g
                on g.organization_id=m.organization_id and g.id=m.grant_id where m.organization_id=p_org
                and m.employee_id=p_employee and selected_grant.end_date between g.start_date and g.end_date;
            if grant_count<>1 then raise exception 'ambiguous historical pending grant' using errcode='23514'; end if;
            if not at_private.has_grant_member_audit(p_org,selected_grant.id,p_employee) then
                raise exception 'historical grant audit not confirmed' using errcode='23514'; end if;
            source_kind:='smart_pending'; origin_kind:=prior_origin.pending_origin_type; origin_grant:=prior_origin.grant_id;
        elsif previous_code in ('present','absent') then
            source_kind:='auto_rollover'; next_status:=prev.status_id;
        elsif previous_code = 'custom_' || pg_catalog.left(prev.status_id::text,8) then
            -- Local custom identifiers derive from their UUID. Archiving blocks new selection,
            -- not continuity of an existing historical status. Require its preceding definition.
            if not exists (select 1 from public.at_status_history h where h.organization_id=p_org
                and h.status_id=prev.status_id and h.effective_date<=p_date-1) then
                raise exception 'preceding custom status history not confirmed' using errcode='23514'; end if;
            source_kind:='auto_rollover'; next_status:=prev.status_id;
        else
            raise exception 'unsupported preceding status requires review' using errcode='23514';
        end if;
        if source_kind='smart_pending' then
            select s.id into next_status from public.at_statuses s where s.organization_id=p_org
                and s.code_key='pending_confirm' and not s.archived;
        end if;
    end if;
    if next_status is null or not exists (select 1 from public.at_status_history h where h.organization_id=p_org
        and h.status_id=next_status and h.effective_date<=p_date) then
        raise exception 'rollover status history not confirmed' using errcode='23514'; end if;
    if (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date<>today then
        raise exception 'official day changed' using errcode='40001'; end if;
    insert into public.at_attendance(organization_id,employee_id,official_date,status_id,revision)
        values(p_org,p_employee,p_date,next_status,1);
    insert into public.at_audit_logs(organization_id,actor_user_id,action_name,target_employee_id)
        values(p_org,p_actor,'rollover_sync',p_employee) returning id into audit_key;
    insert into at_private.rollover_provenance(organization_id,employee_id,official_date,status_id,revision,
        source_type,grant_id,pending_origin_type,previous_revision,audit_id)
        values(p_org,p_employee,p_date,next_status,1,source_kind,origin_grant,origin_kind,previous_rev,audit_key);
    -- A new mutation must not cross the official-day boundary during writes.
    if (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date <> today then
        raise exception 'official day changed' using errcode = '40001';
    end if;
    return true;
end;
$$;
revoke all on function at_private.apply_rollover_sync(uuid,uuid,uuid,date) from public,anon,authenticated,service_role;
commit;
