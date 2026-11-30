-- Read-only access boundary gate for the isolated, final owner-only pilot.
-- No new roles, grants, policies or migration. Not proof of predicate equivalence.
\set ON_ERROR_STOP on
begin transaction isolation level repeatable read read only;
set local search_path = pg_catalog;
set local row_security = off;
set local lock_timeout = '5s';
set local statement_timeout = '120s';
do $$
declare
    bad_roles bigint; bad_schemas bigint; bad_tables bigint;
    bad_policies bigint; bad_table_acl bigint; bad_functions bigint;
    bad_function_acl bigint; bad_hooks bigint; bad_sequences bigint; bad_definitions bigint;
    auth_oid oid;
    trusted_owner oid; bad_ownership bigint;
begin
    -- This gate is tied to the disposable installer, not an owner inferred from target objects.
    select oid into trusted_owner from pg_roles where rolname='altamam_test';
    if trusted_owner is null or current_user<>'altamam_test' or session_user<>'altamam_test' then
        raise exception 'access boundary preflight: isolated installer required' using errcode='23514';
    end if;
    select count(*) into bad_ownership from (
        select n.nspowner as owner_oid from pg_namespace n where n.nspname in ('at_private','at_access')
        union all
        select c.relowner from pg_class c join pg_namespace n on n.oid=c.relnamespace
        where c.relkind in ('r','p','v','m','f','S') and (n.nspname in ('at_private','at_access')
            or (n.nspname='public' and left(c.relname,3)='at_'))
        union all
        select p.proowner from pg_proc p join pg_namespace n on n.oid=p.pronamespace
        where n.nspname in ('at_private','at_access') or (n.nspname='public' and left(p.proname,3)='at_')
    ) owners where owner_oid is distinct from trusted_owner;
    bad_ownership := bad_ownership + (select count(*) from pg_auth_members where roleid=trusted_owner);
    select oid into auth_oid from pg_roles where rolname='authenticated';
    with expected(role_name) as (values ('anon'),('authenticated'),('service_role'),('supabase_auth_admin'))
    select count(*) into bad_roles from expected e left join pg_roles r on r.rolname=e.role_name
    where r.oid is null or r.rolsuper or r.rolcreaterole or r.rolcreatedb or r.rolreplication
       or (e.role_name<>'service_role' and r.rolbypassrls)
       or exists (select 1 from pg_auth_members m where m.member=r.oid);
    -- Outgoing memberships could allow SET ROLE, even with NOINHERIT.
    with expected(schema_name) as (values ('at_private'),('at_access'))
    select count(*) into bad_schemas from expected e left join pg_namespace n on n.nspname=e.schema_name
    cross join pg_roles r where r.rolname in ('anon','authenticated','service_role','supabase_auth_admin')
      and (n.oid is null or has_schema_privilege(r.oid,n.oid,'CREATE,USAGE WITH GRANT OPTION')
      or has_schema_privilege(r.oid,n.oid,'USAGE') is distinct from
        (e.schema_name='at_access' and r.rolname in ('authenticated','supabase_auth_admin')));
    with expected(rel) as (values
        ('at_private.attendance_edit_roles'),
        ('at_private.attendance_edit_tickets'),
        ('at_private.attendance_receipts'),
        ('at_private.attendance_operation_fences'),
        ('at_private.correction_receipts'),
        ('at_private.grant_receipt_members'),
        ('at_private.grant_receipts'),
        ('at_private.pending_resolution_receipts'),
        ('at_private.rollover_provenance'),
        ('public.at_attendance'),
        ('public.at_audit_logs'),
        ('public.at_employee_code_registry'),
        ('public.at_employee_history'),
        ('public.at_employee_membership_periods'),
        ('public.at_grant_member_periods'),
        ('public.at_excluded_attendance'),
        ('public.at_imported_active_attendance'),
        ('public.at_imported_employee_history'),
        ('public.at_imported_status_history'),
        ('public.at_imported_reminder_notes'),
        ('public.at_imported_reminder_deliveries'),
        ('public.at_imported_excel_runs'),
        ('public.at_imported_excel_rows'),
        ('public.at_imported_source_shifts'),
        ('public.at_imported_source_statuses'),
        ('public.at_imported_source_employees'),
        ('public.at_imported_source_users'),
        ('public.at_imported_source_meta'),
        ('public.at_imported_audit_events'),
        ('public.at_imported_audit_deletions'),
        ('public.at_employees'),
        ('public.at_leave_permission_grants'),
        ('public.at_leave_permission_members'),
        ('public.at_memberships'),
        ('public.at_months'),
        ('public.at_organizations'),
        ('public.at_reminder_notes'),
        ('public.at_reminder_reads'),
        ('public.at_shifts'),
        ('public.at_status_history'),
        ('public.at_statuses'),
        ('public.at_supervisor_scope')
    ), actual as (
        select n.nspname||'.'||c.relname as rel,c.relkind,c.relrowsecurity
        from pg_class c join pg_namespace n on n.oid=c.relnamespace
        where c.relkind in ('r','p','v','m','f') and (n.nspname in ('at_private','at_access')
            or (n.nspname='public' and left(c.relname,3)='at_'))
    ) select count(*) into bad_tables from expected e full join actual a using(rel)
    where e.rel is null or a.rel is null or a.relkind<>'r' or not a.relrowsecurity;
    with expected(rel,policy_name,permissive) as (values
        ('public.at_attendance','at_attendance_read',true),
        ('public.at_audit_logs','at_audit_logs_read',true),
        ('public.at_employee_code_registry','at_employee_code_registry_read',true),
        ('public.at_employee_history','at_employee_history_read',true),
        ('public.at_employee_membership_periods','at_employee_membership_periods_read',true),
        ('public.at_grant_member_periods','at_grant_member_periods_read',true),
        ('public.at_excluded_attendance','at_excluded_attendance_read',true),
        ('public.at_imported_active_attendance','at_imported_active_attendance_read',true),
        ('public.at_imported_employee_history','at_imported_employee_history_read',true),
        ('public.at_imported_status_history','at_imported_status_history_read',true),
        ('public.at_imported_reminder_notes','at_imported_reminder_notes_read',true),
        ('public.at_imported_reminder_deliveries','at_imported_reminder_deliveries_read',true),
        ('public.at_imported_excel_runs','at_imported_excel_runs_read',true),
        ('public.at_imported_excel_rows','at_imported_excel_rows_read',true),
        ('public.at_imported_source_shifts','at_imported_source_shifts_read',true),
        ('public.at_imported_source_statuses','at_imported_source_statuses_read',true),
        ('public.at_imported_source_employees','at_imported_source_employees_read',true),
        ('public.at_imported_source_users','at_imported_source_users_read',true),
        ('public.at_imported_source_meta','at_imported_source_meta_read',true),
        ('public.at_imported_audit_events','at_imported_audit_events_read',true),
        ('public.at_imported_audit_deletions','at_imported_audit_deletions_read',true),
        ('public.at_employees','at_employees_read',true),
        ('public.at_leave_permission_grants','at_leave_permission_grants_read',true),
        ('public.at_leave_permission_members','at_leave_permission_members_read',true),
        ('public.at_memberships','at_membership_live_guard',false),
        ('public.at_memberships','at_memberships_read',true),
        ('public.at_months','at_months_read',true),
        ('public.at_organizations','at_organizations_read',true),
        ('public.at_reminder_notes','at_notes_read',true),
        ('public.at_reminder_reads','at_note_read_receipts',true),
        ('public.at_shifts','at_shifts_read',true),
        ('public.at_status_history','at_status_history_read',true),
        ('public.at_statuses','at_statuses_read',true),
        ('public.at_supervisor_scope','at_scope_read',true)
    ), actual as (
        select n.nspname||'.'||c.relname as rel,p.polname::text as policy_name,
               p.polpermissive,p.polcmd,p.polroles,p.polqual is not null as has_qual,
               p.polwithcheck is not null as has_check
        from pg_policy p join pg_class c on c.oid=p.polrelid
        join pg_namespace n on n.oid=c.relnamespace
        where n.nspname in ('at_private','at_access') or (n.nspname='public' and left(c.relname,3)='at_')
    ) select count(*) into bad_policies from expected e full join actual a using(rel,policy_name)
    where e.rel is null or a.rel is null or a.polpermissive is distinct from e.permissive
      or a.polcmd<>'r' or a.polroles is distinct from array[auth_oid]
      or not a.has_qual or a.has_check;
    -- Effective privileges (including inherited PUBLIC and column grants), not just ACL names.
    select count(*) into bad_table_acl from pg_roles r cross join pg_class c
    join pg_namespace n on n.oid=c.relnamespace
    where r.rolname in ('anon','authenticated','service_role','supabase_auth_admin')
      and c.relkind in ('r','p','v','m','f') and (n.nspname in ('at_private','at_access')
            or (n.nspname='public' and left(c.relname,3)='at_'))
      and (has_table_privilege(r.oid,c.oid,'SELECT') is distinct from
              (r.rolname='authenticated' and n.nspname='public')
        or has_table_privilege(r.oid,c.oid,'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,SELECT WITH GRANT OPTION')
        or has_any_column_privilege(r.oid,c.oid,'INSERT,UPDATE,REFERENCES,SELECT WITH GRANT OPTION')
        or (not (r.rolname='authenticated' and n.nspname='public') and has_any_column_privilege(r.oid,c.oid,'SELECT')));
    select count(*) into bad_sequences from pg_roles r cross join pg_class c
    join pg_namespace n on n.oid=c.relnamespace
    where r.rolname in ('anon','authenticated','service_role','supabase_auth_admin')
      and c.relkind='S' and (n.nspname in ('at_private','at_access') or (n.nspname='public' and left(c.relname,3)='at_'))
      and has_sequence_privilege(r.oid,c.oid,'USAGE,SELECT,UPDATE');
    with expected(routine) as (values
        ('at_access.active_membership'),
        ('at_access.block_supervisor_leave_token'),
        ('at_private.apply_attendance_sync'),
        ('at_private.apply_correction_sync'),
        ('at_private.apply_grant_sync'),
        ('at_private.apply_rollover_sync'),
        ('at_private.begin_attendance_edit'),
        ('at_private.capture_attendance_role'),
        ('at_private.conflict_override_allowed'),
        ('at_private.dispatch_attendance'),
        ('at_private.dispatch_correction'),
        ('at_private.dispatch_grant'),
        ('at_private.dispatch_pending'),
        ('at_private.dispatch_reminder_note'),
        ('at_private.dispatch_reminder_read'),
        ('at_private.dispatch_reminder_state'),
        ('at_private.dispatch_rollover'),
        ('at_private.framed_digest'),
        ('at_private.guard_reminder_note_state'),
        ('at_private.has_grant_member_audit'),
        ('at_private.lookup_attendance_receipt'),
        ('at_private.fence_attendance_operation'),
        ('at_private.fence_confirmed_override'),
        ('at_private.prune_expired_edit_tickets'),
        ('at_private.require_active_role'),
        ('at_private.require_edit_scope'),
        ('at_private.require_fresh_edit_ticket'),
        ('at_private.require_session_binding'),
        ('at_private.require_verified_context'),
        ('at_private.resolve_pending_sync'),
        ('at_private.submit_attendance_edit'),
        ('public.at_guard_grant_members'),
        ('public.at_guard_employee_period'),
        ('public.at_reject_immutable_change'),
        ('public.at_reserve_employee_code')
    ), actual as (
        select n.nspname||'.'||p.proname as routine,count(*) as n
        from pg_proc p join pg_namespace n on n.oid=p.pronamespace
        where n.nspname in ('at_private','at_access') or (n.nspname='public' and left(p.proname,3)='at_')
        group by 1
    ) select count(*) into bad_functions from expected e full join actual a using(routine)
    where e.routine is null or a.routine is null or a.n<>1;
    select count(*) into bad_function_acl from pg_roles r cross join pg_proc p
    join pg_namespace n on n.oid=p.pronamespace
    where r.rolname in ('anon','authenticated','service_role','supabase_auth_admin')
      and (n.nspname in ('at_private','at_access') or (n.nspname='public' and left(p.proname,3)='at_'))
      and (has_function_privilege(r.oid,p.oid,'EXECUTE') is distinct from
            (coalesce(p.oid=to_regprocedure('at_access.active_membership(uuid)'),false) and r.rolname='authenticated'
              or coalesce(p.oid=to_regprocedure('at_access.block_supervisor_leave_token(jsonb)'),false) and r.rolname='supabase_auth_admin')
        or has_function_privilege(r.oid,p.oid,'EXECUTE WITH GRANT OPTION'));
    -- Pin the two deliberately exposed helpers by signature, body and execution attributes.
    with expected(signature,role_name,body_md5) as (values
        ('at_access.active_membership(uuid)','authenticated','872a0a10a2ddff17b36489868ce2b66e'),
        ('at_access.block_supervisor_leave_token(jsonb)','supabase_auth_admin','8de02f6b1b0cb9929f841c02186ba1a6')
    ) select count(*) into bad_hooks from expected e
    where not exists (select 1 from pg_proc p join pg_roles r on r.rolname=e.role_name
        where p.oid=to_regprocedure(e.signature) and p.prokind='f' and p.prosecdef
          and p.provolatile='s' and p.proconfig in (array['search_path=""'],array['search_path='])
          and md5(p.prosrc)=e.body_md5 and has_function_privilege(r.oid,p.oid,'EXECUTE'));
    -- Final source definitions, including the retired dispatch tombstone.
    with expected(signature,return_type,lang,vol,definer,is_strict,defaults,arg_names,body_md5) as (values
        ('at_access.active_membership(uuid)','boolean','sql','s',true,false,0,'p_org','872a0a10a2ddff17b36489868ce2b66e'),
        ('at_access.block_supervisor_leave_token(jsonb)','jsonb','plpgsql','s',true,false,0,'event','8de02f6b1b0cb9929f841c02186ba1a6'),
        ('at_private.apply_attendance_sync(uuid,uuid,uuid,date,uuid,bigint,text)','at_private.attendance_receipts','plpgsql','v',false,false,0,'p_org,p_actor,p_employee,p_date,p_status,p_expected,p_operation','9d3b15d01a737452fad601154f05d544'),
        ('at_private.apply_correction_sync(uuid,uuid,uuid,uuid,date,date,uuid,uuid,bigint,boolean,text,uuid,bigint)','at_private.correction_receipts','plpgsql','v',false,false,0,'p_org,p_actor,p_operation,p_employee,p_date,p_reviewed_today,p_old,p_new,p_expected,p_exceptional,p_reason,p_anchor,p_anchor_revision','7db87e586aa7f007a594c37ae6dd01c9'),
        ('at_private.apply_grant_sync(uuid,uuid,uuid,text,uuid,uuid[],date,date,text)','uuid','plpgsql','v',false,false,0,'p_org,p_actor,p_grant,p_type,p_shift,p_members,p_start,p_end,p_reason','cc9676131d83fe29f77b58a505a47c64'),
        ('at_private.apply_rollover_sync(uuid,uuid,uuid,date)','boolean','plpgsql','v',false,false,0,'p_org,p_actor,p_employee,p_date','7acbe842d4bf7fb3d9b73e499f2aa186'),
        ('at_private.begin_attendance_edit(uuid,jsonb,text,uuid,date)','jsonb','plpgsql','v',false,false,0,'p_org,p_claims,p_issuer,p_employee,p_day','633efa7cf001a85edbdea751a094d529'),
        ('at_private.capture_attendance_role()','trigger','plpgsql','v',false,false,0,'','0c9d43a3288749afda1023ab7957f210'),
        ('at_private.conflict_override_allowed(text,text)','boolean','sql','i',false,false,0,'p_actor_role,p_previous_role','58ef63c9aa8ec9794c3b66ee69794ff6'),
        ('at_private.dispatch_attendance(uuid,jsonb,text,uuid,date,uuid,bigint,text)','at_private.attendance_receipts','plpgsql','v',false,false,0,'p_org,p_claims,p_issuer,p_employee,p_date,p_status,p_expected,p_operation','26e71047635308a3b92a1d4490258203'),
        ('at_private.dispatch_correction(uuid,jsonb,text,uuid,uuid,date,date,uuid,uuid,bigint,boolean,text,uuid,bigint)','at_private.correction_receipts','plpgsql','v',false,false,0,'p_org,p_claims,p_issuer,p_operation,p_employee,p_date,p_reviewed_today,p_old,p_new,p_expected,p_exceptional,p_reason,p_anchor,p_anchor_revision','764756a21ede7267f14d94cda65b901a'),
        ('at_private.dispatch_grant(uuid,jsonb,text,uuid,text,uuid,uuid[],date,date,text)','uuid','plpgsql','v',false,false,0,'p_org,p_claims,p_issuer,p_grant,p_type,p_shift,p_members,p_start,p_end,p_reason','39383dc2861af15dbfc8601d783a5f28'),
        ('at_private.dispatch_pending(uuid,jsonb,text,uuid,uuid,date,date,date,uuid,uuid,uuid,bigint,text)','at_private.pending_resolution_receipts','plpgsql','v',false,false,0,'p_org,p_claims,p_issuer,p_operation,p_employee,p_first,p_through,p_reviewed_today,p_pending,p_new,p_origin,p_boundary_revision,p_reason','8c16487827e719bea97351a6310c2cb9'),
        ('at_private.dispatch_reminder_note(uuid,jsonb,text,uuid,text,text,date,time,integer,integer)','uuid','plpgsql','v',false,false,3,'p_org,p_claims,p_issuer,p_id,p_title,p_message,p_reminder_date,p_reminder_time,p_repeat_count,p_interval_minutes','290c372ddb233fe73a57e1041f6f0ae6'),
        ('at_private.dispatch_reminder_read(uuid,jsonb,text,uuid,integer)','void','plpgsql','v',false,false,1,'p_org,p_claims,p_issuer,p_id,p_expected','55d5a87c56f19e0aab80bd3e597b37b3'),
        ('at_private.dispatch_reminder_state(uuid,jsonb,text,uuid,boolean)','void','plpgsql','v',false,false,0,'p_org,p_claims,p_issuer,p_id,p_delete','b4865e999cbf9a31ab9cf9c8847b6be1'),
        ('at_private.dispatch_rollover(uuid,jsonb,text,uuid,date)','boolean','plpgsql','v',false,false,0,'p_org,p_claims,p_issuer,p_employee,p_date','9b95b1bfd2d7006ffedcb925488cfb57'),
        ('at_private.framed_digest(text[])','text','plpgsql','i',false,true,0,'fields','9162bfaaad316072a9e36d29b0512715'),
        ('at_private.guard_reminder_note_state()','trigger','plpgsql','v',false,false,0,'','2355f8c22dabe016a789f42c3021e6c6'),
        ('at_private.has_grant_member_audit(uuid,uuid,uuid)','boolean','sql','s',false,false,0,'p_org,p_grant,p_employee','d5e5f07eb5156c58c532538800686ff6'),
        ('at_private.fence_attendance_operation(uuid,jsonb,text,uuid,date,bigint,text,text)','jsonb','plpgsql','v',false,false,0,'p_org,p_claims,p_issuer,p_employee,p_date,p_expected,p_digest,p_operation','e2e35ffae60474230d450a4db5d975ae'),
        ('at_private.fence_confirmed_override(uuid,jsonb,text,uuid,uuid,uuid,date,uuid,bigint,text)','jsonb','plpgsql','v',false,false,0,'p_org,p_claims,p_issuer,p_ticket,p_original_session,p_employee,p_date,p_status,p_expected,p_operation','cc9161a7424fede2e4f87c76102af775'),
        ('at_private.lookup_attendance_receipt(uuid,jsonb,text,uuid,date,bigint,text,text)','jsonb','plpgsql','v',false,false,0,'p_org,p_claims,p_issuer,p_employee,p_date,p_expected,p_digest,p_operation','43501172792c2ab2dd3726b16e779235'),
        ('at_private.prune_expired_edit_tickets(uuid,integer)','integer','plpgsql','v',false,false,0,'p_org,p_limit','b6c64394dff752d6b270fb6940e69027'),
        ('at_private.require_active_role(uuid,uuid,uuid)','text','plpgsql','v',false,false,0,'p_org,p_actor,p_session','fcca6bc7be92d770c510e730e06227e7'),
        ('at_private.require_edit_scope(uuid,uuid,uuid,uuid,date)','text','plpgsql','v',false,false,0,'p_org,p_actor,p_session,p_employee,p_day','f722868213e1a59148e45e8e906682d5'),
        ('at_private.require_fresh_edit_ticket(timestamptz,date)','void','plpgsql','v',false,false,0,'p_expires,p_day','5eddfd14c7d36ad09039aeb81062b506'),
        ('at_private.require_session_binding(uuid,uuid)','void','plpgsql','v',false,false,0,'p_actor,p_session','8ccd02b220c1fcc7ad0e809fc86e3f6d'),
        ('at_private.require_verified_context(uuid,jsonb,text)','uuid','plpgsql','v',false,false,0,'p_org,p_claims,p_issuer','4be085abfcdfdd8c395be3beba611a0f'),
        ('at_private.resolve_pending_sync(uuid,uuid,uuid,uuid,date,date,date,uuid,uuid,uuid,bigint,text)','at_private.pending_resolution_receipts','plpgsql','v',false,false,0,'p_org,p_actor,p_operation,p_employee,p_first,p_through,p_reviewed_today,p_pending,p_new,p_origin,p_boundary_revision,p_reason','0e68fa296c709134f806a16930359d22'),
        ('at_private.submit_attendance_edit(uuid,jsonb,text,uuid,uuid,bigint)','jsonb','plpgsql','v',false,false,1,'p_org,p_claims,p_issuer,p_ticket,p_status,p_confirm_revision','eabb477eb23f1aa83c2af56e81fd1de2'),
        ('public.at_guard_employee_period()','trigger','plpgsql','v',false,false,0,'','5fc68a17f43137de6a6e20edc4d5caf0'),
        ('public.at_guard_grant_members()','trigger','plpgsql','v',false,false,0,'','0b467f6abddf7355c183bf6c326ed568'),
        ('public.at_reject_immutable_change()','trigger','plpgsql','v',false,false,0,'','10e08efe545c7c51d598bcec7e29c466'),
        ('public.at_reserve_employee_code()','trigger','plpgsql','v',false,false,0,'','c56610a220373adecd70525e6e7047e3')
    ) select count(*) into bad_definitions from expected e
    where not exists (select 1 from pg_proc p join pg_language l on l.oid=p.prolang
        where p.oid=to_regprocedure(e.signature) and p.prorettype=to_regtype(e.return_type)
          and p.prokind='f' and l.lanname=e.lang and p.provolatile::text=e.vol
          and p.prosecdef=e.definer and p.proisstrict=e.is_strict and p.pronargdefaults=e.defaults
          and coalesce(p.proargnames,array[]::text[])=case when e.arg_names='' then array[]::text[] else string_to_array(e.arg_names,',') end
          and not p.proretset and not p.proleakproof and p.proparallel='u' and p.provariadic=0
          and p.proargmodes is null and p.proallargtypes is null
          and p.proconfig in (array['search_path=""'],array['search_path='])
          and md5(p.prosrc)=e.body_md5);
    raise notice 'ownership mismatches: %', bad_ownership;
    raise notice 'routine definition mismatches: %', bad_definitions;
    raise notice 'access boundary counts: roles %, schemas %, tables %, policies %, table ACL %, functions %, function ACL %, helpers %, sequences %',
        bad_roles,bad_schemas,bad_tables,bad_policies,bad_table_acl,bad_functions,bad_function_acl,bad_hooks,bad_sequences;
    if bad_roles<>0 or bad_schemas<>0 or bad_tables<>0 or bad_policies<>0 or bad_table_acl<>0
        or bad_functions<>0 or bad_function_acl<>0 or bad_hooks<>0 or bad_sequences<>0 or bad_definitions<>0 or bad_ownership<>0 then
        raise exception 'access boundary preflight: target mismatch' using errcode='23514';
    end if;
    raise notice 'PASS: isolated access boundary shape only; no deployment authorized';
end $$;
rollback;
