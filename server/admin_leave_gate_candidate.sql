-- REVIEW CANDIDATE ONLY. Use within the rollback-only disposable fixture.
-- Existing function names, owners, grants and security modes are preserved.
-- No deployment authorization; bind and verify every ordinary admin before activation.
create or replace function at_access.active_membership(p_org uuid) returns boolean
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
          and (m.role='super_admin' or (m.role in ('admin','supervisor') and exists (
              select 1 from public.at_employees e where e.organization_id=m.organization_id
                and e.id=m.linked_employee_id and e.active)
              and not exists (select 1 from public.at_leave_permission_members gm
                join public.at_leave_permission_grants g on g.organization_id=gm.organization_id and g.id=gm.grant_id
                where gm.organization_id=m.organization_id and gm.employee_id=m.linked_employee_id
                  and g.is_frozen and g.grant_type='leave'
                  and (pg_catalog.statement_timestamp() at time zone 'Asia/Aden')::date between g.start_date and g.end_date)))
    );
$$;

create or replace function at_private.require_active_role(p_org uuid, p_actor uuid, p_session uuid) returns text
language plpgsql volatile security invoker set search_path = '' as $$
declare v_role text; v_link uuid;
begin
    perform at_private.require_session_binding(p_actor,p_session);
    perform 1 from public.at_organizations o where o.id=p_org and o.active for share nowait;
    if not found then raise exception 'membership not authorized' using errcode='42501'; end if;
    select m.role,m.linked_employee_id into v_role,v_link from public.at_memberships m
      where m.organization_id=p_org and m.user_id=p_actor and m.active for share nowait;
    if not found then raise exception 'membership not authorized' using errcode='42501'; end if;
    if v_role in ('admin','supervisor') then
        perform 1 from public.at_employees e where e.organization_id=p_org and e.id=v_link and e.active for share nowait;
        if not found then raise exception 'membership not authorized' using errcode='42501'; end if;
        lock table public.at_leave_permission_grants, public.at_leave_permission_members in share mode nowait;
        if exists (select 1 from public.at_leave_permission_members gm join public.at_leave_permission_grants g
            on g.organization_id=gm.organization_id and g.id=gm.grant_id
            where gm.organization_id=p_org and gm.employee_id=v_link and g.is_frozen and g.grant_type='leave'
              and (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date between g.start_date and g.end_date) then
            raise exception 'account on approved leave' using errcode='42501';
        end if;
    end if;
    return v_role;
end;
$$;

create or replace function at_access.block_supervisor_leave_token(event jsonb) returns jsonb
language plpgsql stable security definer set search_path = '' as $$
declare actor uuid; day date := (pg_catalog.statement_timestamp() at time zone 'Asia/Aden')::date;
begin
    actor := (event->>'user_id')::uuid;
    -- Preserve independent eligible organizations; an unlinked admin is not eligible.
    if exists (select 1 from public.at_memberships m join public.at_organizations o on o.id=m.organization_id
        where m.user_id=actor and m.active and o.active and m.role in ('admin','supervisor'))
      and not exists (select 1 from public.at_memberships m join public.at_organizations o on o.id=m.organization_id
        where m.user_id=actor and m.active and o.active and (m.role='super_admin' or
          (m.role in ('admin','supervisor') and exists (select 1 from public.at_employees e where e.organization_id=m.organization_id and e.id=m.linked_employee_id and e.active)
           and not exists (select 1 from public.at_leave_permission_members gm join public.at_leave_permission_grants g
             on g.organization_id=gm.organization_id and g.id=gm.grant_id where gm.organization_id=m.organization_id
               and gm.employee_id=m.linked_employee_id and g.is_frozen and g.grant_type='leave' and day between g.start_date and g.end_date)))) then
        return pg_catalog.jsonb_build_object('error', pg_catalog.jsonb_build_object('http_code',403,'message','الحساب غير مؤهل للدخول: تحقق من الإجازة المعتمدة وربط الفرد'));
    end if;
    return pg_catalog.jsonb_build_object('claims',event->'claims');
end;
$$;
