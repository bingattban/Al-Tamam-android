-- Apply after schema_rollover_sync.sql, in a disposable database only.
-- Pilot: resolve an explicitly reviewed, contiguous chain of pending rows at revision 1.
begin;
create table at_private.pending_resolution_receipts (
    organization_id uuid not null,
    operation_id uuid not null,
    actor_user_id uuid not null,
    employee_id uuid not null,
    first_date date not null,
    through_date date not null,
    reviewed_today date not null,
    pending_status_id uuid not null,
    new_status_id uuid not null,
    origin_grant_id uuid not null,
    boundary_revision bigint check (boundary_revision > 0),
    reason text not null check (char_length(reason)<=4000),
    audit_id uuid not null,
    created_at timestamptz not null default now(),
    primary key (organization_id,operation_id),
    check (first_date between reviewed_today-9 and through_date and through_date<=reviewed_today),
    check ((through_date=reviewed_today) = (boundary_revision is null)),
    check (pending_status_id<>new_status_id),
    foreign key (organization_id,actor_user_id) references public.at_memberships(organization_id,user_id),
    foreign key (organization_id,employee_id,first_date) references public.at_attendance(organization_id,employee_id,official_date),
    foreign key (organization_id,employee_id,through_date) references public.at_attendance(organization_id,employee_id,official_date),
    foreign key (organization_id,origin_grant_id,employee_id) references public.at_leave_permission_members(organization_id,grant_id,employee_id),
    foreign key (organization_id,pending_status_id) references public.at_statuses(organization_id,id),
    foreign key (organization_id,new_status_id) references public.at_statuses(organization_id,id),
    foreign key (organization_id,audit_id) references public.at_audit_logs(organization_id,id)
);
alter table at_private.pending_resolution_receipts enable row level security;
revoke all on table at_private.pending_resolution_receipts from public,anon,authenticated,service_role;
create trigger at_pending_resolution_immutable before update or delete on at_private.pending_resolution_receipts
    for each row execute function public.at_reject_immutable_change();
create function at_private.resolve_pending_sync(
    p_org uuid,p_actor uuid,p_operation uuid,p_employee uuid,p_first date,p_through date,
    p_reviewed_today date,p_pending uuid,p_new uuid,p_origin uuid,p_boundary_revision bigint,p_reason text
) returns at_private.pending_resolution_receipts
language plpgsql volatile security invoker set search_path = '' as $$
declare
    receipt at_private.pending_resolution_receipts%rowtype;
    origin public.at_leave_permission_grants%rowtype;
    prior public.at_attendance%rowtype;
    day_record public.at_attendance%rowtype;
    today date;
    d date;
    target_month date;
    month_end date;
    expected_state text;
    actual_state text;
    audit_key uuid;
    affected integer;
begin
    if p_org is null or p_actor is null or p_operation is null or p_employee is null
        or p_first is null or p_through is null or p_reviewed_today is null
        or p_reviewed_today not between date '0001-01-11' and date '9999-12-31'
        or p_first not between p_reviewed_today-9 and p_through or p_through>p_reviewed_today
        or p_pending is null or p_new is null or p_pending=p_new or p_origin is null
        or ((p_through=p_reviewed_today) <> (p_boundary_revision is null))
        or (p_boundary_revision is not null and p_boundary_revision<=0)
        or p_reason is null or char_length(p_reason)>4000 then
        raise exception 'invalid pending resolution' using errcode='22023';
    end if;
    if pg_catalog.current_setting('transaction_isolation') <> 'read committed' then
        raise exception 'pilot requires read committed' using errcode='25000'; end if;
    lock table public.at_organizations,public.at_memberships,public.at_employees,
        public.at_employee_history,public.at_statuses,public.at_status_history,public.at_months,
        public.at_leave_permission_grants,public.at_leave_permission_members, at_private.grant_receipts, at_private.grant_receipt_members in share mode nowait;
    lock table public.at_attendance,public.at_audit_logs,at_private.pending_resolution_receipts in share row exclusive mode nowait;
    if not exists(select 1 from public.at_memberships m join public.at_organizations o on o.id=m.organization_id
        where m.organization_id=p_org and m.user_id=p_actor and m.active and o.active and m.role in ('super_admin','admin')) then
        raise exception 'pending resolution not authorized' using errcode='42501'; end if;
    select r.* into receipt from at_private.pending_resolution_receipts r where r.organization_id=p_org and r.operation_id=p_operation;
    if found then
        if receipt.actor_user_id<>p_actor or receipt.employee_id<>p_employee or receipt.first_date<>p_first
            or receipt.through_date<>p_through or receipt.reviewed_today<>p_reviewed_today
            or receipt.pending_status_id<>p_pending or receipt.new_status_id<>p_new or receipt.origin_grant_id<>p_origin
            or receipt.boundary_revision is distinct from p_boundary_revision or receipt.reason<>p_reason then
            raise exception 'pending resolution replay mismatch' using errcode='23514'; end if;
        -- Every day must still exist at revision 2 with the resolved status, or a
        -- later revision. Replaying a historical receipt never rewrites the chain.
        if (select count(*) from public.at_attendance a where a.organization_id=p_org
            and a.employee_id=p_employee and a.official_date between p_first and p_through
            and (a.revision>2 or (a.revision=2 and a.status_id=p_new)))<>p_through-p_first+1
            or not exists(select 1 from public.at_audit_logs l where l.organization_id=p_org
                and l.id=receipt.audit_id and l.actor_user_id=p_actor and l.target_employee_id=p_employee
                and l.action_name='pending_resolution_sync') then
            raise exception 'pending receipt inconsistent' using errcode='23514'; end if;
        return receipt;
    end if;
    today:=(pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date;
    if today<>p_reviewed_today then raise exception 'pending preview expired' using errcode='40001'; end if;
    if not exists(select 1 from public.at_employees e where e.organization_id=p_org and e.id=p_employee
        and e.active and e.joined_date<p_first and (e.removed_date is null or e.removed_date>today)) then
        raise exception 'employee not eligible' using errcode='23514'; end if;
    if not exists(select 1 from public.at_statuses s where s.organization_id=p_org and s.id=p_pending and s.code_key='pending_confirm' and not s.archived)
        or not exists(select 1 from public.at_statuses s where s.organization_id=p_org and s.id=p_new and s.code_key in ('present','absent') and not s.archived) then
        raise exception 'pending resolution status not eligible' using errcode='23514'; end if;
    select g.* into origin from public.at_leave_permission_grants g join public.at_leave_permission_members m
        on m.organization_id=g.organization_id and m.grant_id=g.id where g.organization_id=p_org and g.id=p_origin
        and m.employee_id=p_employee and g.is_frozen and g.end_date<p_first;
    if not found then raise exception 'pending origin not confirmed' using errcode='23514'; end if;
    -- Count all covering grants, including unfrozen ones, at the historical origin.
    if (select count(*) from public.at_leave_permission_members m join public.at_leave_permission_grants g
        on g.organization_id=m.organization_id and g.id=m.grant_id where m.organization_id=p_org
        and m.employee_id=p_employee and origin.end_date between g.start_date and g.end_date)<>1 then
        raise exception 'ambiguous pending origin grant' using errcode='23514'; end if;
    if not at_private.has_grant_member_audit(p_org,p_origin,p_employee) then
        raise exception 'pending origin audit not confirmed' using errcode='23514'; end if;
    select a.* into prior from public.at_attendance a where a.organization_id=p_org and a.employee_id=p_employee and a.official_date=p_first-1;
    if not found then raise exception 'missing pending predecessor' using errcode='23514'; end if;
    if origin.end_date=p_first-1 then
        if not exists(select 1 from public.at_statuses s where s.organization_id=p_org and s.id=prior.status_id and s.code_key=origin.grant_type) then
            raise exception 'pending origin predecessor mismatch' using errcode='23514'; end if;
    elsif prior.status_id<>p_pending or not exists(select 1 from at_private.rollover_provenance r
        where r.organization_id=p_org and r.employee_id=p_employee and r.official_date=p_first-1
        and r.revision=prior.revision and r.status_id=p_pending and r.source_type='smart_pending'
        and r.grant_id=p_origin and r.pending_origin_type=origin.grant_type
        and exists(select 1 from public.at_audit_logs l where l.organization_id=r.organization_id
            and l.id=r.audit_id and l.target_employee_id=r.employee_id
            and l.action_name='rollover_sync' and l.actor_user_id is not null)) then
        raise exception 'pending predecessor not proven' using errcode='23514'; end if;
    -- A short chain must stop at a reviewed independent anchor, not an arbitrary gap.
    if p_through<today and not exists(select 1 from public.at_attendance a
        where a.organization_id=p_org and a.employee_id=p_employee and a.official_date=p_through+1 and a.revision=p_boundary_revision
        and (select count(*) from public.at_leave_permission_members cm join public.at_leave_permission_grants cg
            on cg.organization_id=cm.organization_id and cg.id=cm.grant_id where cm.organization_id=p_org
            and cm.employee_id=p_employee and a.official_date between cg.start_date and cg.end_date)<=1
        and (exists(select 1 from public.at_leave_permission_members m join public.at_leave_permission_grants g
            on g.organization_id=m.organization_id and g.id=m.grant_id join public.at_statuses s
            on s.organization_id=a.organization_id and s.id=a.status_id and s.code_key=g.grant_type
            where m.organization_id=p_org and m.employee_id=p_employee and g.is_frozen and a.official_date between g.start_date and g.end_date
            and at_private.has_grant_member_audit(g.organization_id,g.id,m.employee_id))
        or exists(select 1 from at_private.attendance_receipts r where r.organization_id=p_org and r.employee_id=p_employee
            and r.official_date=a.official_date and r.status_id=a.status_id and r.revision=a.revision
            and exists (select 1 from public.at_audit_logs l where l.organization_id=r.organization_id
                and l.id=r.audit_id and l.actor_user_id=r.actor_user_id and l.target_employee_id=r.employee_id
                and l.action_name='attendance_sync'))
        or exists(select 1 from at_private.correction_receipts r where r.organization_id=p_org and r.employee_id=p_employee
            and r.official_date=a.official_date and r.new_status_id=a.status_id and r.revision=a.revision
            and exists(select 1 from public.at_audit_logs l where l.organization_id=r.organization_id
                and l.id=r.audit_id and l.actor_user_id=r.actor_user_id and l.target_employee_id=r.employee_id
                and l.action_name=case when r.exceptional then 'exceptional_correction_sync' else 'correction_sync' end))
        or exists(select 1 from at_private.pending_resolution_receipts r where r.organization_id=p_org and r.employee_id=p_employee
            and r.first_date=a.official_date and r.new_status_id=a.status_id and a.revision=2
            and exists(select 1 from public.at_audit_logs l where l.organization_id=r.organization_id
                and l.id=r.audit_id and l.actor_user_id=r.actor_user_id and l.target_employee_id=r.employee_id
                and l.action_name='pending_resolution_sync')))) then
        raise exception 'pending boundary not confirmed' using errcode='23514'; end if;
    d:=p_first;
    while d<=p_through loop
        target_month:=pg_catalog.date_trunc('month',d::timestamp)::date;
        month_end:=(target_month+interval '1 month'-interval '1 day')::date;
        expected_state:=case when month_end>=today then 'OPEN' when today-month_end<=9 then 'PRELIM_CLOSED' else 'LOCKED' end;
        select m.state into actual_state from public.at_months m where m.organization_id=p_org and m.month_start=target_month;
        if actual_state is distinct from expected_state or actual_state not in ('OPEN','PRELIM_CLOSED') then
            raise exception 'pending month denied' using errcode='23514'; end if;
        if exists(select 1 from public.at_leave_permission_members m join public.at_leave_permission_grants g
            on g.organization_id=m.organization_id and g.id=m.grant_id where m.organization_id=p_org
            and m.employee_id=p_employee and d between g.start_date and g.end_date) then
            raise exception 'pending day covered by grant' using errcode='23514'; end if;
        if not exists(select 1 from public.at_employee_history h where h.organization_id=p_org and h.employee_id=p_employee and h.effective_date<=d)
            or (select count(distinct h.status_id) from public.at_status_history h where h.organization_id=p_org and h.status_id in (p_pending,p_new) and h.effective_date<=d)<>2 then
            raise exception 'pending historical identity not confirmed' using errcode='23514'; end if;
        select a.* into day_record from public.at_attendance a where a.organization_id=p_org and a.employee_id=p_employee and a.official_date=d;
        if not found or day_record.status_id<>p_pending or day_record.revision<>1
            or not exists(select 1 from at_private.rollover_provenance r where r.organization_id=p_org and r.employee_id=p_employee
                and r.official_date=d and r.revision=day_record.revision and r.status_id=p_pending and r.source_type='smart_pending'
                and r.grant_id=p_origin and r.pending_origin_type=origin.grant_type and r.previous_revision=prior.revision
                and exists(select 1 from public.at_audit_logs l where l.organization_id=r.organization_id
                    and l.id=r.audit_id and l.target_employee_id=r.employee_id
                    and l.action_name='rollover_sync' and l.actor_user_id is not null)) then
            raise exception 'pending chain changed or incomplete' using errcode='40001'; end if;
        prior:=day_record;
        d:=d+1;
    end loop;
    if (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date<>today then
        raise exception 'official day changed' using errcode='40001'; end if;
    update public.at_attendance set status_id=p_new,revision=2 where organization_id=p_org and employee_id=p_employee
        and official_date between p_first and p_through and status_id=p_pending and revision=1;
    get diagnostics affected = row_count;
    if affected<>p_through-p_first+1 then raise exception 'pending revision conflict' using errcode='40001'; end if;
    insert into public.at_audit_logs(organization_id,actor_user_id,action_name,target_employee_id)
        values(p_org,p_actor,'pending_resolution_sync',p_employee) returning id into audit_key;
    insert into at_private.pending_resolution_receipts(organization_id,operation_id,actor_user_id,employee_id,first_date,through_date,
        reviewed_today,pending_status_id,new_status_id,origin_grant_id,boundary_revision,reason,audit_id)
        values(p_org,p_operation,p_actor,p_employee,p_first,p_through,p_reviewed_today,p_pending,p_new,p_origin,p_boundary_revision,p_reason,audit_key)
        returning * into receipt;
    -- A new mutation must not cross the official-day boundary during writes.
    if (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date <> today then
        raise exception 'official day changed' using errcode = '40001';
    end if;
    return receipt;
end;
$$;
revoke all on function at_private.resolve_pending_sync(uuid,uuid,uuid,uuid,date,date,date,uuid,uuid,uuid,bigint,text)
    from public,anon,authenticated,service_role;
commit;
