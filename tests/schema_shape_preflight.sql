-- Read-only target schema shape gate; not a migration or proof of all constraints.
-- Run against an isolated restored copy after the proposed migration, not production.
\set ON_ERROR_STOP on
begin transaction isolation level repeatable read read only;
set local search_path = pg_catalog;
set local row_security = off;
set local lock_timeout = '5s';
set local statement_timeout = '120s';
do $$
declare
    bad_tables bigint;
    bad_columns bigint;
    bad_keys bigint;
    bad_indexes bigint;
    bad_triggers bigint;
    bad_handlers bigint;
    bad_checks bigint;
    bad_defaults bigint;
    bad_ri bigint;
begin
    -- Expectations are from the final CREATE TABLE statements, not from the target.
    with expected(rel) as (values
        ('public.at_attendance'),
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
        ('public.at_audit_logs'),
        ('public.at_leave_permission_grants'),
        ('public.at_leave_permission_members'),
        ('at_private.attendance_receipts'),
        ('at_private.attendance_operation_fences'),
        ('at_private.grant_receipts'),
        ('at_private.grant_receipt_members'),
        ('at_private.correction_receipts'),
        ('at_private.pending_resolution_receipts'),
        ('at_private.rollover_provenance'),
        ('at_private.attendance_edit_roles'),
        ('at_private.attendance_edit_tickets')
    )
    select count(*) into bad_tables from expected e
    where not exists (select 1 from pg_class t where t.oid=to_regclass(e.rel)
        and t.relkind='r' and t.relpersistence='p' and t.relrowsecurity);
    -- Require the exact base type and nullability of each listed column.
    with expected(rel,col,typ,required) as (values
        ('public.at_imported_source_shifts','organization_id','uuid',true),
        ('public.at_imported_source_shifts','source_snapshot_id','uuid',true),
        ('public.at_imported_source_shifts','source_id','text',true),
        ('public.at_imported_source_shifts','name','text',true),
        ('public.at_imported_source_shifts','is_default_unassigned','bigint',true),
        ('public.at_imported_source_shifts','created_at','text',true),
        ('public.at_imported_source_shifts','updated_at','text',true),
        ('public.at_imported_source_statuses','organization_id','uuid',true),
        ('public.at_imported_source_statuses','source_snapshot_id','uuid',true),
        ('public.at_imported_source_statuses','source_id','text',true),
        ('public.at_imported_source_statuses','code_key','text',true),
        ('public.at_imported_source_statuses','name','text',true),
        ('public.at_imported_source_statuses','symbol','text',true),
        ('public.at_imported_source_statuses','color_hex','text',true),
        ('public.at_imported_source_statuses','text_color_hex','text',true),
        ('public.at_imported_source_statuses','is_system','bigint',true),
        ('public.at_imported_source_statuses','is_smart_pending','bigint',true),
        ('public.at_imported_source_statuses','is_archived','bigint',true),
        ('public.at_imported_source_statuses','sort_order','bigint',true),
        ('public.at_imported_source_statuses','created_at','text',true),
        ('public.at_imported_source_statuses','updated_at','text',true),
        ('public.at_imported_source_employees','organization_id','uuid',true),
        ('public.at_imported_source_employees','source_snapshot_id','uuid',true),
        ('public.at_imported_source_employees','source_id','text',true),
        ('public.at_imported_source_employees','employee_code','text',true),
        ('public.at_imported_source_employees','rank','text',true),
        ('public.at_imported_source_employees','full_name','text',true),
        ('public.at_imported_source_employees','shift_id','text',true),
        ('public.at_imported_source_employees','joined_date','text',true),
        ('public.at_imported_source_employees','is_active','bigint',true),
        ('public.at_imported_source_employees','removed_date','text',false),
        ('public.at_imported_source_employees','imported_unknown_shift_name','text',false),
        ('public.at_imported_source_employees','version','bigint',true),
        ('public.at_imported_source_employees','created_at','text',true),
        ('public.at_imported_source_employees','updated_at','text',true),
        ('public.at_imported_source_users','organization_id','uuid',true),
        ('public.at_imported_source_users','source_snapshot_id','uuid',true),
        ('public.at_imported_source_users','source_id','text',true),
        ('public.at_imported_source_users','username','text',true),
        ('public.at_imported_source_users','full_name','text',true),
        ('public.at_imported_source_users','role','text',true),
        ('public.at_imported_source_users','linked_employee_id','text',false),
        ('public.at_imported_source_users','is_active','bigint',true),
        ('public.at_imported_source_users','is_protected_root','bigint',true),
        ('public.at_imported_source_users','created_at','text',true),
        ('public.at_imported_source_users','updated_at','text',true),
        ('public.at_imported_source_meta','organization_id','uuid',true),
        ('public.at_imported_source_meta','source_snapshot_id','uuid',true),
        ('public.at_imported_source_meta','meta_key','text',true),
        ('public.at_imported_source_meta','meta_value','text',true),
        ('public.at_imported_excel_runs','organization_id','uuid',true),
        ('public.at_imported_excel_runs','source_snapshot_id','uuid',true),
        ('public.at_imported_excel_runs','source_id','text',true),
        ('public.at_imported_excel_runs','source_actor_user_id','text',true),
        ('public.at_imported_excel_runs','created_at','text',true),
        ('public.at_imported_excel_runs','total_rows','bigint',true),
        ('public.at_imported_excel_runs','imported_count','bigint',true),
        ('public.at_imported_excel_runs','rejected_count','bigint',true),
        ('public.at_imported_excel_rows','organization_id','uuid',true),
        ('public.at_imported_excel_rows','source_snapshot_id','uuid',true),
        ('public.at_imported_excel_rows','source_run_id','text',true),
        ('public.at_imported_excel_rows','excel_row_number','bigint',true),
        ('public.at_imported_excel_rows','outcome','text',true),
        ('public.at_imported_excel_rows','source_employee_id','text',false),
        ('public.at_imported_excel_rows','details','text',true),
        ('public.at_imported_reminder_notes','organization_id','uuid',true),
        ('public.at_imported_reminder_notes','source_snapshot_id','uuid',true),
        ('public.at_imported_reminder_notes','source_id','text',true),
        ('public.at_imported_reminder_notes','title','text',true),
        ('public.at_imported_reminder_notes','message','text',true),
        ('public.at_imported_reminder_notes','author','text',true),
        ('public.at_imported_reminder_notes','created_at','text',true),
        ('public.at_imported_reminder_notes','reminder_date','date',false),
        ('public.at_imported_reminder_notes','reminder_time','text',true),
        ('public.at_imported_reminder_notes','repeat_count','bigint',true),
        ('public.at_imported_reminder_notes','interval_minutes','bigint',true),
        ('public.at_imported_reminder_notes','stopped','boolean',true),
        ('public.at_imported_reminder_notes','deleted','boolean',true),
        ('public.at_imported_reminder_notes','legacy_single','boolean',true),
        ('public.at_imported_reminder_notes','source_rowid','bigint',true),
        ('public.at_imported_reminder_deliveries','organization_id','uuid',true),
        ('public.at_imported_reminder_deliveries','source_snapshot_id','uuid',true),
        ('public.at_imported_reminder_deliveries','source_note_id','text',true),
        ('public.at_imported_reminder_deliveries','source_user_id','text',true),
        ('public.at_imported_reminder_deliveries','shown_count','bigint',true),
        ('public.at_imported_reminder_deliveries','next_at_millis','bigint',true),
        ('public.at_employee_membership_periods','organization_id','uuid',true),
        ('public.at_employee_membership_periods','employee_id','uuid',true),
        ('public.at_employee_membership_periods','start_date','date',true),
        ('public.at_employee_membership_periods','end_date','date',false),
        ('public.at_grant_member_periods','organization_id','uuid',true),
        ('public.at_grant_member_periods','grant_id','uuid',true),
        ('public.at_grant_member_periods','employee_id','uuid',true),
        ('public.at_grant_member_periods','period_start','date',true),
        ('public.at_excluded_attendance','organization_id','uuid',true),
        ('public.at_imported_active_attendance','organization_id','uuid',true),
        ('public.at_imported_employee_history','organization_id','uuid',true),
        ('public.at_imported_employee_history','source_snapshot_id','uuid',true),
        ('public.at_imported_employee_history','source_id','text',true),
        ('public.at_imported_employee_history','employee_id','uuid',true),
        ('public.at_imported_employee_history','effective_date','date',true),
        ('public.at_imported_employee_history','employee_code','text',true),
        ('public.at_imported_employee_history','full_name','text',true),
        ('public.at_imported_employee_history','rank','text',true),
        ('public.at_imported_employee_history','shift_id','uuid',true),
        ('public.at_imported_employee_history','shift_name_snapshot','text',false),
        ('public.at_imported_employee_history','changed_by_user_id','text',false),
        ('public.at_imported_employee_history','changed_by_name','text',true),
        ('public.at_imported_employee_history','created_at','text',true),
        ('public.at_imported_employee_history','source_rowid','bigint',true),
        ('public.at_imported_status_history','organization_id','uuid',true),
        ('public.at_imported_status_history','source_snapshot_id','uuid',true),
        ('public.at_imported_status_history','source_id','text',true),
        ('public.at_imported_status_history','status_id','uuid',true),
        ('public.at_imported_status_history','effective_date','date',true),
        ('public.at_imported_status_history','name','text',true),
        ('public.at_imported_status_history','symbol','text',true),
        ('public.at_imported_status_history','color_hex','text',true),
        ('public.at_imported_status_history','text_color_hex','text',true),
        ('public.at_imported_status_history','created_at','text',true),
        ('public.at_imported_status_history','source_rowid','bigint',true),
        ('public.at_excluded_attendance','source_id','text',true),
        ('public.at_imported_active_attendance','source_snapshot_id','uuid',true),
        ('public.at_imported_active_attendance','source_id','text',true),
        ('public.at_excluded_attendance','employee_id','uuid',true),
        ('public.at_imported_active_attendance','employee_id','uuid',true),
        ('public.at_excluded_attendance','attendance_date','date',true),
        ('public.at_imported_active_attendance','attendance_date','date',true),
        ('public.at_excluded_attendance','status_id','uuid',true),
        ('public.at_imported_active_attendance','status_id','uuid',true),
        ('public.at_excluded_attendance','source_type','text',true),
        ('public.at_imported_active_attendance','source_type','text',true),
        ('public.at_excluded_attendance','grant_id','uuid',false),
        ('public.at_imported_active_attendance','grant_id','uuid',false),
        ('public.at_excluded_attendance','pending_origin_type','text',false),
        ('public.at_imported_active_attendance','pending_origin_type','text',false),
        ('public.at_excluded_attendance','reason','text',false),
        ('public.at_imported_active_attendance','reason','text',false),
        ('public.at_excluded_attendance','approved_by_user_id','text',false),
        ('public.at_imported_active_attendance','approved_by_user_id','text',false),
        ('public.at_excluded_attendance','approved_by_name','text',false),
        ('public.at_imported_active_attendance','approved_by_name','text',false),
        ('public.at_excluded_attendance','approved_at','text',true),
        ('public.at_imported_active_attendance','approved_at','text',true),
        ('public.at_excluded_attendance','version','bigint',true),
        ('public.at_imported_active_attendance','version','bigint',true),
        ('public.at_imported_audit_events','organization_id','uuid',true),
        ('public.at_imported_audit_events','source_snapshot_id','uuid',true),
        ('public.at_imported_audit_events','source_id','bigint',true),
        ('public.at_imported_audit_events','action_name','text',true),
        ('public.at_imported_audit_events','actor_user_id','text',false),
        ('public.at_imported_audit_events','actor_name','text',true),
        ('public.at_imported_audit_events','target_display','text',true),
        ('public.at_imported_audit_events','created_at','text',true),
        ('public.at_imported_audit_events','before_details','text',true),
        ('public.at_imported_audit_events','after_details','text',true),
        ('public.at_imported_audit_events','transaction_id','text',false),
        ('public.at_imported_audit_deletions','organization_id','uuid',true),
        ('public.at_imported_audit_deletions','source_snapshot_id','uuid',true),
        ('public.at_imported_audit_deletions','event_digest','text',true),
        ('public.at_imported_audit_deletions','deleted_count','bigint',true),
        ('public.at_attendance','organization_id','uuid',true),
        ('public.at_attendance','employee_id','uuid',true),
        ('public.at_attendance','official_date','date',true),
        ('public.at_attendance','status_id','uuid',true),
        ('public.at_attendance','revision','bigint',true),
        ('at_private.correction_receipts','organization_id','uuid',true),
        ('at_private.correction_receipts','operation_id','uuid',true),
        ('at_private.correction_receipts','actor_user_id','uuid',true),
        ('at_private.correction_receipts','employee_id','uuid',true),
        ('at_private.correction_receipts','official_date','date',true),
        ('at_private.correction_receipts','reviewed_today','date',true),
        ('at_private.correction_receipts','old_status_id','uuid',true),
        ('at_private.correction_receipts','new_status_id','uuid',true),
        ('at_private.correction_receipts','expected_revision','bigint',true),
        ('at_private.correction_receipts','revision','bigint',true),
        ('at_private.correction_receipts','exceptional','boolean',true),
        ('at_private.correction_receipts','reason','text',true),
        ('at_private.correction_receipts','anchor_grant_id','uuid',false),
        ('at_private.correction_receipts','anchor_revision','bigint',false),
        ('at_private.correction_receipts','audit_id','uuid',true),
        ('at_private.correction_receipts','created_at','timestamptz',true),
        ('at_private.attendance_edit_roles','organization_id','uuid',true),
        ('at_private.attendance_edit_roles','operation_id','text',true),
        ('at_private.attendance_edit_roles','actor_role','text',true),
        ('at_private.attendance_edit_tickets','id','uuid',true),
        ('at_private.attendance_edit_tickets','organization_id','uuid',true),
        ('at_private.attendance_edit_tickets','actor_user_id','uuid',true),
        ('at_private.attendance_edit_tickets','session_id','uuid',true),
        ('at_private.attendance_edit_tickets','employee_id','uuid',true),
        ('at_private.attendance_edit_tickets','official_date','date',true),
        ('at_private.attendance_edit_tickets','base_revision','bigint',true),
        ('at_private.attendance_edit_tickets','expires_at','timestamptz',true),
        ('at_private.attendance_edit_tickets','reviewed_revision','bigint',false),
        ('at_private.attendance_edit_tickets','reviewed_status','uuid',false),
        ('at_private.attendance_edit_tickets','committed_operation','text',false),
        ('at_private.attendance_edit_tickets','committed_status','uuid',false),
        ('at_private.grant_receipts','organization_id','uuid',true),
        ('at_private.grant_receipts','grant_id','uuid',true),
        ('at_private.grant_receipt_members','organization_id','uuid',true),
        ('at_private.grant_receipt_members','grant_id','uuid',true),
        ('at_private.grant_receipt_members','employee_id','uuid',true),
        ('at_private.grant_receipt_members','audit_id','uuid',true),
        ('public.at_leave_permission_grants','organization_id','uuid',true),
        ('public.at_leave_permission_grants','id','uuid',true),
        ('public.at_leave_permission_grants','grant_type','text',true),
        ('public.at_leave_permission_grants','scope_type','text',true),
        ('public.at_leave_permission_grants','source_shift_id','uuid',false),
        ('public.at_leave_permission_grants','source_shift_name_snapshot','text',false),
        ('public.at_leave_permission_grants','start_date','date',true),
        ('public.at_leave_permission_grants','end_date','date',true),
        ('public.at_leave_permission_grants','reason','text',true),
        ('public.at_leave_permission_grants','created_by_user_id','uuid',false),
        ('public.at_leave_permission_grants','created_at','timestamptz',true),
        ('public.at_leave_permission_grants','is_frozen','boolean',true),
        ('public.at_leave_permission_members','organization_id','uuid',true),
        ('public.at_leave_permission_members','grant_id','uuid',true),
        ('public.at_leave_permission_members','employee_id','uuid',true),
        ('public.at_audit_logs','organization_id','uuid',true),
        ('public.at_audit_logs','id','uuid',true),
        ('public.at_audit_logs','actor_user_id','uuid',false),
        ('public.at_audit_logs','action_name','text',true),
        ('public.at_audit_logs','target_employee_id','uuid',false),
        ('public.at_audit_logs','created_at','timestamptz',true),
        ('at_private.pending_resolution_receipts','organization_id','uuid',true),
        ('at_private.pending_resolution_receipts','operation_id','uuid',true),
        ('at_private.pending_resolution_receipts','actor_user_id','uuid',true),
        ('at_private.pending_resolution_receipts','employee_id','uuid',true),
        ('at_private.pending_resolution_receipts','first_date','date',true),
        ('at_private.pending_resolution_receipts','through_date','date',true),
        ('at_private.pending_resolution_receipts','reviewed_today','date',true),
        ('at_private.pending_resolution_receipts','pending_status_id','uuid',true),
        ('at_private.pending_resolution_receipts','new_status_id','uuid',true),
        ('at_private.pending_resolution_receipts','origin_grant_id','uuid',true),
        ('at_private.pending_resolution_receipts','boundary_revision','bigint',false),
        ('at_private.pending_resolution_receipts','reason','text',true),
        ('at_private.pending_resolution_receipts','audit_id','uuid',true),
        ('at_private.pending_resolution_receipts','created_at','timestamptz',true),
        ('at_private.rollover_provenance','organization_id','uuid',true),
        ('at_private.rollover_provenance','employee_id','uuid',true),
        ('at_private.rollover_provenance','official_date','date',true),
        ('at_private.rollover_provenance','status_id','uuid',true),
        ('at_private.rollover_provenance','revision','bigint',true),
        ('at_private.rollover_provenance','source_type','text',true),
        ('at_private.rollover_provenance','grant_id','uuid',false),
        ('at_private.rollover_provenance','pending_origin_type','text',false),
        ('at_private.rollover_provenance','previous_revision','bigint',false),
        ('at_private.rollover_provenance','audit_id','uuid',true),
        ('at_private.attendance_operation_fences','organization_id','uuid',true),
        ('at_private.attendance_operation_fences','actor_user_id','uuid',true),
        ('at_private.attendance_operation_fences','operation_id','text',true),
        ('at_private.attendance_operation_fences','employee_id','uuid',true),
        ('at_private.attendance_operation_fences','official_date','date',true),
        ('at_private.attendance_operation_fences','expected_revision','bigint',true),
        ('at_private.attendance_operation_fences','content_digest','text',true),
        ('at_private.attendance_operation_fences','created_at','timestamptz',true),
        ('at_private.attendance_receipts','organization_id','uuid',true),
        ('at_private.attendance_receipts','operation_id','text',true),
        ('at_private.attendance_receipts','actor_user_id','uuid',true),
        ('at_private.attendance_receipts','employee_id','uuid',true),
        ('at_private.attendance_receipts','official_date','date',true),
        ('at_private.attendance_receipts','status_id','uuid',true),
        ('at_private.attendance_receipts','expected_revision','bigint',true),
        ('at_private.attendance_receipts','revision','bigint',true),
        ('at_private.attendance_receipts','content_digest','text',true),
        ('at_private.attendance_receipts','audit_id','uuid',true),
        ('at_private.attendance_receipts','created_at','timestamptz',true)
    )
    select count(*) into bad_columns from expected e
    where not exists (select 1 from pg_attribute a where a.attrelid=to_regclass(e.rel)
        and a.attname=e.col and a.attnum>0 and not a.attisdropped
        and a.atttypid=to_regtype(e.typ) and a.atttypmod=-1 and a.attnotnull=e.required
        and a.attgenerated='' and a.attidentity='');
    -- Check actual ordered column sets and referenced keys, not constraint names.
    with expected(rel,kind,cols,ref,refcols) as (values
        ('public.at_imported_source_shifts','p','organization_id,source_snapshot_id,source_id','',''),
        ('public.at_imported_source_shifts','f','organization_id','public.at_organizations','id'),
        ('public.at_imported_source_statuses','p','organization_id,source_snapshot_id,source_id','',''),
        ('public.at_imported_source_statuses','f','organization_id','public.at_organizations','id'),
        ('public.at_imported_source_employees','p','organization_id,source_snapshot_id,source_id','',''),
        ('public.at_imported_source_employees','f','organization_id','public.at_organizations','id'),
        ('public.at_imported_source_users','p','organization_id,source_snapshot_id,source_id','',''),
        ('public.at_imported_source_users','f','organization_id','public.at_organizations','id'),
        ('public.at_imported_source_meta','p','organization_id,source_snapshot_id,meta_key','',''),
        ('public.at_imported_source_meta','f','organization_id','public.at_organizations','id'),
        ('public.at_imported_excel_runs','p','organization_id,source_snapshot_id,source_id','',''),
        ('public.at_imported_excel_runs','f','organization_id','public.at_organizations','id'),
        ('public.at_imported_excel_rows','p','organization_id,source_snapshot_id,source_run_id,excel_row_number','',''),
        ('public.at_imported_excel_rows','f','organization_id,source_snapshot_id,source_run_id','public.at_imported_excel_runs','organization_id,source_snapshot_id,source_id'),
        ('public.at_imported_reminder_notes','p','organization_id,source_snapshot_id,source_id','',''),
        ('public.at_imported_reminder_notes','u','organization_id,source_snapshot_id,source_rowid','',''),
        ('public.at_imported_reminder_notes','f','organization_id','public.at_organizations','id'),
        ('public.at_imported_reminder_deliveries','p','organization_id,source_snapshot_id,source_note_id,source_user_id','',''),
        ('public.at_imported_reminder_deliveries','f','organization_id,source_snapshot_id,source_note_id','public.at_imported_reminder_notes','organization_id,source_snapshot_id,source_id'),
        ('public.at_employee_membership_periods','p','organization_id,employee_id,start_date','',''),
        ('public.at_employee_membership_periods','f','organization_id,employee_id','public.at_employees','organization_id,id'),
        ('public.at_grant_member_periods','p','organization_id,grant_id,employee_id','',''),
        ('public.at_grant_member_periods','f','organization_id,grant_id,employee_id','public.at_leave_permission_members','organization_id,grant_id,employee_id'),
        ('public.at_grant_member_periods','f','organization_id,employee_id,period_start','public.at_employee_membership_periods','organization_id,employee_id,start_date'),
        ('public.at_excluded_attendance','p','organization_id,source_id','',''),
        ('public.at_imported_active_attendance','u','organization_id,source_snapshot_id,employee_id,attendance_date','',''),
        ('public.at_imported_active_attendance','p','organization_id,source_snapshot_id,source_id','',''),
        ('public.at_imported_employee_history','p','organization_id,source_snapshot_id,source_id','',''),
        ('public.at_imported_employee_history','u','organization_id,source_snapshot_id,source_rowid','',''),
        ('public.at_imported_employee_history','f','organization_id,employee_id','public.at_employees','organization_id,id'),
        ('public.at_imported_employee_history','f','organization_id,shift_id','public.at_shifts','organization_id,id'),
        ('public.at_imported_status_history','p','organization_id,source_snapshot_id,source_id','',''),
        ('public.at_imported_status_history','u','organization_id,source_snapshot_id,source_rowid','',''),
        ('public.at_imported_status_history','f','organization_id,status_id','public.at_statuses','organization_id,id'),
        ('public.at_imported_audit_events','p','organization_id,source_snapshot_id,source_id','',''),
        ('public.at_imported_audit_events','f','organization_id','public.at_organizations','id'),
        ('public.at_imported_audit_deletions','p','organization_id,source_snapshot_id,event_digest','',''),
        ('public.at_imported_audit_deletions','f','organization_id','public.at_organizations','id'),
        ('public.at_excluded_attendance','f','organization_id,employee_id','public.at_employees','organization_id,id'),
        ('public.at_imported_active_attendance','f','organization_id,employee_id','public.at_employees','organization_id,id'),
        ('public.at_excluded_attendance','f','organization_id,status_id','public.at_statuses','organization_id,id'),
        ('public.at_imported_active_attendance','f','organization_id,status_id','public.at_statuses','organization_id,id'),
        ('public.at_excluded_attendance','f','organization_id,grant_id','public.at_leave_permission_grants','organization_id,id'),
        ('public.at_imported_active_attendance','f','organization_id,grant_id','public.at_leave_permission_grants','organization_id,id'),
        ('public.at_attendance','p','organization_id,employee_id,official_date','',''),
        ('public.at_attendance','f','organization_id,employee_id','public.at_employees','organization_id,id'),
        ('public.at_attendance','f','organization_id,status_id','public.at_statuses','organization_id,id'),
        ('at_private.correction_receipts','p','organization_id,operation_id','',''),
        ('at_private.correction_receipts','f','organization_id,actor_user_id','public.at_memberships','organization_id,user_id'),
        ('at_private.correction_receipts','f','organization_id,employee_id,official_date','public.at_attendance','organization_id,employee_id,official_date'),
        ('at_private.correction_receipts','f','organization_id,old_status_id','public.at_statuses','organization_id,id'),
        ('at_private.correction_receipts','f','organization_id,new_status_id','public.at_statuses','organization_id,id'),
        ('at_private.correction_receipts','f','organization_id,anchor_grant_id','public.at_leave_permission_grants','organization_id,id'),
        ('at_private.correction_receipts','f','organization_id,audit_id','public.at_audit_logs','organization_id,id'),
        ('at_private.attendance_edit_roles','p','organization_id,operation_id','',''),
        ('at_private.attendance_edit_roles','f','organization_id,operation_id','at_private.attendance_receipts','organization_id,operation_id'),
        ('at_private.attendance_edit_tickets','p','id','',''),
        ('at_private.attendance_edit_tickets','f','organization_id,actor_user_id','public.at_memberships','organization_id,user_id'),
        ('at_private.attendance_edit_tickets','f','organization_id,employee_id','public.at_employees','organization_id,id'),
        ('at_private.attendance_edit_tickets','f','organization_id,committed_operation','at_private.attendance_receipts','organization_id,operation_id'),
        ('at_private.grant_receipts','p','organization_id,grant_id','',''),
        ('at_private.grant_receipts','f','organization_id,grant_id','public.at_leave_permission_grants','organization_id,id'),
        ('at_private.grant_receipt_members','p','organization_id,grant_id,employee_id','',''),
        ('at_private.grant_receipt_members','u','organization_id,audit_id','',''),
        ('at_private.grant_receipt_members','f','organization_id,grant_id','at_private.grant_receipts','organization_id,grant_id'),
        ('at_private.grant_receipt_members','f','organization_id,grant_id,employee_id','public.at_leave_permission_members','organization_id,grant_id,employee_id'),
        ('at_private.grant_receipt_members','f','organization_id,audit_id','public.at_audit_logs','organization_id,id'),
        ('public.at_leave_permission_grants','f','organization_id','public.at_organizations','id'),
        ('public.at_leave_permission_grants','p','organization_id,id','',''),
        ('public.at_leave_permission_grants','f','organization_id,source_shift_id','public.at_shifts','organization_id,id'),
        ('public.at_leave_permission_grants','f','organization_id,created_by_user_id','public.at_memberships','organization_id,user_id'),
        ('public.at_leave_permission_members','p','organization_id,grant_id,employee_id','',''),
        ('public.at_leave_permission_members','f','organization_id,grant_id','public.at_leave_permission_grants','organization_id,id'),
        ('public.at_leave_permission_members','f','organization_id,employee_id','public.at_employees','organization_id,id'),
        ('public.at_audit_logs','f','organization_id','public.at_organizations','id'),
        ('public.at_audit_logs','p','organization_id,id','',''),
        ('public.at_audit_logs','f','organization_id,actor_user_id','public.at_memberships','organization_id,user_id'),
        ('public.at_audit_logs','f','organization_id,target_employee_id','public.at_employees','organization_id,id'),
        ('at_private.pending_resolution_receipts','p','organization_id,operation_id','',''),
        ('at_private.pending_resolution_receipts','f','organization_id,actor_user_id','public.at_memberships','organization_id,user_id'),
        ('at_private.pending_resolution_receipts','f','organization_id,employee_id,first_date','public.at_attendance','organization_id,employee_id,official_date'),
        ('at_private.pending_resolution_receipts','f','organization_id,employee_id,through_date','public.at_attendance','organization_id,employee_id,official_date'),
        ('at_private.pending_resolution_receipts','f','organization_id,origin_grant_id,employee_id','public.at_leave_permission_members','organization_id,grant_id,employee_id'),
        ('at_private.pending_resolution_receipts','f','organization_id,pending_status_id','public.at_statuses','organization_id,id'),
        ('at_private.pending_resolution_receipts','f','organization_id,new_status_id','public.at_statuses','organization_id,id'),
        ('at_private.pending_resolution_receipts','f','organization_id,audit_id','public.at_audit_logs','organization_id,id'),
        ('at_private.rollover_provenance','p','organization_id,employee_id,official_date,revision','',''),
        ('at_private.rollover_provenance','f','organization_id,employee_id,official_date','public.at_attendance','organization_id,employee_id,official_date'),
        ('at_private.rollover_provenance','f','organization_id,status_id','public.at_statuses','organization_id,id'),
        ('at_private.rollover_provenance','f','organization_id,grant_id,employee_id','public.at_leave_permission_members','organization_id,grant_id,employee_id'),
        ('at_private.rollover_provenance','f','organization_id,audit_id','public.at_audit_logs','organization_id,id'),
        ('at_private.attendance_operation_fences','p','organization_id,actor_user_id,operation_id','',''),
        ('at_private.attendance_operation_fences','f','organization_id,actor_user_id','public.at_memberships','organization_id,user_id'),
        ('at_private.attendance_operation_fences','f','organization_id,employee_id','public.at_employees','organization_id,id'),
        ('at_private.attendance_receipts','p','organization_id,operation_id','',''),
        ('at_private.attendance_receipts','u','organization_id,audit_id','',''),
        ('at_private.attendance_receipts','f','organization_id,audit_id','public.at_audit_logs','organization_id,id'),
        ('at_private.attendance_receipts','f','organization_id,actor_user_id','public.at_memberships','organization_id,user_id'),
        ('at_private.attendance_receipts','f','organization_id,employee_id,official_date','public.at_attendance','organization_id,employee_id,official_date'),
        ('at_private.attendance_receipts','f','organization_id,status_id','public.at_statuses','organization_id,id')
    )
    select count(*) into bad_keys from expected e
    where not exists (select 1 from pg_constraint c join pg_index i on i.indexrelid=c.conindid
        where c.conrelid=to_regclass(e.rel) and c.contype::text=e.kind
          and c.convalidated and coalesce((to_jsonb(c)->>'conenforced')::boolean,true)
          and not c.condeferrable and not c.condeferred
          and i.indisvalid and i.indisready and i.indislive and i.indisunique and i.indimmediate
          and i.indpred is null and i.indexprs is null
          and array(select a.attname::text from unnest(c.conkey) with ordinality k(num,ord)
            join pg_attribute a on a.attrelid=c.conrelid and a.attnum=k.num and not a.attisdropped
            order by k.ord)=string_to_array(e.cols,',')
          and (e.kind<>'f' or (c.confrelid=to_regclass(nullif(e.ref,''))
            and c.confupdtype='a' and c.confdeltype='a' and c.confmatchtype='s'
            and array(select a.attname::text from unnest(c.confkey) with ordinality k(num,ord)
              join pg_attribute a on a.attrelid=c.confrelid and a.attnum=k.num and not a.attisdropped
              order by k.ord)=string_to_array(e.refcols,','))));
    -- Verify presence and immediate enforcement of the membership exclusion index.
    -- The isolated history fixtures also exercise its inclusive date semantics.
    if not exists (select 1 from pg_constraint c join pg_index i on i.indexrelid=c.conindid
        join pg_class x on x.oid=i.indexrelid join pg_am am on am.oid=x.relam
        where c.conrelid=to_regclass('public.at_employee_membership_periods')
          and c.conname='at_employee_period_no_overlap' and c.contype='x'
          and c.convalidated and not c.condeferrable and not c.condeferred
          and i.indisexclusion and i.indisvalid and i.indisready and i.indislive
          and am.amname='gist' and i.indpred is null and i.indnkeyatts=3) then
        bad_keys := bad_keys + 1;
    end if;
    -- The four required access-path indexes must be usable and non-partial.
    with expected(rel,cols) as (values
        ('public.at_attendance','organization_id,official_date'),
        ('at_private.attendance_edit_tickets','organization_id,expires_at,id'),
        ('public.at_leave_permission_members','organization_id,employee_id'),
        ('public.at_grant_member_periods','organization_id,employee_id,period_start'),
        ('public.at_excluded_attendance','organization_id,employee_id,attendance_date'),
        ('public.at_imported_active_attendance','organization_id,employee_id,attendance_date'),
        ('public.at_audit_logs','organization_id,created_at,id')
    )
    select count(*) into bad_indexes from expected e
    where not exists (select 1 from pg_index i join pg_class x on x.oid=i.indexrelid
        join pg_am am on am.oid=x.relam
        where i.indrelid=to_regclass(e.rel) and am.amname='btree'
          and i.indisvalid and i.indisready and i.indislive and i.indpred is null and i.indexprs is null
          and array(select a.attname::text from unnest(i.indkey::smallint[]) with ordinality k(num,ord)
            join pg_attribute a on a.attrelid=i.indrelid and a.attnum=k.num and not a.attisdropped
            where k.ord<=i.indnkeyatts order by k.ord)=string_to_array(e.cols,','));
    -- Require all source-defined row triggers, including the exact event mask and handler.
    -- Origin and always modes both enforce the intended protection for ordinary writes.
    with expected(rel,trg,handler,events,cols,predicate) as (values
        ('at_private.attendance_edit_roles','at_edit_role_immutable','public.at_reject_immutable_change()',27,'',''),
        ('at_private.attendance_receipts','at_capture_attendance_role','at_private.capture_attendance_role()',5,'',''),
        ('at_private.attendance_operation_fences','at_operation_fence_immutable','public.at_reject_immutable_change()',27,'',''),
        ('at_private.attendance_receipts','at_receipt_immutable','public.at_reject_immutable_change()',27,'',''),
        ('at_private.correction_receipts','at_correction_receipt_immutable','public.at_reject_immutable_change()',27,'',''),
        ('at_private.grant_receipt_members','at_grant_receipt_member_immutable','public.at_reject_immutable_change()',27,'',''),
        ('at_private.grant_receipts','at_grant_receipt_immutable','public.at_reject_immutable_change()',27,'',''),
        ('at_private.pending_resolution_receipts','at_pending_resolution_immutable','public.at_reject_immutable_change()',27,'',''),
        ('at_private.rollover_provenance','at_rollover_provenance_immutable','public.at_reject_immutable_change()',27,'',''),
        ('public.at_audit_logs','at_audit_immutable','public.at_reject_immutable_change()',27,'',''),
        ('public.at_employee_membership_periods','at_employee_period_immutable','public.at_guard_employee_period()',27,'',''),
        ('public.at_grant_member_periods','at_grant_member_period_immutable','public.at_reject_immutable_change()',27,'',''),
        ('public.at_excluded_attendance','at_excluded_attendance_immutable','public.at_reject_immutable_change()',27,'',''),
        ('public.at_imported_active_attendance','at_imported_active_attendance_immutable','public.at_reject_immutable_change()',27,'',''),
        ('public.at_imported_employee_history','at_imported_employee_history_immutable','public.at_reject_immutable_change()',27,'',''),
        ('public.at_imported_status_history','at_imported_status_history_immutable','public.at_reject_immutable_change()',27,'',''),
        ('public.at_imported_reminder_notes','at_imported_reminder_notes_immutable','public.at_reject_immutable_change()',27,'',''),
        ('public.at_imported_reminder_deliveries','at_imported_reminder_deliveries_immutable','public.at_reject_immutable_change()',27,'',''),
        ('public.at_imported_excel_runs','at_imported_excel_runs_immutable','public.at_reject_immutable_change()',27,'',''),
        ('public.at_imported_excel_rows','at_imported_excel_rows_immutable','public.at_reject_immutable_change()',27,'',''),
        ('public.at_imported_source_shifts','at_imported_source_shifts_immutable','public.at_reject_immutable_change()',27,'',''),
        ('public.at_imported_source_statuses','at_imported_source_statuses_immutable','public.at_reject_immutable_change()',27,'',''),
        ('public.at_imported_source_employees','at_imported_source_employees_immutable','public.at_reject_immutable_change()',27,'',''),
        ('public.at_imported_source_users','at_imported_source_users_immutable','public.at_reject_immutable_change()',27,'',''),
        ('public.at_imported_source_meta','at_imported_source_meta_immutable','public.at_reject_immutable_change()',27,'',''),
        ('public.at_imported_audit_events','at_imported_audit_events_immutable','public.at_reject_immutable_change()',27,'',''),
        ('public.at_imported_audit_deletions','at_imported_audit_deletions_immutable','public.at_reject_immutable_change()',27,'',''),
        ('public.at_employee_code_registry','at_registry_immutable','public.at_reject_immutable_change()',27,'',''),
        ('public.at_employee_history','at_reserve_historical_code','public.at_reserve_employee_code()',21,'employee_code,organization_id,employee_id',''),
        ('public.at_employees','at_reserve_current_code','public.at_reserve_employee_code()',21,'employee_code,organization_id,id',''),
        ('public.at_leave_permission_grants','at_frozen_grant','public.at_reject_immutable_change()',27,'','old.is_frozen'),
        ('public.at_leave_permission_members','at_frozen_members','public.at_guard_grant_members()',31,'',''),
        ('public.at_reminder_notes','at_notes_immutable','at_private.guard_reminder_note_state()',27,'','')
    )
    select count(*) into bad_triggers from expected e
    where not exists (select 1 from pg_trigger t
        where t.tgrelid=to_regclass(e.rel) and t.tgname=e.trg
          and t.tgfoid=to_regprocedure(e.handler) and t.tgtype=e.events
          and not t.tgisinternal and t.tgenabled in ('O','A')
          and t.tgnargs=0 and t.tgconstraint=0
          and t.tgoldtable is null and t.tgnewtable is null
          and array(select a.attname::text from unnest(t.tgattr::smallint[]) with ordinality k(num,ord)
            join pg_attribute a on a.attrelid=t.tgrelid and a.attnum=k.num and not a.attisdropped
            order by k.ord)=string_to_array(e.cols,',')
          and ((e.predicate='' and t.tgqual is null) or
            (e.predicate='old.is_frozen' and t.tgqual is not null
             and position(' WHEN (old.is_frozen) EXECUTE FUNCTION ' in pg_get_triggerdef(t.oid))>0)));
    -- Exact source-body fingerprints detect replaced/no-op handlers. This is a strict
    -- drift detector, not a signature or proof of equivalent behavior.
    with expected(handler,body_md5) as (values
        ('at_private.capture_attendance_role()','0c9d43a3288749afda1023ab7957f210'),
        ('at_private.guard_reminder_note_state()','2355f8c22dabe016a789f42c3021e6c6'),
        ('public.at_guard_employee_period()','5fc68a17f43137de6a6e20edc4d5caf0'),
        ('public.at_guard_grant_members()','0b467f6abddf7355c183bf6c326ed568'),
        ('public.at_reject_immutable_change()','10e08efe545c7c51d598bcec7e29c466'),
        ('public.at_reserve_employee_code()','c56610a220373adecd70525e6e7047e3')
    )
    select count(*) into bad_handlers from expected e
    where not exists (select 1 from pg_proc p join pg_language l on l.oid=p.prolang
        where p.oid=to_regprocedure(e.handler) and p.prokind='f'
          and p.prorettype='trigger'::regtype and l.lanname='plpgsql'
          and not p.prosecdef and p.provolatile='v'
          and p.proconfig in (array['search_path=""'],array['search_path='])
          and md5(p.prosrc)=e.body_md5);
    -- Check count and referenced-column signatures, including zero-check tables.
    -- This detects missing/unvalidated checks, not arbitrary semantic replacements.
    with expected(rel,n) as (values
        ('public.at_imported_source_shifts',1),
        ('public.at_imported_source_statuses',3),
        ('public.at_imported_source_employees',2),
        ('public.at_imported_source_users',2),
        ('public.at_imported_source_meta',1),
        ('public.at_imported_excel_runs',4),
        ('public.at_imported_excel_rows',3),
        ('public.at_imported_reminder_notes',6),
        ('public.at_imported_reminder_deliveries',2),
        ('public.at_attendance',2),
        ('public.at_employee_membership_periods',2),
        ('public.at_grant_member_periods',0),
        ('public.at_excluded_attendance',2),
        ('public.at_imported_active_attendance',2),
        ('public.at_imported_employee_history',1),
        ('public.at_imported_status_history',1),
        ('public.at_imported_audit_events',1),
        ('public.at_imported_audit_deletions',2),
        ('public.at_audit_logs',1),
        ('public.at_leave_permission_grants',5),
        ('public.at_leave_permission_members',0),
        ('at_private.attendance_operation_fences',3),
        ('at_private.attendance_receipts',4),
        ('at_private.grant_receipts',0),
        ('at_private.grant_receipt_members',0),
        ('at_private.correction_receipts',6),
        ('at_private.pending_resolution_receipts',5),
        ('at_private.rollover_provenance',6),
        ('at_private.attendance_edit_roles',1),
        ('at_private.attendance_edit_tickets',3)
    )
    select count(*) into bad_checks from expected e
    where (select count(*) from pg_constraint c where c.conrelid=to_regclass(e.rel)
           and c.contype='c')<>e.n
       or exists (select 1 from pg_constraint c where c.conrelid=to_regclass(e.rel)
           and c.contype='c' and (not c.convalidated or c.connoinherit
             or not coalesce((to_jsonb(c)->>'conenforced')::boolean,true)));
    with expected(rel,cols,n) as (values
        ('public.at_imported_source_shifts','is_default_unassigned',1),
        ('public.at_imported_source_statuses','is_system',1),
        ('public.at_imported_source_statuses','is_smart_pending',1),
        ('public.at_imported_source_statuses','is_archived',1),
        ('public.at_imported_source_employees','is_active',1),
        ('public.at_imported_source_employees','version',1),
        ('public.at_imported_source_users','is_active',1),
        ('public.at_imported_source_users','is_protected_root',1),
        ('public.at_imported_source_meta','meta_key',1),
        ('public.at_imported_excel_runs','total_rows',1),
        ('public.at_imported_excel_runs','imported_count',1),
        ('public.at_imported_excel_runs','rejected_count',1),
        ('public.at_imported_excel_runs','imported_count,rejected_count,total_rows',1),
        ('public.at_imported_excel_rows','excel_row_number',1),
        ('public.at_imported_excel_rows','outcome',1),
        ('public.at_imported_excel_rows','outcome,source_employee_id',1),
        ('public.at_imported_reminder_notes','reminder_time',1),
        ('public.at_imported_reminder_notes','repeat_count',1),
        ('public.at_imported_reminder_notes','interval_minutes',1),
        ('public.at_imported_reminder_notes','source_rowid',1),
        ('public.at_imported_reminder_notes','deleted,stopped',1),
        ('public.at_imported_reminder_notes','legacy_single,repeat_count',1),
        ('public.at_imported_reminder_deliveries','shown_count',1),
        ('public.at_imported_reminder_deliveries','next_at_millis',1),
        ('public.at_attendance','official_date',1),
        ('public.at_employee_membership_periods','start_date',1),
        ('public.at_employee_membership_periods','end_date,start_date',1),
        ('public.at_attendance','revision',1),
        ('public.at_excluded_attendance','attendance_date',1),
        ('public.at_imported_active_attendance','attendance_date',1),
        ('public.at_excluded_attendance','version',1),
        ('public.at_imported_active_attendance','version',1),
        ('public.at_imported_employee_history','source_rowid',1),
        ('public.at_imported_status_history','source_rowid',1),
        ('public.at_imported_audit_events','source_id',1),
        ('public.at_imported_audit_deletions','event_digest',1),
        ('public.at_imported_audit_deletions','deleted_count',1),
        ('public.at_audit_logs','action_name',1),
        ('public.at_leave_permission_grants','end_date,start_date',1),
        ('public.at_leave_permission_grants','grant_type',1),
        ('public.at_leave_permission_grants','grant_type,scope_type,source_shift_id,source_shift_name_snapshot',1),
        ('public.at_leave_permission_grants','reason',1),
        ('public.at_leave_permission_grants','scope_type',1),
        ('at_private.attendance_operation_fences','content_digest',1),
        ('at_private.attendance_operation_fences','expected_revision',1),
        ('at_private.attendance_operation_fences','operation_id',1),
        ('at_private.attendance_receipts','content_digest',1),
        ('at_private.attendance_receipts','expected_revision',1),
        ('at_private.attendance_receipts','expected_revision,revision',1),
        ('at_private.attendance_receipts','operation_id',1),
        ('at_private.correction_receipts','anchor_grant_id,anchor_revision',1),
        ('at_private.correction_receipts','anchor_revision',1),
        ('at_private.correction_receipts','exceptional,reason',1),
        ('at_private.correction_receipts','expected_revision',1),
        ('at_private.correction_receipts','expected_revision,revision',1),
        ('at_private.correction_receipts','new_status_id,old_status_id',1),
        ('at_private.pending_resolution_receipts','boundary_revision',1),
        ('at_private.pending_resolution_receipts','boundary_revision,reviewed_today,through_date',1),
        ('at_private.pending_resolution_receipts','first_date,reviewed_today,through_date',1),
        ('at_private.pending_resolution_receipts','new_status_id,pending_status_id',1),
        ('at_private.pending_resolution_receipts','reason',1),
        ('at_private.rollover_provenance','grant_id,previous_revision,source_type',1),
        ('at_private.rollover_provenance','pending_origin_type',1),
        ('at_private.rollover_provenance','pending_origin_type,source_type',1),
        ('at_private.rollover_provenance','previous_revision',1),
        ('at_private.rollover_provenance','revision',1),
        ('at_private.rollover_provenance','source_type',1),
        ('at_private.attendance_edit_roles','actor_role',1),
        ('at_private.attendance_edit_tickets','base_revision',1),
        ('at_private.attendance_edit_tickets','committed_operation,committed_status',1),
        ('at_private.attendance_edit_tickets','reviewed_revision,reviewed_status',1)
    )
    select bad_checks+count(*) into bad_checks from expected e
    where (select count(*) from pg_constraint c where c.conrelid=to_regclass(e.rel)
        and c.contype='c' and array(select a.attname::text from unnest(c.conkey) k(num)
            join pg_attribute a on a.attrelid=c.conrelid and a.attnum=k.num and not a.attisdropped
            order by a.attname::text collate "C")=string_to_array(e.cols,','))<>e.n;
    -- Compare selected simple numeric expressions, using the catalog deparser.
    with expected(rel,expr) as (values
        ('public.at_attendance','revision > 0'),
        ('at_private.rollover_provenance','revision = 1'),
        ('at_private.rollover_provenance','previous_revision > 0'),
        ('at_private.correction_receipts','expected_revision > 0'),
        ('at_private.correction_receipts','anchor_revision > 0'),
        ('at_private.pending_resolution_receipts','boundary_revision > 0'),
        ('at_private.attendance_edit_tickets','base_revision >= 0'),
        ('at_private.attendance_receipts','expected_revision >= 0')
    )
    select bad_checks+count(*) into bad_checks from expected e
    where not exists (select 1 from pg_constraint c where c.conrelid=to_regclass(e.rel)
        and c.contype='c' and pg_get_expr(c.conbin,c.conrelid,true)=e.expr);
    -- Validate exact defaults, including absence on every other live column of these tables.
    with expected(rel,col,expr) as (values
        ('public.at_audit_logs','id','gen_random_uuid()'),
        ('public.at_audit_logs','created_at','now()'),
        ('public.at_leave_permission_grants','id','gen_random_uuid()'),
        ('public.at_leave_permission_grants','reason','''''::text'),
        ('public.at_leave_permission_grants','created_at','now()'),
        ('public.at_leave_permission_grants','is_frozen','false'),
        ('at_private.attendance_operation_fences','created_at','clock_timestamp()'),
        ('at_private.attendance_receipts','created_at','now()'),
        ('at_private.correction_receipts','created_at','now()'),
        ('at_private.pending_resolution_receipts','created_at','now()'),
        ('at_private.attendance_edit_tickets','id','gen_random_uuid()')
    ), target_tables(rel) as (values
        ('public.at_attendance'),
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
        ('public.at_audit_logs'),
        ('public.at_leave_permission_grants'),
        ('public.at_leave_permission_members'),
        ('at_private.attendance_receipts'),
        ('at_private.attendance_operation_fences'),
        ('at_private.grant_receipts'),
        ('at_private.grant_receipt_members'),
        ('at_private.correction_receipts'),
        ('at_private.pending_resolution_receipts'),
        ('at_private.rollover_provenance'),
        ('at_private.attendance_edit_roles'),
        ('at_private.attendance_edit_tickets')
    ), actual as (
        select t.rel,a.attname::text as col,pg_get_expr(d.adbin,d.adrelid,true) as expr
        from target_tables t join pg_attribute a on a.attrelid=to_regclass(t.rel)
        join pg_attrdef d on d.adrelid=a.attrelid and d.adnum=a.attnum
        where a.attnum>0 and not a.attisdropped
    )
    select count(*) into bad_defaults from expected e full join actual a using(rel,col)
    where e.expr is distinct from a.expr;
    -- Foreign keys on the selected ordinary tables use immediate NO ACTION checks.
    -- Require all four internal RI handlers on their actual referencing/referenced relations.
    with target_tables(rel) as (values
        ('public.at_attendance'),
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
        ('public.at_audit_logs'),
        ('public.at_leave_permission_grants'),
        ('public.at_leave_permission_members'),
        ('at_private.attendance_receipts'),
        ('at_private.attendance_operation_fences'),
        ('at_private.grant_receipts'),
        ('at_private.grant_receipt_members'),
        ('at_private.correction_receipts'),
        ('at_private.pending_resolution_receipts'),
        ('at_private.rollover_provenance'),
        ('at_private.attendance_edit_roles'),
        ('at_private.attendance_edit_tickets')
    ), handlers(handler,events,child_side) as (values
        ('RI_FKey_check_ins',5,true),('RI_FKey_check_upd',17,true),
        ('RI_FKey_noaction_del',9,false),('RI_FKey_noaction_upd',17,false)
    )
    select count(*) into bad_ri from pg_constraint c join target_tables e on c.conrelid=to_regclass(e.rel)
    where c.contype='f' and ((select count(*) from pg_trigger t where t.tgconstraint=c.oid)<>4
      or exists (select 1 from handlers h where not exists (
        select 1 from pg_trigger t join pg_proc p on p.oid=t.tgfoid
        join pg_namespace n on n.oid=p.pronamespace
        where t.tgconstraint=c.oid and t.tgisinternal and t.tgenabled in ('O','A')
          and t.tgtype=h.events and not t.tgdeferrable and not t.tginitdeferred
          and t.tgrelid=case when h.child_side then c.conrelid else c.confrelid end
          and t.tgconstrrelid=case when h.child_side then c.confrelid else c.conrelid end
          and t.tgnargs=0 and t.tgqual is null and n.nspname='pg_catalog' and p.proname=h.handler)));
    raise notice 'schema shape counts: tables %, columns %, keys %, indexes %',bad_tables,bad_columns,bad_keys,bad_indexes;
    raise notice 'schema protection counts: triggers %, handlers %',bad_triggers,bad_handlers;
    raise notice 'schema constraint counts: checks %, defaults %, foreign-key triggers %',bad_checks,bad_defaults,bad_ri;
    if bad_tables<>0 or bad_columns<>0 or bad_keys<>0 or bad_indexes<>0
        or bad_triggers<>0 or bad_handlers<>0
        or bad_checks<>0 or bad_defaults<>0 or bad_ri<>0 then
        raise exception 'schema shape preflight: target mismatch' using errcode='23514';
    end if;
    raise notice 'PASS: selected target schema shape only; no migration performed or authorized';
end $$;
rollback;
