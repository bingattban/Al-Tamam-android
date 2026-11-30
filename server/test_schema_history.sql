-- Run only after schema.sql and schema_history.sql in a disposable database; fixtures roll back.
begin;
insert into auth.users(id) values
 ('aa000000-0000-4000-8000-000000000001'),
 ('aa000000-0000-4000-8000-000000000002'),
 ('aa000000-0000-4000-8000-000000000003'),
 ('aa000000-0000-4000-8000-000000000004');
insert into auth.sessions(id,user_id) values
 ('fa000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001'),
 ('fa000000-0000-4000-8000-000000000002','aa000000-0000-4000-8000-000000000002'),
 ('fa000000-0000-4000-8000-000000000003','aa000000-0000-4000-8000-000000000003'),
 ('fa000000-0000-4000-8000-000000000004','aa000000-0000-4000-8000-000000000004');
insert into public.at_organizations(id,name) values
 ('bb000000-0000-4000-8000-000000000001','test A'),
 ('bb000000-0000-4000-8000-000000000002','test B');
insert into public.at_shifts(organization_id,id,name)
 select id,'cc000000-0000-4000-8000-000000000001','test shift' from public.at_organizations where id in ('bb000000-0000-4000-8000-000000000001','bb000000-0000-4000-8000-000000000002');
insert into public.at_employees(organization_id,id,employee_code,full_name,rank,shift_id,joined_date) values
 ('bb000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001','001','test one','test','cc000000-0000-4000-8000-000000000001','2026-01-01'),
 ('bb000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000002','002','test two','test','cc000000-0000-4000-8000-000000000001','2026-01-01'),
 ('bb000000-0000-4000-8000-000000000002','dd000000-0000-4000-8000-000000000001','001','test other','test','cc000000-0000-4000-8000-000000000001','2026-01-01');

-- Preserve historical gaps and tenant isolation.
insert into public.at_employee_membership_periods values ('bb000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001','2026-01-01','2026-01-10');
insert into public.at_employee_membership_periods values ('bb000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001','2026-01-12',null);
insert into public.at_employee_membership_periods values ('bb000000-0000-4000-8000-000000000002','dd000000-0000-4000-8000-000000000001','2026-01-01',null);
do $$ begin
    if exists(select 1 from public.at_employee_membership_periods where organization_id='bb000000-0000-4000-8000-000000000001' and employee_id='dd000000-0000-4000-8000-000000000001' and date '2026-01-11' between start_date and coalesce(end_date,date '9999-12-31')) then raise exception 'membership gap lost'; end if;
    begin
      insert into public.at_employee_membership_periods values ('bb000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001','2026-01-10','2026-01-11');
      raise exception 'overlapping inclusive period accepted';
    exception when exclusion_violation then null; end;
    begin
      insert into public.at_employee_membership_periods values ('bb000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001','2026-01-20',null);
      raise exception 'second open period accepted';
    exception when exclusion_violation then null; end;
    begin
      insert into public.at_employee_membership_periods values ('bb000000-0000-4000-8000-000000000002','dd000000-0000-4000-8000-000000000002','2026-01-01',null);
      raise exception 'cross tenant period accepted';
    exception when foreign_key_violation then null; end;
    begin
      insert into public.at_employee_membership_periods values ('bb000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000002','2026-01-20','2026-01-19');
      raise exception 'reversed membership dates accepted';
    exception when check_violation or data_exception then null; end;
    begin
      update public.at_employee_membership_periods set end_date=null where end_date='2026-01-10';
      raise exception 'closed period reopened';
    exception when check_violation then null; end;
    begin
      update public.at_employee_membership_periods set start_date='2026-01-11' where start_date='2026-01-12';
      raise exception 'period identity rewritten';
    exception when check_violation then null; end;
    begin
      delete from public.at_employee_membership_periods;
      raise exception 'period deleted';
    exception when check_violation then null; end;
end $$;
update public.at_employee_membership_periods set end_date='2026-01-15' where organization_id='bb000000-0000-4000-8000-000000000001' and start_date='2026-01-12';
insert into public.at_employee_membership_periods values ('bb000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001','2026-01-16',null);
insert into public.at_memberships(organization_id,user_id,role,linked_employee_id,active) values
 ('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001','super_admin',null,true),
 ('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000002','supervisor','dd000000-0000-4000-8000-000000000001',true),
 ('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000003','admin',null,false);
insert into public.at_supervisor_scope values ('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000002','dd000000-0000-4000-8000-000000000001');
insert into public.at_statuses(organization_id,id,code_key,name,symbol,color_hex)
 select id,'ee000000-0000-4000-8000-000000000001','present','test present','P','#0000FF' from public.at_organizations where id in ('bb000000-0000-4000-8000-000000000001','bb000000-0000-4000-8000-000000000002');
insert into public.at_attendance(organization_id,employee_id,official_date,status_id,revision)
 select organization_id,id,'2026-01-01','ee000000-0000-4000-8000-000000000001',1 from public.at_employees where organization_id in ('bb000000-0000-4000-8000-000000000001','bb000000-0000-4000-8000-000000000002');
update public.at_employees set employee_code='003'
 where organization_id='bb000000-0000-4000-8000-000000000001' and id='dd000000-0000-4000-8000-000000000001';
do $$ begin
    if (select count(*) from public.at_employee_code_registry where organization_id='bb000000-0000-4000-8000-000000000001') <> 3 then
      raise exception 'historical code was lost'; end if;
    begin
      update public.at_employees set employee_code='001' where organization_id='bb000000-0000-4000-8000-000000000001' and id='dd000000-0000-4000-8000-000000000002';
      raise exception 'historical code reused';
    exception when unique_violation then null; end;
    begin
      delete from public.at_employee_code_registry where employee_code='001';
      raise exception 'registry deleted';
    exception when check_violation then null; end;
end $$;
insert into public.at_leave_permission_grants(organization_id,id,grant_type,scope_type,start_date,end_date)
 select id,'ff000000-0000-4000-8000-000000000001','leave','individual','2026-02-01','2026-02-02' from public.at_organizations;
insert into public.at_leave_permission_members values
 ('bb000000-0000-4000-8000-000000000001','ff000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001');
update public.at_leave_permission_grants set is_frozen=true where organization_id='bb000000-0000-4000-8000-000000000001';
-- Preserve an old beneficiary link even if the original period ended before
-- the scheduled leave and the employee has since rejoined. No auto-rebinding.
insert into public.at_grant_member_periods values
 ('bb000000-0000-4000-8000-000000000001','ff000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001','2026-01-01');
do $$ begin
    begin
      update public.at_grant_member_periods set period_start='2026-01-16';
      raise exception 'grant period rebound';
    exception when check_violation then null; end;
    begin
      delete from public.at_grant_member_periods;
      raise exception 'grant period deleted';
    exception when check_violation then null; end;
    begin
      insert into public.at_grant_member_periods values ('bb000000-0000-4000-8000-000000000001','ff000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001','2026-01-16');
      raise exception 'duplicate grant period accepted';
    exception when unique_violation then null; end;
    begin
      insert into public.at_grant_member_periods values ('bb000000-0000-4000-8000-000000000002','ff000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001','2026-01-01');
      raise exception 'unlisted beneficiary accepted';
    exception when foreign_key_violation then null; end;
end $$;
insert into public.at_audit_logs(organization_id,action_name) select id,'test' from public.at_organizations;
do $$ begin
    begin
      insert into public.at_leave_permission_members values ('bb000000-0000-4000-8000-000000000001','ff000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000002');
      raise exception 'frozen roster expanded';
    exception when check_violation then null; end;
    begin
      update public.at_leave_permission_grants set is_frozen=false where is_frozen;
      raise exception 'grant unfrozen';
    exception when check_violation then null; end;
    begin
      delete from public.at_leave_permission_members;
      raise exception 'frozen member removed';
    exception when check_violation then null; end;
    begin
      update public.at_audit_logs set action_name='changed';
      raise exception 'audit modified';
    exception when check_violation then null; end;
    begin
      insert into public.at_leave_permission_members values ('bb000000-0000-4000-8000-000000000002','ff000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000002');
      raise exception 'cross tenant grant member accepted';
    exception when foreign_key_violation then null; end;
end $$;
-- The same beneficiary UUID in another institution is a separate identity.
insert into public.at_leave_permission_members values
 ('bb000000-0000-4000-8000-000000000002','ff000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001');
do $$ begin
    begin
      insert into public.at_grant_member_periods values ('bb000000-0000-4000-8000-000000000002','ff000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001','2026-01-16');
      raise exception 'foreign institution period accepted';
    exception when foreign_key_violation then null; end;
end $$;
insert into public.at_grant_member_periods values
 ('bb000000-0000-4000-8000-000000000002','ff000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001','2026-01-01');
-- Two archive identities on the same day, including legacy approval snapshots.
insert into public.at_excluded_attendance(organization_id,source_id,employee_id,attendance_date,status_id,source_type,grant_id,pending_origin_type,reason,approved_by_user_id,approved_by_name,approved_at,version) values
 ('bb000000-0000-4000-8000-000000000001','legacy-001','dd000000-0000-4000-8000-000000000001','2026-01-11','ee000000-0000-4000-8000-000000000001','grant_auto','ff000000-0000-4000-8000-000000000001',null,'test','legacy-user','test approver','2026-01-10T12:00:00',2),
 ('bb000000-0000-4000-8000-000000000001','legacy-002','dd000000-0000-4000-8000-000000000001','2026-01-11','ee000000-0000-4000-8000-000000000001','manual',null,null,null,null,null,'2026-01-10T12:00:00',1),
 ('bb000000-0000-4000-8000-000000000002','legacy-001','dd000000-0000-4000-8000-000000000001','2026-01-11','ee000000-0000-4000-8000-000000000001','manual',null,null,null,null,null,'2026-01-10T12:00:00',1);
do $$ begin
    if (select count(*) from public.at_excluded_attendance) <> 3 or exists(select 1 from public.at_attendance where official_date='2026-01-11') then raise exception 'archive history merged into live attendance'; end if;
    if not exists(select 1 from public.at_excluded_attendance where approved_by_user_id='legacy-user' and approved_at='2026-01-10T12:00:00' and version=2) then raise exception 'archive approval snapshot lost'; end if;
    begin
      update public.at_excluded_attendance set reason='changed';
      raise exception 'archive rewritten';
    exception when check_violation then null; end;
    begin
      delete from public.at_excluded_attendance;
      raise exception 'archive deleted';
    exception when check_violation then null; end;
    begin
      insert into public.at_excluded_attendance select * from public.at_excluded_attendance where source_id='legacy-001';
      raise exception 'duplicate archive identity accepted';
    exception when unique_violation then null; end;
    begin
      insert into public.at_excluded_attendance(organization_id,source_id,employee_id,attendance_date,status_id,source_type,approved_at,version) values ('bb000000-0000-4000-8000-000000000002','invalid','dd000000-0000-4000-8000-000000000002','2026-01-11','ee000000-0000-4000-8000-000000000001','manual','test',1);
      raise exception 'cross tenant archive accepted';
    exception when foreign_key_violation then null; end;
    begin
      insert into public.at_excluded_attendance(organization_id,source_id,employee_id,attendance_date,status_id,source_type,approved_at,version) values ('bb000000-0000-4000-8000-000000000001','invalid','dd000000-0000-4000-8000-000000000001','2026-01-11','ee000000-0000-4000-8000-000000000001','manual','test',0);
      raise exception 'invalid archive revision accepted';
    exception when check_violation then null; end;
end $$;
-- Original active rows are immutable evidence, not active attendance writes.
insert into public.at_imported_active_attendance(organization_id,source_snapshot_id,source_id,employee_id,attendance_date,status_id,source_type,grant_id,pending_origin_type,reason,approved_by_user_id,approved_by_name,approved_at,version) values
 ('bb000000-0000-4000-8000-000000000001','ba000000-0000-4000-8000-000000000001','0007','dd000000-0000-4000-8000-000000000001','2026-01-11','ee000000-0000-4000-8000-000000000001','grant_auto','ff000000-0000-4000-8000-000000000001',null,'original reason','legacy-user','original approver','original timestamp',3),
 ('bb000000-0000-4000-8000-000000000002','ba000000-0000-4000-8000-000000000001','0007','dd000000-0000-4000-8000-000000000001','2026-01-11','ee000000-0000-4000-8000-000000000001','manual',null,null,null,null,null,'original timestamp',1);
do $$ begin
    if (select count(*) from public.at_imported_active_attendance) <> 2 or exists(select 1 from public.at_attendance where official_date='2026-01-11') then raise exception 'original active history merged into live attendance'; end if;
    if not exists(select 1 from public.at_imported_active_attendance where approved_by_user_id='legacy-user' and approved_at='original timestamp' and version=3 and source_id='0007') then raise exception 'original active approval lost'; end if;
    begin
      update public.at_imported_active_attendance set reason='changed';
      raise exception 'original active history rewritten';
    exception when check_violation then null; end;
    begin
      delete from public.at_imported_active_attendance;
      raise exception 'original active history deleted';
    exception when check_violation then null; end;
    begin
      insert into public.at_imported_active_attendance select * from public.at_imported_active_attendance;
      raise exception 'duplicate original active identity accepted';
    exception when unique_violation then null; end;
    begin
      insert into public.at_imported_active_attendance select organization_id,source_snapshot_id,'another-id',employee_id,attendance_date,status_id,source_type,grant_id,pending_origin_type,reason,approved_by_user_id,approved_by_name,approved_at,version from public.at_imported_active_attendance where approved_by_user_id='legacy-user';
      raise exception 'duplicate original active day accepted';
    exception when unique_violation then null; end;
    begin
      insert into public.at_imported_active_attendance(organization_id,source_snapshot_id,source_id,employee_id,attendance_date,status_id,source_type,approved_at,version) values ('bb000000-0000-4000-8000-000000000002','ba000000-0000-4000-8000-000000000001','foreign','dd000000-0000-4000-8000-000000000002','2026-01-12','ee000000-0000-4000-8000-000000000001','manual','original',1);
      raise exception 'foreign original active employee accepted';
    exception when foreign_key_violation then null; end;
end $$;
insert into public.at_imported_employee_history(organization_id,source_snapshot_id,source_id,employee_id,effective_date,employee_code,full_name,rank,shift_id,shift_name_snapshot,changed_by_user_id,changed_by_name,created_at,source_rowid) select id,'ba000000-0000-4000-8000-000000000001','0007','dd000000-0000-4000-8000-000000000001','2026-01-01','001','original employee','rank','cc000000-0000-4000-8000-000000000001','original shift','legacy-user','original actor','original timestamp',7 from public.at_organizations where id in ('bb000000-0000-4000-8000-000000000001','bb000000-0000-4000-8000-000000000002');
do $$ begin
    if (select count(*) from public.at_imported_employee_history where source_id='0007' and source_rowid=7 and created_at='original timestamp') <> 2 then raise exception 'original definition evidence lost'; end if;
    begin
      update public.at_imported_employee_history set created_at='changed';
      raise exception 'original definition rewritten';
    exception when check_violation then null; end;
    begin
      delete from public.at_imported_employee_history;
      raise exception 'original definition deleted';
    exception when check_violation then null; end;
    begin
      insert into public.at_imported_employee_history select * from public.at_imported_employee_history;
      raise exception 'duplicate original definition accepted';
    exception when unique_violation then null; end;
end $$;
insert into public.at_imported_status_history(organization_id,source_snapshot_id,source_id,status_id,effective_date,name,symbol,color_hex,text_color_hex,created_at,source_rowid) select id,'ba000000-0000-4000-8000-000000000001','0007','ee000000-0000-4000-8000-000000000001','2026-01-01','original status','P','#0000FF','#FFFFFF','original timestamp',7 from public.at_organizations where id in ('bb000000-0000-4000-8000-000000000001','bb000000-0000-4000-8000-000000000002');
do $$ begin
    if (select count(*) from public.at_imported_status_history where source_id='0007' and source_rowid=7 and created_at='original timestamp') <> 2 then raise exception 'original definition evidence lost'; end if;
    begin
      update public.at_imported_status_history set created_at='changed';
      raise exception 'original definition rewritten';
    exception when check_violation then null; end;
    begin
      delete from public.at_imported_status_history;
      raise exception 'original definition deleted';
    exception when check_violation then null; end;
    begin
      insert into public.at_imported_status_history select * from public.at_imported_status_history;
      raise exception 'duplicate original definition accepted';
    exception when unique_violation then null; end;
end $$;
-- Original integer IDs are scoped to the approved source snapshot, not live receipts.
insert into public.at_imported_audit_events values
 ('bb000000-0000-4000-8000-000000000001','ba000000-0000-4000-8000-000000000001',1,'legacy event','local-user','Original actor','Original target','legacy time','before','after','local-tx'),
 ('bb000000-0000-4000-8000-000000000001','ba000000-0000-4000-8000-000000000001',2,'legacy event','local-user','Original actor','Original target','legacy time','before','after','local-tx'),
 ('bb000000-0000-4000-8000-000000000002','ba000000-0000-4000-8000-000000000001',1,'legacy event',null,'Other actor','Other target','legacy time','','',null);
insert into public.at_imported_audit_deletions values
 ('bb000000-0000-4000-8000-000000000001','ba000000-0000-4000-8000-000000000001','aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa',2),
 ('bb000000-0000-4000-8000-000000000002','ba000000-0000-4000-8000-000000000001','aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa',1);
do $$ begin
    if (select count(*) from public.at_imported_audit_events where actor_user_id='local-user' and before_details='before' and after_details='after' and transaction_id='local-tx') <> 2
       or (select deleted_count from public.at_imported_audit_deletions where organization_id='bb000000-0000-4000-8000-000000000001') <> 2
       or exists(select 1 from public.at_audit_logs where action_name='legacy event') then raise exception 'audit import evidence lost'; end if;
    begin
      insert into public.at_imported_audit_events select * from public.at_imported_audit_events where organization_id='bb000000-0000-4000-8000-000000000001' and source_id=1;
      raise exception 'duplicate imported audit accepted';
    exception when unique_violation then null; end;
    begin
      insert into public.at_imported_audit_events values ('bb000000-0000-4000-8000-000000000001','ba000000-0000-4000-8000-000000000001',0,'invalid',null,'actor','target','time','','',null);
      raise exception 'invalid imported audit id accepted';
    exception when check_violation then null; end;
    begin
      insert into public.at_imported_audit_deletions values ('bb000000-0000-4000-8000-000000000001','ba000000-0000-4000-8000-000000000001','invalid',1);
      raise exception 'invalid audit deletion marker accepted';
    exception when check_violation then null; end;
    begin
      insert into public.at_imported_audit_deletions values ('bb000000-0000-4000-8000-000000000001','ba000000-0000-4000-8000-000000000001',repeat('b',64),0);
      raise exception 'invalid audit deletion marker accepted';
    exception when check_violation then null; end;
    begin
      update public.at_imported_audit_events set after_details='changed';
      raise exception 'imported audit rewritten';
    exception when check_violation then null; end;
    begin
      delete from public.at_imported_audit_deletions;
      raise exception 'audit deletion marker removed';
    exception when check_violation then null; end;
end $$;
-- Undated legacy notes and deleted-account delivery IDs are inert original evidence.
insert into public.at_imported_reminder_notes select id,'ba000000-0000-4000-8000-000000000001','legacy','title','message','original author','original time',null,'00:00',1,5,true,true,true,7 from public.at_organizations;
insert into public.at_imported_reminder_deliveries select id,'ba000000-0000-4000-8000-000000000001','legacy','deleted-local-user',1,1704153600123 from public.at_organizations;
do $$ begin
    if (select count(*) from public.at_imported_reminder_notes where reminder_date is null and legacy_single and deleted and author='original author') <> 2 or (select count(*) from public.at_imported_reminder_deliveries where source_user_id='deleted-local-user' and next_at_millis=1704153600123) <> 2 then raise exception 'original reminder evidence lost'; end if;
    begin
      insert into public.at_imported_reminder_deliveries select * from public.at_imported_reminder_deliveries;
      raise exception 'duplicate reminder evidence accepted';
    exception when unique_violation then null; end;
    begin
      insert into public.at_imported_reminder_deliveries values ('bb000000-0000-4000-8000-000000000001','ba000000-0000-4000-8000-000000000002','legacy','deleted-local-user',1,0);
      raise exception 'foreign snapshot receipt accepted';
    exception when foreign_key_violation then null; end;
    begin
      update public.at_imported_reminder_notes set deleted=false;
      raise exception 'original reminder rewritten';
    exception when check_violation then null; end;
    begin
      delete from public.at_imported_reminder_deliveries;
      raise exception 'original delivery deleted';
    exception when check_violation then null; end;
    begin
      insert into public.at_imported_reminder_deliveries values ('bb000000-0000-4000-8000-000000000001','ba000000-0000-4000-8000-000000000001','legacy','bad',1,-1);
      raise exception 'negative receipt time accepted';
    exception when check_violation then null; end;
end $$;
-- Excel import evidence is inert and scoped to its source snapshot.
insert into public.at_imported_excel_runs select id,'ba000000-0000-4000-8000-000000000001','0001','deleted-local-user','original time',2,1,1 from public.at_organizations;
insert into public.at_imported_excel_rows select id,'ba000000-0000-4000-8000-000000000001','0001',2,'imported','0007','original detail' from public.at_organizations;
insert into public.at_imported_excel_rows select id,'ba000000-0000-4000-8000-000000000001','0001',1048576,'rejected',null,'original rejection' from public.at_organizations;
do $$ begin
    if (select count(*) from public.at_imported_excel_runs where source_actor_user_id='deleted-local-user' and total_rows=2) <> 2 or (select count(*) from public.at_imported_excel_rows where source_employee_id='0007') <> 2 then raise exception 'Excel evidence lost'; end if;
    begin
      insert into public.at_imported_excel_rows select * from public.at_imported_excel_rows;
      raise exception 'duplicate Excel row accepted';
    exception when unique_violation then null; end;
    begin
      insert into public.at_imported_excel_rows values ('bb000000-0000-4000-8000-000000000001','ba000000-0000-4000-8000-000000000002','0001',3,'rejected',null,'orphan');
      raise exception 'foreign snapshot Excel row accepted';
    exception when foreign_key_violation then null; end;
    begin
      insert into public.at_imported_excel_runs values ('bb000000-0000-4000-8000-000000000001','ba000000-0000-4000-8000-000000000001','bad','actor','time',2,1,0);
      raise exception 'invalid Excel count accepted';
    exception when check_violation then null; end;
    begin
      insert into public.at_imported_excel_rows values ('bb000000-0000-4000-8000-000000000001','ba000000-0000-4000-8000-000000000001','0001',3,'rejected','0007','bad');
      raise exception 'rejected Excel employee accepted';
    exception when check_violation then null; end;
    begin
      update public.at_imported_excel_runs set created_at='rewritten';
      raise exception 'Excel evidence rewritten';
    exception when check_violation then null; end;
    begin
      delete from public.at_imported_excel_rows;
      raise exception 'Excel row evidence deleted';
    exception when check_violation then null; end;
end $$;
insert into public.at_imported_source_shifts select id,'ba000000-0000-4000-8000-000000000001','0007','original',1,'original','original' from public.at_organizations;
do $$ begin
    if (select count(*) from public.at_imported_source_shifts) <> 2 then raise exception 'source evidence lost'; end if;
    begin
      insert into public.at_imported_source_shifts select * from public.at_imported_source_shifts;
      raise exception 'duplicate source evidence accepted';
    exception when unique_violation then null; end;
    begin
      update public.at_imported_source_shifts set source_snapshot_id=source_snapshot_id;
      raise exception 'source evidence rewrite accepted';
    exception when check_violation then null; end;
    begin
      delete from public.at_imported_source_shifts;
      raise exception 'source evidence deletion accepted';
    exception when check_violation then null; end;
end $$;
insert into public.at_imported_source_statuses select id,'ba000000-0000-4000-8000-000000000001','0007','original','original','original','original','original',1,1,1,1,'original','original' from public.at_organizations;
do $$ begin
    if (select count(*) from public.at_imported_source_statuses) <> 2 then raise exception 'source evidence lost'; end if;
    begin
      insert into public.at_imported_source_statuses select * from public.at_imported_source_statuses;
      raise exception 'duplicate source evidence accepted';
    exception when unique_violation then null; end;
    begin
      update public.at_imported_source_statuses set source_snapshot_id=source_snapshot_id;
      raise exception 'source evidence rewrite accepted';
    exception when check_violation then null; end;
    begin
      delete from public.at_imported_source_statuses;
      raise exception 'source evidence deletion accepted';
    exception when check_violation then null; end;
end $$;
insert into public.at_imported_source_employees select id,'ba000000-0000-4000-8000-000000000001','0007','original','original','original','original','original',1,null,null,1,'original','original' from public.at_organizations;
do $$ begin
    if (select count(*) from public.at_imported_source_employees) <> 2 then raise exception 'source evidence lost'; end if;
    begin
      insert into public.at_imported_source_employees select * from public.at_imported_source_employees;
      raise exception 'duplicate source evidence accepted';
    exception when unique_violation then null; end;
    begin
      update public.at_imported_source_employees set source_snapshot_id=source_snapshot_id;
      raise exception 'source evidence rewrite accepted';
    exception when check_violation then null; end;
    begin
      delete from public.at_imported_source_employees;
      raise exception 'source evidence deletion accepted';
    exception when check_violation then null; end;
end $$;
insert into public.at_imported_source_users select id,'ba000000-0000-4000-8000-000000000001','0007','original','original','original',null,1,1,'original','original' from public.at_organizations;
do $$ begin
    if (select count(*) from public.at_imported_source_users) <> 2 then raise exception 'source evidence lost'; end if;
    begin
      insert into public.at_imported_source_users select * from public.at_imported_source_users;
      raise exception 'duplicate source evidence accepted';
    exception when unique_violation then null; end;
    begin
      update public.at_imported_source_users set source_snapshot_id=source_snapshot_id;
      raise exception 'source evidence rewrite accepted';
    exception when check_violation then null; end;
    begin
      delete from public.at_imported_source_users;
      raise exception 'source evidence deletion accepted';
    exception when check_violation then null; end;
end $$;
insert into public.at_imported_source_meta select id,'ba000000-0000-4000-8000-000000000001','dataset_kind','DEMO_LOCAL_ONLY' from public.at_organizations;
do $$ begin
    if (select count(*) from public.at_imported_source_meta) <> 2 then raise exception 'source evidence lost'; end if;
    begin
      insert into public.at_imported_source_meta select * from public.at_imported_source_meta;
      raise exception 'duplicate source evidence accepted';
    exception when unique_violation then null; end;
    begin
      update public.at_imported_source_meta set source_snapshot_id=source_snapshot_id;
      raise exception 'source evidence rewrite accepted';
    exception when check_violation then null; end;
    begin
      delete from public.at_imported_source_meta;
      raise exception 'source evidence deletion accepted';
    exception when check_violation then null; end;
end $$;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000001',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000001","role":"authenticated","session_id":"fa000000-0000-4000-8000-000000000001"}',true);
do $$ begin
    if (select count(*) from public.at_imported_audit_events) <> 2 or (select count(*) from public.at_imported_audit_deletions) <> 1 then raise exception 'admin imported audit scope incorrect'; end if;
    begin
      delete from public.at_imported_audit_events;
      raise exception 'client imported audit write accepted';
    exception when insufficient_privilege then null; end;
    if (select count(*) from public.at_imported_source_shifts) <> 1 then raise exception 'admin source evidence scope incorrect'; end if;
    begin
      delete from public.at_imported_source_shifts;
      raise exception 'client source evidence write accepted';
    exception when insufficient_privilege then null; end;
    if (select count(*) from public.at_imported_source_statuses) <> 1 then raise exception 'admin source evidence scope incorrect'; end if;
    begin
      delete from public.at_imported_source_statuses;
      raise exception 'client source evidence write accepted';
    exception when insufficient_privilege then null; end;
    if (select count(*) from public.at_imported_source_employees) <> 1 then raise exception 'admin source evidence scope incorrect'; end if;
    begin
      delete from public.at_imported_source_employees;
      raise exception 'client source evidence write accepted';
    exception when insufficient_privilege then null; end;
    if (select count(*) from public.at_imported_source_users) <> 1 then raise exception 'admin source evidence scope incorrect'; end if;
    begin
      delete from public.at_imported_source_users;
      raise exception 'client source evidence write accepted';
    exception when insufficient_privilege then null; end;
    if (select count(*) from public.at_imported_source_meta) <> 1 then raise exception 'admin source evidence scope incorrect'; end if;
    begin
      delete from public.at_imported_source_meta;
      raise exception 'client source evidence write accepted';
    exception when insufficient_privilege then null; end;
    if (select count(*) from public.at_imported_excel_runs) <> 1 or (select count(*) from public.at_imported_excel_rows) <> 2 then raise exception 'admin Excel evidence scope incorrect'; end if;
    begin
      delete from public.at_imported_excel_rows;
      raise exception 'client Excel evidence write accepted';
    exception when insufficient_privilege then null; end;
    if (select count(*) from public.at_imported_reminder_notes) <> 1 or (select count(*) from public.at_imported_reminder_deliveries) <> 1 then raise exception 'admin original reminder scope incorrect'; end if;
    begin
      delete from public.at_imported_reminder_deliveries;
      raise exception 'client original delivery write accepted';
    exception when insufficient_privilege then null; end;
    if (select count(*) from public.at_imported_employee_history) <> 1 then raise exception 'admin original definition scope incorrect'; end if;
    begin
      delete from public.at_imported_employee_history;
      raise exception 'client original definition write accepted';
    exception when insufficient_privilege then null; end;
    if (select count(*) from public.at_imported_status_history) <> 1 then raise exception 'admin original definition scope incorrect'; end if;
    begin
      delete from public.at_imported_status_history;
      raise exception 'client original definition write accepted';
    exception when insufficient_privilege then null; end;
    if (select count(*) from public.at_imported_active_attendance) <> 1 then raise exception 'admin original active scope incorrect'; end if;
    begin
      delete from public.at_imported_active_attendance;
      raise exception 'client original active write accepted';
    exception when insufficient_privilege then null; end;
    if (select count(*) from public.at_excluded_attendance) <> 2 then raise exception 'admin archive scope incorrect'; end if;
    begin
      delete from public.at_excluded_attendance;
      raise exception 'client archive write accepted';
    exception when insufficient_privilege then null; end;
    if (select count(*) from public.at_grant_member_periods where period_start='2026-01-01') <> 1 then raise exception 'admin grant period scope incorrect'; end if;
    begin
      delete from public.at_grant_member_periods;
      raise exception 'client grant period write accepted';
    exception when insufficient_privilege then null; end;
    if (select count(*) from public.at_employee_membership_periods) <> 3 then raise exception 'admin period scope incorrect'; end if;
    begin
      delete from public.at_employee_membership_periods;
      raise exception 'client period write accepted';
    exception when insufficient_privilege then null; end;
    if (select count(*) from public.at_employee_code_registry) <> 3 or
       (select count(*) from public.at_leave_permission_grants) <> 1 or
       (select count(*) from public.at_leave_permission_members) <> 1 or
       (select count(*) from public.at_audit_logs) <> 1 then raise exception 'admin history scope incorrect'; end if;
    begin
      insert into public.at_audit_logs(organization_id,action_name) values ('bb000000-0000-4000-8000-000000000001','forged');
      raise exception 'client audit write accepted';
    exception when insufficient_privilege then null; end;
end $$;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000002',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000002","role":"authenticated","session_id":"fa000000-0000-4000-8000-000000000002"}',true);
do $$ begin
    if exists(select 1 from public.at_imported_source_shifts) or exists(select 1 from public.at_imported_source_statuses) or exists(select 1 from public.at_imported_source_employees) or exists(select 1 from public.at_imported_source_users) or exists(select 1 from public.at_imported_source_meta) or exists(select 1 from public.at_imported_excel_runs) or exists(select 1 from public.at_imported_excel_rows) or exists(select 1 from public.at_imported_reminder_notes) or exists(select 1 from public.at_imported_reminder_deliveries) or exists(select 1 from public.at_imported_audit_events) or exists(select 1 from public.at_imported_audit_deletions) or exists(select 1 from public.at_imported_employee_history) or exists(select 1 from public.at_imported_status_history) or exists(select 1 from public.at_imported_active_attendance) or exists(select 1 from public.at_excluded_attendance) or exists(select 1 from public.at_grant_member_periods) or exists(select 1 from public.at_employee_membership_periods) or exists(select 1 from public.at_employee_code_registry) or exists(select 1 from public.at_leave_permission_grants)
       or exists(select 1 from public.at_leave_permission_members) or exists(select 1 from public.at_audit_logs)
    then raise exception 'supervisor history disclosure'; end if;
end $$;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000003',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000003","role":"authenticated","session_id":"fa000000-0000-4000-8000-000000000003"}',true);
do $$ begin
    if exists(select 1 from public.at_imported_source_shifts) or exists(select 1 from public.at_imported_source_statuses) or exists(select 1 from public.at_imported_source_employees) or exists(select 1 from public.at_imported_source_users) or exists(select 1 from public.at_imported_source_meta) or exists(select 1 from public.at_imported_excel_runs) or exists(select 1 from public.at_imported_excel_rows) or exists(select 1 from public.at_imported_reminder_notes) or exists(select 1 from public.at_imported_reminder_deliveries) or exists(select 1 from public.at_imported_audit_events) or exists(select 1 from public.at_imported_audit_deletions) or exists(select 1 from public.at_imported_employee_history) or exists(select 1 from public.at_imported_status_history) or exists(select 1 from public.at_imported_active_attendance) or exists(select 1 from public.at_excluded_attendance) or exists(select 1 from public.at_grant_member_periods) or exists(select 1 from public.at_employee_membership_periods) or exists(select 1 from public.at_audit_logs) then raise exception 'disabled account audit disclosure'; end if;
end $$;
reset role;
set local role anon;
do $$ begin
    begin
      perform 1 from public.at_imported_audit_events;
      raise exception 'anonymous imported audit read accepted';
    exception when insufficient_privilege then null; end;
    begin
      perform 1 from public.at_imported_source_shifts;
      raise exception 'anonymous source evidence read accepted';
    exception when insufficient_privilege then null; end;
    begin
      perform 1 from public.at_imported_source_statuses;
      raise exception 'anonymous source evidence read accepted';
    exception when insufficient_privilege then null; end;
    begin
      perform 1 from public.at_imported_source_employees;
      raise exception 'anonymous source evidence read accepted';
    exception when insufficient_privilege then null; end;
    begin
      perform 1 from public.at_imported_source_users;
      raise exception 'anonymous source evidence read accepted';
    exception when insufficient_privilege then null; end;
    begin
      perform 1 from public.at_imported_source_meta;
      raise exception 'anonymous source evidence read accepted';
    exception when insufficient_privilege then null; end;
    begin
      perform 1 from public.at_imported_excel_rows;
      raise exception 'anonymous Excel evidence read accepted';
    exception when insufficient_privilege then null; end;
    begin
      perform 1 from public.at_imported_reminder_deliveries;
      raise exception 'anonymous delivery read accepted';
    exception when insufficient_privilege then null; end;
    begin
      perform 1 from public.at_imported_employee_history;
      raise exception 'anonymous original definition read accepted';
    exception when insufficient_privilege then null; end;
    begin
      perform 1 from public.at_imported_status_history;
      raise exception 'anonymous original definition read accepted';
    exception when insufficient_privilege then null; end;
    begin
      perform 1 from public.at_imported_active_attendance;
      raise exception 'anonymous original active read accepted';
    exception when insufficient_privilege then null; end;
    begin
      perform 1 from public.at_excluded_attendance;
      raise exception 'anonymous archive read accepted';
    exception when insufficient_privilege then null; end;
    begin
      perform 1 from public.at_grant_member_periods;
      raise exception 'anonymous grant period read accepted';
    exception when insufficient_privilege then null; end;
    begin
      perform 1 from public.at_employee_membership_periods;
      raise exception 'anonymous period read accepted';
    exception when insufficient_privilege then null; end;
    begin
      perform 1 from public.at_leave_permission_grants;
      raise exception 'anonymous grant read accepted';
    exception when insufficient_privilege then null; end;
end $$;
reset role;
rollback;
