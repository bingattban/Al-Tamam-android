-- Read-only receipt evidence gate for an isolated restored copy, never an upgrade itself.
-- Run in a fresh psql session (-X, ON_ERROR_STOP=1) with full visibility of app rows.
\set ON_ERROR_STOP on
begin transaction isolation level repeatable read read only;
set local search_path = pg_catalog;
set local row_security = off;
set local lock_timeout = '5s';
set local statement_timeout = '120s';
do $$
declare
    legacy_attendance bigint := 0;
    legacy_grants bigint := 0;
    invalid_attendance bigint := 0;
    invalid_grants bigint := 0;
    invalid_links bigint := 0;
    invalid_corrections bigint := 0;
    invalid_pending bigint := 0;
    invalid_rollover bigint := 0;
    invalid_rollover_grants bigint := 0;
    attendance_has_audit boolean;
    grants_have_links boolean;
begin
    if to_regclass('at_private.attendance_receipts') is null
        or to_regclass('at_private.grant_receipts') is null
        or to_regclass('at_private.correction_receipts') is null
        or to_regclass('at_private.pending_resolution_receipts') is null
        or to_regclass('at_private.rollover_provenance') is null
        or to_regclass('public.at_attendance') is null
        or to_regclass('public.at_audit_logs') is null
        or to_regclass('public.at_leave_permission_grants') is null
        or to_regclass('public.at_leave_permission_members') is null then
        raise exception 'receipt upgrade preflight: required relations missing' using errcode='23514';
    end if;
    select exists (select 1 from pg_attribute
        where attrelid=to_regclass('at_private.attendance_receipts')
          and attname='audit_id' and attnum>0 and not attisdropped) into attendance_has_audit;
    grants_have_links := to_regclass('at_private.grant_receipt_members') is not null;
    if not attendance_has_audit then
        select count(*) into legacy_attendance from at_private.attendance_receipts;
    else
        -- Count unresolved receipts, not candidate matches inferred from names or dates.
        select count(*) into invalid_attendance from at_private.attendance_receipts r
        where not exists (select 1 from public.at_audit_logs l
            where l.organization_id=r.organization_id and l.id=r.audit_id
              and l.actor_user_id=r.actor_user_id and l.target_employee_id=r.employee_id
              and l.action_name='attendance_sync')
          or exists (select 1 from at_private.attendance_receipts other
            where other.organization_id=r.organization_id and other.audit_id=r.audit_id
              and other.operation_id<>r.operation_id);
    end if;
    if not grants_have_links then
        select count(*) into legacy_grants from at_private.grant_receipts;
    else
        select count(*) into invalid_grants from at_private.grant_receipts r
        where not exists (select 1 from public.at_leave_permission_grants g
            where g.organization_id=r.organization_id and g.id=r.grant_id and g.is_frozen)
          or not exists (select 1 from public.at_leave_permission_members m
            where m.organization_id=r.organization_id and m.grant_id=r.grant_id)
          or exists (select 1 from public.at_leave_permission_members m
            where m.organization_id=r.organization_id and m.grant_id=r.grant_id
              and not exists (select 1 from at_private.grant_receipt_members rm
                where rm.organization_id=m.organization_id and rm.grant_id=m.grant_id
                  and rm.employee_id=m.employee_id));
        select count(*) into invalid_links from at_private.grant_receipt_members rm
        where not exists (select 1 from at_private.grant_receipts r
            where r.organization_id=rm.organization_id and r.grant_id=rm.grant_id)
          or not exists (select 1 from public.at_leave_permission_members m
            where m.organization_id=rm.organization_id and m.grant_id=rm.grant_id
              and m.employee_id=rm.employee_id)
          or not exists (select 1 from public.at_leave_permission_grants g
            join public.at_audit_logs l on l.organization_id=g.organization_id
            where g.organization_id=rm.organization_id and g.id=rm.grant_id and g.is_frozen
              and l.id=rm.audit_id and l.actor_user_id=g.created_by_user_id
              and l.target_employee_id=rm.employee_id and l.action_name='grant_sync')
          or exists (select 1 from at_private.grant_receipt_members other
            where other.organization_id=rm.organization_id and other.audit_id=rm.audit_id
              and (other.grant_id<>rm.grant_id or other.employee_id<>rm.employee_id));
    end if;
    -- A replayable historical correction must have matching audit evidence and
    -- its original revision/status or a later revision. No data is repaired here.
    select count(*) into invalid_corrections from at_private.correction_receipts r
    where not exists (select 1 from public.at_audit_logs l
        where l.organization_id=r.organization_id and l.id=r.audit_id
          and l.actor_user_id=r.actor_user_id and l.target_employee_id=r.employee_id
          and l.action_name=case when r.exceptional then 'exceptional_correction_sync' else 'correction_sync' end)
      or not exists (select 1 from public.at_attendance a
        where a.organization_id=r.organization_id and a.employee_id=r.employee_id
          and a.official_date=r.official_date
          and (a.revision>r.revision or (a.revision=r.revision and a.status_id=r.new_status_id)))
      or exists (select 1 from at_private.correction_receipts other
        where other.organization_id=r.organization_id and other.audit_id=r.audit_id
          and other.operation_id<>r.operation_id);
    -- Pending resolution writes revision 2 on every day of the original chain.
    -- Count distinct days, so a duplicate cannot hide a missing day in a damaged schema.
    select count(*) into invalid_pending from at_private.pending_resolution_receipts r
    where r.first_date is null or r.through_date is null or r.reviewed_today is null
      or r.first_date>r.through_date or r.through_date>r.reviewed_today
      or r.first_date<r.reviewed_today-9
      or not exists (select 1 from public.at_audit_logs l
        where l.organization_id=r.organization_id and l.id=r.audit_id
          and l.actor_user_id=r.actor_user_id and l.target_employee_id=r.employee_id
          and l.action_name='pending_resolution_sync')
      or (select count(distinct a.official_date) from public.at_attendance a
        where a.organization_id=r.organization_id and a.employee_id=r.employee_id
          and a.official_date between r.first_date and r.through_date
          and (a.revision>2 or (a.revision=2 and a.status_id=r.new_status_id)))<>r.through_date-r.first_date+1
      or exists (select 1 from at_private.pending_resolution_receipts other
        where other.organization_id=r.organization_id and other.audit_id=r.audit_id
          and other.operation_id<>r.operation_id);
    -- A rollover is an original revision-one write, never a substitute for a later correction.
    select count(*) into invalid_rollover from at_private.rollover_provenance r
    where r.revision is distinct from 1
      or not exists (select 1 from public.at_audit_logs l
        where l.organization_id=r.organization_id and l.id=r.audit_id
          and l.target_employee_id=r.employee_id and l.actor_user_id is not null
          and l.action_name='rollover_sync')
      or not exists (select 1 from public.at_attendance a
        where a.organization_id=r.organization_id and a.employee_id=r.employee_id
          and a.official_date=r.official_date
          and (a.revision>r.revision or (a.revision=r.revision and a.status_id=r.status_id)))
      or exists (select 1 from at_private.rollover_provenance other
        where other.organization_id=r.organization_id and other.audit_id=r.audit_id
          and (other.employee_id<>r.employee_id or other.official_date<>r.official_date or other.revision<>r.revision));
    -- Legacy schemas without grant links cannot establish grant-backed provenance.
    if not grants_have_links then
        select count(*) into invalid_rollover_grants from at_private.rollover_provenance r where r.grant_id is not null;
    else
        select count(*) into invalid_rollover_grants from at_private.rollover_provenance r
        where r.grant_id is not null and not exists (
            select 1 from at_private.grant_receipt_members rm
            join at_private.grant_receipts gr on gr.organization_id=rm.organization_id and gr.grant_id=rm.grant_id
            join public.at_leave_permission_members m on m.organization_id=rm.organization_id and m.grant_id=rm.grant_id and m.employee_id=rm.employee_id
            join public.at_leave_permission_grants g on g.organization_id=rm.organization_id and g.id=rm.grant_id
            join public.at_audit_logs l on l.organization_id=rm.organization_id and l.id=rm.audit_id
            where rm.organization_id=r.organization_id and rm.grant_id=r.grant_id and rm.employee_id=r.employee_id
              and g.is_frozen and l.actor_user_id=g.created_by_user_id
              and l.target_employee_id=rm.employee_id and l.action_name='grant_sync');
    end if;
    -- No identifiers or personal details in diagnostics.
    raise notice 'receipt preflight counts: legacy attendance %, legacy grants %, invalid attendance %, invalid grants %, invalid links %, invalid corrections %, invalid pending %',
        legacy_attendance, legacy_grants, invalid_attendance, invalid_grants, invalid_links, invalid_corrections, invalid_pending;
    raise notice 'rollover preflight counts: invalid provenance %, invalid grant evidence %', invalid_rollover, invalid_rollover_grants;
    if legacy_attendance<>0 or legacy_grants<>0 or invalid_attendance<>0
        or invalid_grants<>0 or invalid_links<>0 or invalid_corrections<>0 or invalid_pending<>0 or invalid_rollover<>0 or invalid_rollover_grants<>0 then
        raise exception 'receipt upgrade preflight: unresolved evidence' using errcode='23514';
    end if;
    raise notice 'PASS: receipt evidence only; no migration performed or authorized';
end $$;
rollback;
