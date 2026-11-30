-- Apply after the seven cloud foundations. Keep at_access and at_private out of exposed API schemas.
begin;
create schema at_access;
revoke all on schema at_access from public, anon, authenticated, service_role;
grant usage on schema at_access to authenticated;
-- Read gate: caller identity and session claim must come from the verified Data API JWT.
-- Stable statement snapshot; no row locks, no Auth table grants to clients.
-- The only privileged helper returns the caller's own membership eligibility.
-- Directly querying employees from the membership policy would recurse through RLS.
create function at_access.active_membership(p_org uuid) returns boolean
language sql stable security definer set search_path = '' as $$
    select exists (
        select 1 from public.at_memberships m
        join public.at_organizations o on o.id=m.organization_id
        join auth.users u on u.id=m.user_id
        join auth.sessions s on s.user_id=u.id and s.id=(case
            when (select auth.jwt()->>'session_id') ~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
            then (select auth.jwt()->>'session_id')::uuid else null end)
        where m.organization_id=p_org and m.user_id=(select auth.uid()) and m.active and o.active
          and (s.not_after is null or s.not_after>pg_catalog.statement_timestamp())
          and u.deleted_at is null and u.is_anonymous is false
          and (u.banned_until is null or u.banned_until<=pg_catalog.statement_timestamp())
          and (m.role in ('super_admin','admin') or (m.role='supervisor' and exists (
              select 1 from public.at_employees e where e.organization_id=m.organization_id
                and e.id=m.linked_employee_id and e.active)
              and not exists (select 1 from public.at_leave_permission_members gm
                join public.at_leave_permission_grants g on g.organization_id=gm.organization_id and g.id=gm.grant_id
                where gm.organization_id=m.organization_id and gm.employee_id=m.linked_employee_id
                  and g.is_frozen and g.grant_type='leave'
                  and (pg_catalog.statement_timestamp() at time zone 'Asia/Aden')::date between g.start_date and g.end_date)))
    );
$$;
revoke all on function at_access.active_membership(uuid) from public, anon, authenticated, service_role;
grant execute on function at_access.active_membership(uuid) to authenticated;
-- All existing dependent read policies consult membership; this is an AND, not an OR.
create policy at_membership_live_guard on public.at_memberships as restrictive for select to authenticated
    using (at_access.active_membership(organization_id));
-- In the read-only pilot, the service role is not an application API or mutation principal.
-- Explicitly remove any grants inherited from deployment-specific default ACLs.
revoke all on all tables in schema at_private from public, anon, authenticated, service_role;
revoke all on all functions in schema at_private from public, anon, authenticated, service_role;
revoke all on table public.at_organizations from service_role;
revoke all on table public.at_shifts from service_role;
revoke all on table public.at_employees from service_role;
revoke all on table public.at_memberships from service_role;
revoke all on table public.at_supervisor_scope from service_role;
revoke all on table public.at_statuses from service_role;
revoke all on table public.at_employee_history from service_role;
revoke all on table public.at_status_history from service_role;
revoke all on table public.at_attendance from service_role;
revoke all on table public.at_months from service_role;
revoke all on table public.at_employee_code_registry from service_role;
revoke all on table public.at_employee_membership_periods from service_role;
revoke all on table public.at_grant_member_periods from service_role;
revoke all on table public.at_excluded_attendance from service_role;
revoke all on table public.at_imported_active_attendance from service_role;
revoke all on table public.at_imported_employee_history from service_role;
revoke all on table public.at_imported_status_history from service_role;
revoke all on table public.at_imported_reminder_notes from service_role;
revoke all on table public.at_imported_reminder_deliveries from service_role;
revoke all on table public.at_imported_excel_runs from service_role;
revoke all on table public.at_imported_excel_rows from service_role;
revoke all on table public.at_imported_source_shifts from service_role;
revoke all on table public.at_imported_source_statuses from service_role;
revoke all on table public.at_imported_source_employees from service_role;
revoke all on table public.at_imported_source_users from service_role;
revoke all on table public.at_imported_source_meta from service_role;
revoke all on table public.at_imported_audit_events from service_role;
revoke all on table public.at_imported_audit_deletions from service_role;
revoke all on table public.at_leave_permission_grants from service_role;
revoke all on table public.at_leave_permission_members from service_role;
revoke all on table public.at_audit_logs from service_role;
revoke all on function public.at_reserve_employee_code(), public.at_reject_immutable_change(), public.at_guard_grant_members(), public.at_guard_employee_period() from service_role;
-- Owner-only bridge precondition. Inputs MUST be derived from a verified access token by
-- the future trusted adapter, not an arbitrary request body. Presence alone is insufficient.
-- Check explicit account/session state; this is not JWT verification or a full implementation
-- of Auth inactivity/time-box policies. Hold both row locks through the mutation.
create function at_private.require_session_binding(p_actor uuid, p_session uuid) returns void
language plpgsql volatile security invoker set search_path = '' as $$
begin
    if p_actor is null or p_session is null then
        raise exception 'session not authorized' using errcode='42501';
    end if;
    -- NOWAIT makes concurrent Auth changes fail closed instead of waiting on stale eligibility.
    perform 1 from auth.sessions s
      where s.id=p_session and s.user_id=p_actor
        and (s.not_after is null or s.not_after>pg_catalog.clock_timestamp())
      for share of s nowait;
    if not found then raise exception 'session not authorized' using errcode='42501'; end if;
    perform 1 from auth.users u
      where u.id=p_actor and u.deleted_at is null
        and (u.banned_until is null or u.banned_until<=pg_catalog.clock_timestamp())
        and u.is_anonymous is false
      for share of u nowait;
    if not found then raise exception 'session not authorized' using errcode='42501'; end if;
end;
$$;
revoke all on function at_private.require_session_binding(uuid,uuid) from public, anon, authenticated, service_role;
-- Trusted adapter only: derive actor/session from verified JWT, never client role claims.
-- Hold the same transaction through the requested mutation; this is not a public RPC.
create function at_private.require_active_role(p_org uuid, p_actor uuid, p_session uuid) returns text
language plpgsql volatile security invoker set search_path = '' as $$
declare v_role text; v_link uuid;
begin
    perform at_private.require_session_binding(p_actor,p_session);
    perform 1 from public.at_organizations o where o.id=p_org and o.active for share nowait;
    if not found then raise exception 'membership not authorized' using errcode='42501'; end if;
    select m.role,m.linked_employee_id into v_role,v_link from public.at_memberships m
      where m.organization_id=p_org and m.user_id=p_actor and m.active for share nowait;
    if not found then raise exception 'membership not authorized' using errcode='42501'; end if;
    if v_role='supervisor' then
        perform 1 from public.at_employees e where e.organization_id=p_org and e.id=v_link and e.active for share nowait;
        if not found then raise exception 'membership not authorized' using errcode='42501'; end if;
        lock table public.at_leave_permission_grants, public.at_leave_permission_members in share mode nowait;
        if exists (select 1 from public.at_leave_permission_members gm join public.at_leave_permission_grants g
            on g.organization_id=gm.organization_id and g.id=gm.grant_id
            where gm.organization_id=p_org and gm.employee_id=v_link and g.is_frozen and g.grant_type='leave'
              and (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date between g.start_date and g.end_date) then
            raise exception 'supervisor on approved leave' using errcode='42501';
        end if;
    end if;
    return v_role;
end;
$$;
revoke all on function at_private.require_active_role(uuid,uuid,uuid) from public, anon, authenticated, service_role;
-- Draft hook: configure as Custom Access Token Hook only after final acceptance.
-- Token issuance is denied during an approved leave, including token refresh.
-- A distinct eligible organization is not blocked by another organization's leave.
create function at_access.block_supervisor_leave_token(event jsonb) returns jsonb
language plpgsql stable security definer set search_path = '' as $$
declare actor uuid; day date := (pg_catalog.statement_timestamp() at time zone 'Asia/Aden')::date;
begin
    actor := (event->>'user_id')::uuid;
    if exists (select 1 from public.at_memberships m join public.at_organizations o on o.id=m.organization_id
        join public.at_leave_permission_members gm on gm.organization_id=m.organization_id and gm.employee_id=m.linked_employee_id
        join public.at_leave_permission_grants g on g.organization_id=gm.organization_id and g.id=gm.grant_id
        where m.user_id=actor and m.active and o.active and m.role='supervisor' and g.is_frozen
          and g.grant_type='leave' and day between g.start_date and g.end_date)
      and not exists (select 1 from public.at_memberships m join public.at_organizations o on o.id=m.organization_id
        where m.user_id=actor and m.active and o.active and (m.role in ('admin','super_admin') or
          (m.role='supervisor' and exists (select 1 from public.at_employees e where e.organization_id=m.organization_id and e.id=m.linked_employee_id and e.active)
           and not exists (select 1 from public.at_leave_permission_members gm join public.at_leave_permission_grants g
             on g.organization_id=gm.organization_id and g.id=gm.grant_id where gm.organization_id=m.organization_id
               and gm.employee_id=m.linked_employee_id and g.is_frozen and g.grant_type='leave' and day between g.start_date and g.end_date)))) then
        return pg_catalog.jsonb_build_object('error', pg_catalog.jsonb_build_object('http_code',403,'message','لا يمكن تسجيل الدخول خلال الإجازة المعتمدة'));
    end if;
    return pg_catalog.jsonb_build_object('claims',event->'claims');
end;
$$;
revoke all on function at_access.block_supervisor_leave_token(jsonb) from public, anon, authenticated, service_role;
grant usage on schema at_access to supabase_auth_admin;
grant execute on function at_access.block_supervisor_leave_token(jsonb) to supabase_auth_admin;
commit;
