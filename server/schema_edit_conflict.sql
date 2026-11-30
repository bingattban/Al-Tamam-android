-- Owner-only pilot, after all prior schemas. The trusted API must verify JWTs and
-- route hosted ordinary attendance through these entry points, never legacy dispatch.
begin;
create table at_private.attendance_edit_roles (
    organization_id uuid not null, operation_id text not null,
    actor_role text not null check (actor_role in ('super_admin','admin','supervisor')),
    primary key (organization_id,operation_id),
    foreign key (organization_id,operation_id) references at_private.attendance_receipts(organization_id,operation_id)
);
alter table at_private.attendance_edit_roles enable row level security;
revoke all on table at_private.attendance_edit_roles from public,anon,authenticated,service_role;
create trigger at_edit_role_immutable before update or delete on at_private.attendance_edit_roles
for each row execute function public.at_reject_immutable_change();
create function at_private.capture_attendance_role() returns trigger
language plpgsql security invoker set search_path = '' as $$
begin
    lock table at_private.attendance_edit_roles in row exclusive mode nowait;
    insert into at_private.attendance_edit_roles(organization_id,operation_id,actor_role)
    select new.organization_id,new.operation_id,m.role from public.at_memberships m
    where m.organization_id=new.organization_id and m.user_id=new.actor_user_id and m.active;
    if not found then raise exception 'actor role unavailable' using errcode='42501'; end if;
    return new;
end; $$;
revoke all on function at_private.capture_attendance_role() from public,anon,authenticated,service_role;
create trigger at_capture_attendance_role after insert on at_private.attendance_receipts
for each row execute function at_private.capture_attendance_role();
create table at_private.attendance_edit_tickets (
    id uuid primary key default gen_random_uuid(), organization_id uuid not null,
    actor_user_id uuid not null, session_id uuid not null, employee_id uuid not null, official_date date not null,
    base_revision bigint not null check(base_revision>=0), expires_at timestamptz not null,
    reviewed_revision bigint, reviewed_status uuid, committed_operation text, committed_status uuid,
    check ((reviewed_revision is null)=(reviewed_status is null)),
    check ((committed_operation is null)=(committed_status is null)),
    foreign key (organization_id,actor_user_id) references public.at_memberships(organization_id,user_id),
    foreign key (organization_id,employee_id) references public.at_employees(organization_id,id),
    foreign key (organization_id,committed_operation) references at_private.attendance_receipts(organization_id,operation_id)
);
alter table at_private.attendance_edit_tickets enable row level security;
revoke all on table at_private.attendance_edit_tickets from public,anon,authenticated,service_role;
-- Owner-only maintenance: expiry already makes tickets unusable, even for replay.
-- Receipts, role provenance and audit rows remain immutable and independent of tickets.
create index at_edit_tickets_expiry on at_private.attendance_edit_tickets(organization_id,expires_at,id);
create function at_private.prune_expired_edit_tickets(p_org uuid,p_limit integer) returns integer
language plpgsql volatile security invoker set search_path = '' as $$
declare cutoff timestamptz := pg_catalog.clock_timestamp(); removed integer;
begin
    if p_org is null or p_limit is null or p_limit not between 1 and 1000 then
        raise exception 'invalid ticket cleanup scope or limit' using errcode='22023'; end if;
    -- Do not wait for maintenance/DDL holding an incompatible table lock.
    lock table at_private.attendance_edit_tickets in row exclusive mode nowait;
    with expired as (
        select e.id from at_private.attendance_edit_tickets e
        where e.organization_id=p_org and e.expires_at<=cutoff
        order by e.expires_at,e.id limit p_limit for update of e skip locked
    )
    delete from at_private.attendance_edit_tickets t using expired x
        where t.id=x.id and t.organization_id=p_org and t.expires_at<=cutoff;
    get diagnostics removed = row_count;
    return removed;
end; $$;
revoke all on function at_private.prune_expired_edit_tickets(uuid,integer) from public,anon,authenticated,service_role;
-- All other attendance invariants remain in apply_attendance_sync. Unknown history is never overridable.
create function at_private.conflict_override_allowed(p_actor_role text,p_previous_role text) returns boolean
language sql immutable security invoker set search_path = '' as $$
    select coalesce(p_previous_role in ('super_admin','admin','supervisor') and
       (p_actor_role='super_admin' or (p_actor_role='admin' and p_previous_role='supervisor')),false);
$$;
revoke all on function at_private.conflict_override_allowed(text,text) from public,anon,authenticated,service_role;
create function at_private.require_edit_scope(p_org uuid,p_actor uuid,p_session uuid,p_employee uuid,p_day date) returns text
language plpgsql volatile security invoker set search_path = '' as $$
declare actor_role text;
begin
    actor_role:=at_private.require_active_role(p_org,p_actor,p_session);
    if p_day is distinct from (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date then
        raise exception 'ordinary editing only for today' using errcode='23514'; end if;
    if not exists(select 1 from public.at_employees e where e.organization_id=p_org and e.id=p_employee and e.active)
       or (actor_role='supervisor' and not exists(select 1 from public.at_supervisor_scope s
           where s.organization_id=p_org and s.user_id=p_actor and s.employee_id=p_employee)) then
        raise exception 'edit scope not authorized' using errcode='42501'; end if;
    return actor_role;
end; $$;
revoke all on function at_private.require_edit_scope(uuid,uuid,uuid,uuid,date) from public,anon,authenticated,service_role;
-- Recheck wall-clock expiry and the Yemen official day at every return boundary.
create function at_private.require_fresh_edit_ticket(p_expires timestamptz,p_day date) returns void
language plpgsql volatile security invoker set search_path = '' as $$
declare checked_at timestamptz := pg_catalog.clock_timestamp();
begin
    if p_expires is null or p_expires<=checked_at then
        raise exception 'edit ticket invalid or expired' using errcode='42501'; end if;
    if p_day is distinct from (checked_at at time zone 'Asia/Aden')::date then
        raise exception 'official day changed' using errcode='40001'; end if;
end; $$;
revoke all on function at_private.require_fresh_edit_ticket(timestamptz,date) from public,anon,authenticated,service_role;
create function at_private.begin_attendance_edit(p_org uuid,p_claims jsonb,p_issuer text,p_employee uuid,p_day date) returns jsonb
language plpgsql volatile security invoker set search_path = '' as $$
declare actor uuid; sid uuid; rev bigint; status uuid; ticket uuid; expiry timestamptz;
begin
    actor:=at_private.require_verified_context(p_org,p_claims,p_issuer); sid:=(p_claims->>'session_id')::uuid;
    lock table public.at_supervisor_scope,public.at_employees in share mode nowait;
    perform at_private.require_edit_scope(p_org,actor,sid,p_employee,p_day);
    lock table at_private.attendance_edit_tickets in row exclusive mode nowait;
    select a.revision,a.status_id into rev,status from public.at_attendance a
       where a.organization_id=p_org and a.employee_id=p_employee and a.official_date=p_day;
    insert into at_private.attendance_edit_tickets(organization_id,actor_user_id,session_id,employee_id,official_date,base_revision,expires_at)
       values(p_org,actor,sid,p_employee,p_day,coalesce(rev,0),pg_catalog.clock_timestamp()+interval '30 minutes') returning id,expires_at into ticket,expiry;
    perform at_private.require_verified_context(p_org,p_claims,p_issuer);
    perform at_private.require_fresh_edit_ticket(expiry,p_day);
    return pg_catalog.jsonb_build_object('ticket_id',ticket,'revision',coalesce(rev,0),'status_id',status);
end; $$;
revoke all on function at_private.begin_attendance_edit(uuid,jsonb,text,uuid,date) from public,anon,authenticated,service_role;
create function at_private.submit_attendance_edit(p_org uuid,p_claims jsonb,p_issuer text,p_ticket uuid,p_status uuid,p_confirm_revision bigint default null) returns jsonb
language plpgsql volatile security invoker set search_path = '' as $$
declare actor uuid; sid uuid; actor_role text; previous_role text; provenance_count bigint; operation_label text;
    t at_private.attendance_edit_tickets%rowtype; r at_private.attendance_receipts%rowtype;
    rev bigint; status uuid; allowed boolean; digest text; op text;
begin
    actor:=at_private.require_verified_context(p_org,p_claims,p_issuer); sid:=(p_claims->>'session_id')::uuid;
    if p_status is null then raise exception 'missing status' using errcode='22023'; end if;
    if pg_catalog.current_setting('transaction_isolation') <> 'read committed' then
        raise exception 'pilot requires read committed' using errcode='25000'; end if;
    -- Same table lock order as the existing writer. Compare, authorize and commit atomically.
    lock table public.at_organizations,public.at_memberships,public.at_employees,public.at_employee_history,
        public.at_supervisor_scope,public.at_statuses,public.at_status_history,public.at_months,
        public.at_leave_permission_grants,public.at_leave_permission_members in share mode nowait;
    lock table public.at_attendance,public.at_audit_logs,at_private.attendance_receipts in share row exclusive mode nowait;
    -- Freeze role evidence before conflict evaluation and reserve ticket write access.
    lock table at_private.attendance_edit_roles in share row exclusive mode nowait;
    lock table at_private.attendance_edit_tickets in row exclusive mode nowait;
    select * into t from at_private.attendance_edit_tickets e where e.id=p_ticket and e.organization_id=p_org
      and e.actor_user_id=actor and e.session_id=sid for update nowait;
    if not found then raise exception 'edit ticket invalid or expired' using errcode='42501'; end if;
    perform at_private.require_fresh_edit_ticket(t.expires_at,t.official_date);
    actor_role:=at_private.require_edit_scope(p_org,actor,sid,t.employee_id,t.official_date);
    if t.committed_operation is not null then
        if t.committed_status<>p_status then raise exception 'edit ticket already committed' using errcode='22023'; end if;
        select * into strict r from at_private.attendance_receipts x where x.organization_id=p_org and x.operation_id=t.committed_operation;
        -- A ticket may only replay its own receipt, never another actor's or record's.
        if r.actor_user_id is distinct from actor or r.employee_id is distinct from t.employee_id
            or r.official_date is distinct from t.official_date or r.status_id is distinct from p_status
            or r.expected_revision<t.base_revision then
            raise exception 'edit receipt mismatch' using errcode='42501'; end if;
        if not exists (select 1 from public.at_attendance a where a.organization_id = p_org
            and a.employee_id = t.employee_id and a.official_date = t.official_date
            and (a.revision > r.revision or (a.revision = r.revision and a.status_id = r.status_id))) then
            raise exception 'edit receipt inconsistent' using errcode = '23514';
        end if;
        if not exists (select 1 from public.at_audit_logs l where l.organization_id = p_org
            and l.id = r.audit_id and l.actor_user_id = r.actor_user_id
            and l.target_employee_id = r.employee_id and l.action_name = 'attendance_sync') then
            raise exception 'edit receipt audit inconsistent' using errcode = '23514';
        end if;
        perform at_private.require_verified_context(p_org,p_claims,p_issuer);
        perform at_private.require_fresh_edit_ticket(t.expires_at,t.official_date);
        return pg_catalog.jsonb_build_object('result','committed','revision',r.revision,'status_id',r.status_id);
    end if;
    if not exists(select 1 from public.at_statuses s where s.organization_id=p_org and s.id=p_status and not s.archived and s.code_key in ('present','absent')) then
        raise exception 'status not eligible' using errcode='23514'; end if;
    select a.revision,a.status_id into rev,status from public.at_attendance a where a.organization_id=p_org and a.employee_id=t.employee_id and a.official_date=t.official_date;
    rev:=coalesce(rev,0);
    if rev<>t.base_revision then
        -- Count every receipt for the revision, including mismatching status or missing role.
        -- Never select an arbitrary role from multiple receipts.
        select count(*),max(case when x.status_id=status and exists (select 1 from public.at_audit_logs l
            where l.organization_id=x.organization_id and l.id=x.audit_id and l.actor_user_id=x.actor_user_id
            and l.target_employee_id=x.employee_id and l.action_name='attendance_sync') then h.actor_role end)
          into provenance_count,previous_role from at_private.attendance_receipts x
          left join at_private.attendance_edit_roles h using(organization_id,operation_id)
          where x.organization_id=p_org and x.employee_id=t.employee_id and x.official_date=t.official_date and x.revision=rev;
        if provenance_count<>1 then previous_role:=null; end if;
        -- Missing or ambiguous provenance fails closed, including correction/rollover paths.
        allowed:=rev>t.base_revision and at_private.conflict_override_allowed(actor_role,previous_role);
        if not (allowed and p_confirm_revision is not null and p_confirm_revision=rev
            and t.reviewed_revision is not distinct from rev and t.reviewed_status is not distinct from p_status) then
            update at_private.attendance_edit_tickets set reviewed_revision=case when allowed then rev end,
                reviewed_status=case when allowed then p_status end where id=t.id;
            select 'التمام اليومي — '||e.full_name||' — '||pg_catalog.to_char(t.official_date,'YYYY-MM-DD') into operation_label
                from public.at_employees e where e.organization_id=p_org and e.id=t.employee_id;
            perform at_private.require_verified_context(p_org,p_claims,p_issuer);
            perform at_private.require_fresh_edit_ticket(t.expires_at,t.official_date);
            return pg_catalog.jsonb_build_object('result','conflict','ticket_id',t.id,'revision',rev,'status_id',status,
                'previous_role',previous_role,'operation_label',operation_label,'can_override',allowed);
        end if;
    elsif p_confirm_revision is not null then
        raise exception 'unexpected confirmation' using errcode='22023';
    end if;
    digest:=at_private.framed_digest(array['attendance-status-v1',p_status::text]);
    op:=at_private.framed_digest(array['attendance-sync-v1',p_org::text,t.employee_id::text,pg_catalog.to_char(t.official_date,'YYYY-MM-DD'),rev::text,digest]);
    r:=at_private.apply_attendance_sync(p_org,actor,t.employee_id,t.official_date,p_status,rev,op);
    update at_private.attendance_edit_tickets set committed_operation=op,committed_status=p_status where id=t.id;
    perform at_private.require_verified_context(p_org,p_claims,p_issuer);
    perform at_private.require_fresh_edit_ticket(t.expires_at,t.official_date);
    return pg_catalog.jsonb_build_object('result','committed','revision',r.revision,'status_id',r.status_id);
end; $$;
revoke all on function at_private.submit_attendance_edit(uuid,jsonb,text,uuid,uuid,bigint) from public,anon,authenticated,service_role;
-- Exact receipt lookup, independent of the edit ticket lifetime. Never a write or
-- a proof of rollback. Only the trusted verifier may supply claims and issuer.
create function at_private.lookup_attendance_receipt(p_org uuid,p_claims jsonb,p_issuer text,
    p_employee uuid,p_date date,p_expected bigint,p_digest text,p_operation text) returns jsonb
language plpgsql volatile security invoker set search_path = '' as $$
declare actor uuid; actor_role text; r at_private.attendance_receipts%rowtype;
begin
    actor:=at_private.require_verified_context(p_org,p_claims,p_issuer);
    if p_employee is null or p_date is null or p_date not between date '0001-01-01' and date '9999-12-31'
        or p_expected is null or p_expected<0 or p_expected=9223372036854775807
        or p_digest is null or p_digest !~ '^[0-9a-f]{64}$'
        or p_operation is null or p_operation !~ '^[0-9a-f]{64}$' then
        raise exception 'invalid receipt lookup' using errcode='22023'; end if;
    if pg_catalog.current_setting('transaction_isolation') <> 'read committed' then
        raise exception 'pilot requires read committed' using errcode='25000'; end if;
    if p_operation <> at_private.framed_digest(array['attendance-sync-v1',p_org::text,
        p_employee::text,pg_catalog.to_char(p_date,'YYYY-MM-DD'),p_expected::text,p_digest]) then
        raise exception 'invalid receipt lookup' using errcode='22023'; end if;
    -- Freeze the same policy evidence in the writer's table order. No ticket or
    -- official-day restriction: an acknowledgement can arrive after midnight.
    lock table public.at_organizations,public.at_memberships,public.at_employees,public.at_employee_history,
        public.at_supervisor_scope,public.at_statuses,public.at_status_history,public.at_months,
        public.at_leave_permission_grants,public.at_leave_permission_members in share mode nowait;
    actor_role:=at_private.require_active_role(p_org,actor,(p_claims->>'session_id')::uuid);
    if actor_role not in ('super_admin','admin','supervisor')
        or not exists(select 1 from public.at_employees e where e.organization_id=p_org and e.id=p_employee and e.active)
        or (actor_role='supervisor' and not exists(select 1 from public.at_supervisor_scope s
            where s.organization_id=p_org and s.user_id=actor and s.employee_id=p_employee)) then
        raise exception 'receipt scope not authorized' using errcode='42501'; end if;
    lock table public.at_attendance,public.at_audit_logs,at_private.attendance_receipts in share mode nowait;
    select x.* into r from at_private.attendance_receipts x
        where x.organization_id=p_org and x.operation_id=p_operation and x.actor_user_id=actor
          and x.employee_id=p_employee and x.official_date=p_date and x.expected_revision=p_expected
          and x.content_digest=p_digest;
    if not found then
        perform at_private.require_verified_context(p_org,p_claims,p_issuer);
        return null; -- indistinguishable from an unowned receipt, not proof of non-commit
    end if;
    if r.content_digest is distinct from at_private.framed_digest(array['attendance-status-v1',r.status_id::text])
        or r.revision is distinct from p_expected+1
        or not exists(select 1 from public.at_attendance a where a.organization_id=p_org
            and a.employee_id=p_employee and a.official_date=p_date
            and (a.revision>r.revision or (a.revision=r.revision and a.status_id=r.status_id)))
        or not exists(select 1 from public.at_audit_logs l where l.organization_id=p_org
            and l.id=r.audit_id and l.actor_user_id=actor and l.target_employee_id=p_employee
            and l.action_name='attendance_sync') then
        raise exception 'receipt lookup inconsistent' using errcode='23514'; end if;
    perform at_private.require_verified_context(p_org,p_claims,p_issuer);
    return pg_catalog.jsonb_build_object('organization_id',r.organization_id,'actor_user_id',r.actor_user_id,
        'employee_id',r.employee_id,'official_date',pg_catalog.to_char(r.official_date,'YYYY-MM-DD'),
        'operation_id',r.operation_id,'content_digest',r.content_digest,'expected_revision',r.expected_revision::text,
        'revision',r.revision::text);
end; $$;
revoke all on function at_private.lookup_attendance_receipt(uuid,jsonb,text,uuid,date,bigint,text,text)
    from public,anon,authenticated,service_role,supabase_auth_admin;
-- Explicit cancellation, NOT passive lookup or an automatic response to errors.
-- The trusted adapter must verify JWT and explicit user intent, and publish the
-- outcome AFTER commit. Contention, rollback and errors are not negative evidence.
create function at_private.fence_attendance_operation(p_org uuid,p_claims jsonb,p_issuer text,
    p_employee uuid,p_date date,p_expected bigint,p_digest text,p_operation text) returns jsonb
language plpgsql volatile security invoker set search_path = '' as $$
declare actor uuid; receipt jsonb; f at_private.attendance_operation_fences%rowtype;
begin
    actor:=at_private.require_verified_context(p_org,p_claims,p_issuer);
    if pg_catalog.current_setting('transaction_isolation') <> 'read committed' then
        raise exception 'pilot requires read committed' using errcode='25000'; end if;
    lock table public.at_organizations,public.at_memberships,public.at_employees,public.at_employee_history,
        public.at_supervisor_scope,public.at_statuses,public.at_status_history,public.at_months,
        public.at_leave_permission_grants,public.at_leave_permission_members in share mode nowait;
    lock table public.at_attendance,public.at_audit_logs,at_private.attendance_receipts in share row exclusive mode nowait;
    receipt:=at_private.lookup_attendance_receipt(p_org,p_claims,p_issuer,p_employee,p_date,p_expected,p_digest,p_operation);
    select x.* into f from at_private.attendance_operation_fences x
        where x.organization_id=p_org and x.actor_user_id=actor and x.operation_id=p_operation;
    if found then
        if receipt is not null or f.employee_id is distinct from p_employee or f.official_date is distinct from p_date
            or f.expected_revision is distinct from p_expected or f.content_digest is distinct from p_digest then
            raise exception 'attendance fence inconsistent' using errcode='23514'; end if;
    elsif receipt is not null then
        perform at_private.require_verified_context(p_org,p_claims,p_issuer);
        return pg_catalog.jsonb_build_object('result','committed','receipt',receipt);
    else
        -- Do not disclose foreign receipts. Own mismatched receipts mean corruption.
        if exists(select 1 from at_private.attendance_receipts r where r.organization_id=p_org
            and r.operation_id=p_operation and r.actor_user_id=actor) then
            raise exception 'attendance fence inconsistent' using errcode='23514'; end if;
        insert into at_private.attendance_operation_fences(organization_id,actor_user_id,operation_id,
            employee_id,official_date,expected_revision,content_digest)
            values(p_org,actor,p_operation,p_employee,p_date,p_expected,p_digest) returning * into f;
    end if;
    perform at_private.require_verified_context(p_org,p_claims,p_issuer);
    return pg_catalog.jsonb_build_object('result','fenced','organization_id',f.organization_id,
        'actor_user_id',f.actor_user_id,'employee_id',f.employee_id,
        'official_date',pg_catalog.to_char(f.official_date,'YYYY-MM-DD'),'operation_id',f.operation_id,
        'content_digest',f.content_digest,'expected_revision',f.expected_revision::text);
end; $$;
revoke all on function at_private.fence_attendance_operation(uuid,jsonb,text,uuid,date,bigint,text,text)
    from public,anon,authenticated,service_role,supabase_auth_admin;
-- Confirmed override recovery: bind the permanent operation fence to the exact
-- reviewed ticket before returning evidence. A new live session of the same actor
-- may recover the old request, but the original ticket session must still match.
-- Missing/pruned tickets are deliberately inconclusive; never infer rollback.
create function at_private.fence_confirmed_override(p_org uuid,p_claims jsonb,p_issuer text,
    p_ticket uuid,p_original_session uuid,p_employee uuid,p_date date,p_status uuid,
    p_expected bigint,p_operation text) returns jsonb
language plpgsql volatile security invoker set search_path = '' as $$
declare actor uuid; t at_private.attendance_edit_tickets%rowtype; digest text; evidence jsonb;
begin
    actor:=at_private.require_verified_context(p_org,p_claims,p_issuer);
    if p_ticket is null or p_original_session is null or p_employee is null or p_date is null
        or p_status is null or p_expected is null or p_expected<1 or p_expected=9223372036854775807
        or p_operation is null or p_operation !~ '^[0-9a-f]{64}$' then
        raise exception 'invalid override recovery' using errcode='22023'; end if;
    if pg_catalog.current_setting('transaction_isolation') <> 'read committed' then
        raise exception 'pilot requires read committed' using errcode='25000'; end if;
    -- Identical lock order to submit_attendance_edit; hold until outer COMMIT.
    lock table public.at_organizations,public.at_memberships,public.at_employees,public.at_employee_history,
        public.at_supervisor_scope,public.at_statuses,public.at_status_history,public.at_months,
        public.at_leave_permission_grants,public.at_leave_permission_members in share mode nowait;
    lock table public.at_attendance,public.at_audit_logs,at_private.attendance_receipts in share row exclusive mode nowait;
    lock table at_private.attendance_edit_roles in share row exclusive mode nowait;
    lock table at_private.attendance_edit_tickets in row exclusive mode nowait;
    select e.* into t from at_private.attendance_edit_tickets e where e.id=p_ticket
        and e.organization_id=p_org and e.actor_user_id=actor and e.session_id=p_original_session
        for update nowait;
    if not found then raise exception 'override recovery ticket unavailable' using errcode='42501'; end if;
    if t.employee_id is distinct from p_employee or t.official_date is distinct from p_date
        or t.base_revision>=p_expected or t.reviewed_revision is distinct from p_expected
        or t.reviewed_status is distinct from p_status then
        raise exception 'override recovery review mismatch' using errcode='42501'; end if;
    digest:=at_private.framed_digest(array['attendance-status-v1',p_status::text]);
    if p_operation <> at_private.framed_digest(array['attendance-sync-v1',p_org::text,
        p_employee::text,pg_catalog.to_char(p_date,'YYYY-MM-DD'),p_expected::text,digest]) then
        raise exception 'invalid override fingerprint' using errcode='22023'; end if;
    if t.committed_operation is not null and (t.committed_operation is distinct from p_operation
        or t.committed_status is distinct from p_status) then
        raise exception 'override recovery commit mismatch' using errcode='23514'; end if;
    -- This checks current live session/employee scope and validates immutable receipt
    -- evidence or inserts the permanent actor-scoped fence under the shared writer lock.
    evidence:=at_private.fence_attendance_operation(p_org,p_claims,p_issuer,p_employee,p_date,p_expected,digest,p_operation);
    -- A generic receipt may belong to another ticket of the same actor. Never
    -- attribute it to this override. An exception rolls back any new fence.
    if (t.committed_operation is null and (evidence->>'result') is distinct from 'fenced')
        or (t.committed_operation is not null and (evidence->>'result') is distinct from 'committed') then
        raise exception 'override recovery evidence mismatch' using errcode='23514'; end if;
    perform at_private.require_verified_context(p_org,p_claims,p_issuer);
    return evidence || pg_catalog.jsonb_build_object('ticket_id',t.id,'original_session_id',t.session_id);
end; $$;
revoke all on function at_private.fence_confirmed_override(uuid,jsonb,text,uuid,uuid,uuid,date,uuid,bigint,text)
    from public,anon,authenticated,service_role,supabase_auth_admin;
-- Final pilot boundary: retire the pre-ticket dispatch even for a trusted caller.
-- Keep the signature as a fail-closed tombstone for stale adapters. The internal
-- writer remains owner-only and is used by submit_attendance_edit after validation.
create or replace function at_private.dispatch_attendance(p_org uuid,p_claims jsonb,p_issuer text,
    p_employee uuid,p_date date,p_status uuid,p_expected bigint,p_operation text) returns at_private.attendance_receipts
language plpgsql volatile security invoker set search_path = '' as $$
begin
    raise exception 'ordinary attendance requires an edit ticket' using errcode='42501';
end; $$;
revoke all on function at_private.dispatch_attendance(uuid,jsonb,text,uuid,date,uuid,bigint,text) from public,anon,authenticated,service_role;
-- Final least-privilege boundary for the Auth hook. It needs only its one
-- at_access function, never access to attendance, receipts or private writers.
-- Scope public revocations to this application's objects, not hosted Auth tables.
revoke all on schema at_private from supabase_auth_admin;
revoke all on all tables in schema at_private from supabase_auth_admin;
revoke all on all functions in schema at_private from supabase_auth_admin;
revoke all on table public.at_organizations, public.at_shifts, public.at_employees,
    public.at_memberships, public.at_supervisor_scope, public.at_statuses,
    public.at_employee_history, public.at_status_history, public.at_attendance,
    public.at_months, public.at_employee_code_registry, public.at_leave_permission_grants,
    public.at_leave_permission_members, public.at_audit_logs, public.at_employee_membership_periods,
    public.at_grant_member_periods, public.at_excluded_attendance, public.at_imported_active_attendance,
    public.at_imported_employee_history, public.at_imported_status_history,
    public.at_imported_reminder_notes, public.at_imported_reminder_deliveries,
    public.at_imported_excel_runs, public.at_imported_excel_rows,
    public.at_imported_source_shifts, public.at_imported_source_statuses, public.at_imported_source_employees, public.at_imported_source_users, public.at_imported_source_meta,
    public.at_imported_audit_events, public.at_imported_audit_deletions,
    public.at_reminder_notes, public.at_reminder_reads from supabase_auth_admin;
revoke all on function public.at_reserve_employee_code(), public.at_reject_immutable_change(),
    public.at_guard_grant_members(), public.at_guard_employee_period() from supabase_auth_admin;
revoke all on function at_access.active_membership(uuid) from supabase_auth_admin;
revoke create on schema at_access from supabase_auth_admin;
-- No new gateway principal or grants: the separate trusted service remains a
-- deployment prerequisite. Existing owner-only mutation functions stay private.
commit;
