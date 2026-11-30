-- Disposable fixture. Claims simulate trusted verifier output.
begin;
insert into auth.users(id) values ('aa000000-0000-4000-8000-000000000001'),('aa000000-0000-4000-8000-000000000002');
insert into public.at_organizations(id,name) values ('bb000000-0000-4000-8000-000000000001','notes test'),('bb000000-0000-4000-8000-000000000002','other org');
insert into public.at_shifts(organization_id,id,name) values ('bb000000-0000-4000-8000-000000000001','cc000000-0000-4000-8000-000000000001','test');
insert into public.at_employees(organization_id,id,employee_code,full_name,rank,shift_id,joined_date) values ('bb000000-0000-4000-8000-000000000001','dd000000-0000-4000-8000-000000000001','001','test employee','test','cc000000-0000-4000-8000-000000000001','2025-01-01');
insert into public.at_memberships(organization_id,user_id,role,linked_employee_id,active) values ('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001','super_admin',null,true),('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000002','supervisor','dd000000-0000-4000-8000-000000000001',true);
insert into auth.sessions(id,user_id) values ('ff000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001'),('ff000000-0000-4000-8000-000000000002','aa000000-0000-4000-8000-000000000002');
do $$ declare
    org uuid:='bb000000-0000-4000-8000-000000000001';
    note uuid:='ee000000-0000-4000-8000-000000000001';
    scheduled uuid:='ee000000-0000-4000-8000-000000000002';
    today date:=(statement_timestamp() at time zone 'Asia/Aden')::date;
    issuer text:='https://test.invalid/auth/v1';
    n bigint:=floor(extract(epoch from clock_timestamp()));
    admin_claims jsonb; supervisor_claims jsonb;
begin
    admin_claims:=jsonb_build_object('iss',issuer,'sub','aa000000-0000-4000-8000-000000000001','session_id','ff000000-0000-4000-8000-000000000001','aud','authenticated','role','authenticated','is_anonymous',false,'iat',n-10,'exp',n+600);
    supervisor_claims:=admin_claims||jsonb_build_object('sub','aa000000-0000-4000-8000-000000000002','session_id','ff000000-0000-4000-8000-000000000002');
    perform at_private.dispatch_reminder_note(org,admin_claims,issuer,note,'title','message',today,time '00:00',1,15);
    perform at_private.dispatch_reminder_note(org,admin_claims,issuer,note,'title','message',today,time '00:00',1,15);
    if (select count(*) from public.at_reminder_notes)<>1 or (select count(*) from public.at_audit_logs)<>1 then raise exception 'duplicate reminder'; end if;
    begin
        perform at_private.dispatch_reminder_note(org,admin_claims,issuer,note,'different','message',today);
        raise exception 'changed replay accepted';
    exception when insufficient_privilege then null; end;
    begin
        perform at_private.dispatch_reminder_note(org,supervisor_claims,issuer,note,'title','message',today,time '00:00',1,15);
        raise exception 'supervisor published note';
    exception when insufficient_privilege then null; end;
    perform at_private.dispatch_reminder_note(org,admin_claims,issuer,scheduled,'future','message',today+1,time '14:30',3,45);
    begin
        perform at_private.dispatch_reminder_note(org,admin_claims,issuer,scheduled,'future','message',today+2,time '14:30',3,45);
        raise exception 'changed schedule replay accepted';
    exception when insufficient_privilege then null; end;
    begin
        perform at_private.dispatch_reminder_read(org,supervisor_claims,issuer,scheduled);
        raise exception 'early receipt accepted';
    exception when insufficient_privilege then null; end;
    begin
        perform at_private.dispatch_reminder_note(org,admin_claims,issuer,'ee000000-0000-4000-8000-000000000003','past','message',today-1);
        raise exception 'past date accepted';
    exception when invalid_parameter_value then null; end;
    perform at_private.dispatch_reminder_read(org,supervisor_claims,issuer,note);
    perform at_private.dispatch_reminder_read(org,supervisor_claims,issuer,note);
    if (select next_at-read_at from public.at_reminder_reads) is distinct from interval '15 minutes' then raise exception 'incorrect repeat delay'; end if;
    begin
        perform at_private.dispatch_reminder_note(org,admin_claims,issuer,note,'title','message',today,time '00:00',1,10);
        raise exception 'invalid interval accepted';
    exception when invalid_parameter_value then null; end;
    begin
        perform at_private.dispatch_reminder_note(org,admin_claims,issuer,note,'title','message',today,time '00:00',1,60);
        raise exception 'changed interval replay accepted';
    exception when insufficient_privilege then null; end;
    if (select count(*) from public.at_reminder_reads)<>1 or (select shown_count from public.at_reminder_reads)<>1 then raise exception 'duplicate read receipt'; end if;
    begin
        perform at_private.dispatch_reminder_state(org,supervisor_claims,issuer,note,false);
        raise exception 'supervisor stopped note';
    exception when insufficient_privilege then null; end;
end $$;
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000002',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}',true);
do $$ begin
 if (select count(*) from public.at_reminder_notes)<>1 or (select count(*) from public.at_reminder_reads)<>1 then raise exception 'supervisor reminder not visible'; end if;
end $$;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000001',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000001","session_id":"ff000000-0000-4000-8000-000000000001","role":"authenticated"}',true);
do $$ begin
 if (select count(*) from public.at_reminder_notes)<>2 or exists(select 1 from public.at_reminder_reads) then raise exception 'other user read state exposed'; end if;
end $$;
reset role;
-- Reminder reads and receipts must also fail for a revoked session.
delete from auth.sessions where id='ff000000-0000-4000-8000-000000000002';
set local role authenticated;
select set_config('request.jwt.claim.sub','aa000000-0000-4000-8000-000000000002',true);
select set_config('request.jwt.claims','{"sub":"aa000000-0000-4000-8000-000000000002","session_id":"ff000000-0000-4000-8000-000000000002","role":"authenticated"}',true);
do $$ begin
 if exists(select 1 from public.at_reminder_notes) or exists(select 1 from public.at_reminder_reads) then raise exception 'revoked reminder session read accepted'; end if;
end $$;
reset role;
do $$ declare
    org uuid:='bb000000-0000-4000-8000-000000000001';
    note uuid:='ee000000-0000-4000-8000-000000000001';
    scheduled uuid:='ee000000-0000-4000-8000-000000000002';
    issuer text:='https://test.invalid/auth/v1';
    n bigint:=floor(extract(epoch from clock_timestamp()));
    claims jsonb;
begin
    claims:=jsonb_build_object('iss',issuer,'sub','aa000000-0000-4000-8000-000000000001','session_id','ff000000-0000-4000-8000-000000000001','aud','authenticated','role','authenticated','is_anonymous',false,'iat',n-10,'exp',n+600);
    perform at_private.dispatch_reminder_state(org,claims,issuer,scheduled,false);
    perform at_private.dispatch_reminder_state(org,claims,issuer,note,true);
    if not exists(select 1 from public.at_reminder_notes where id=scheduled and stopped and not deleted) or
       not exists(select 1 from public.at_reminder_notes where id=note and stopped and deleted) then raise exception 'state transition failed'; end if;
    begin
       perform at_private.dispatch_reminder_read(org,claims,issuer,note,0);
       raise exception 'deleted reminder accepted';
    exception when insufficient_privilege then null; end;
end $$;
rollback;
