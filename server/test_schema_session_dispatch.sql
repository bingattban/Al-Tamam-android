-- Disposable fixtures; the JSON represents trusted verifier output, not a JWT signature test.
begin;
do $$
declare
    org uuid := 'bb000000-0000-4000-8000-000000000001';
    other_org uuid := 'bb000000-0000-4000-8000-000000000002';
    actor uuid := 'aa000000-0000-4000-8000-000000000001';
    disabled_actor uuid := 'aa000000-0000-4000-8000-000000000002';
    supervisor uuid := 'aa000000-0000-4000-8000-000000000003';
    employee uuid := 'dd000000-0000-4000-8000-000000000001';
    other_employee uuid := 'dd000000-0000-4000-8000-000000000002';
    shift uuid := 'cc000000-0000-4000-8000-000000000001';
    present uuid := 'ee000000-0000-4000-8000-000000000001';
    absent uuid := 'ee000000-0000-4000-8000-000000000002';
    test_grant_id uuid := 'ff000000-0000-4000-8000-000000000001';
    day date := (clock_timestamp() at time zone 'Asia/Aden')::date;
    month_day date := date_trunc('month', day::timestamp)::date;
    supervisor_operation text;
    operation text; next_operation text; stale_operation text; denied_operation text;
    receipt at_private.attendance_receipts%rowtype;
    present_digest text; absent_digest text;
    issuer text := 'https://test.invalid/auth/v1';
    sid uuid := 'ff000000-0000-4000-8000-000000000010';
    other_sid uuid := 'ff000000-0000-4000-8000-000000000011';
    claims jsonb;
    bad jsonb;
    now_epoch bigint := floor(extract(epoch from clock_timestamp()))::bigint;
begin
    insert into auth.users(id) values(actor),(disabled_actor),(supervisor);
    insert into public.at_organizations(id,name) values(org,'test A'),(other_org,'test B');
    insert into public.at_shifts(organization_id,id,name) values(org,shift,'test shift');
    insert into public.at_employees(organization_id,id,employee_code,full_name,rank,shift_id,joined_date)
        values(org,employee,'001','test employee','test',shift,day-30);
    insert into public.at_employees(organization_id,id,employee_code,full_name,rank,shift_id,joined_date)
        values(org,other_employee,'002','other employee','test',shift,day-30);
    insert into public.at_employee_history values(org,employee,day-30,1,'001','test employee','test',shift),
        (org,other_employee,day-30,1,'002','other employee','test',shift);
    insert into public.at_memberships(organization_id,user_id,role,linked_employee_id,active)
        values(org,actor,'super_admin',null,true),(org,disabled_actor,'admin',null,false),
            (org,supervisor,'supervisor',employee,true);
    insert into public.at_supervisor_scope values(org,supervisor,other_employee);
    insert into public.at_statuses(organization_id,id,code_key,name,symbol,color_hex)
        values(org,present,'present','present','P','#0000FF'),(org,absent,'absent','absent','A','#FF0000');
    insert into public.at_status_history values(org,present,day-30,1,'present','P','#0000FF'),
        (org,absent,day-30,1,'absent','A','#FF0000');
    insert into public.at_months values(org,month_day,'OPEN');
    present_digest := at_private.framed_digest(array['attendance-status-v1',present::text]);
    absent_digest := at_private.framed_digest(array['attendance-status-v1',absent::text]);
    operation := at_private.framed_digest(array['attendance-sync-v1',org::text,employee::text,to_char(day,'YYYY-MM-DD'),'0',present_digest]);
    next_operation := at_private.framed_digest(array['attendance-sync-v1',org::text,employee::text,to_char(day,'YYYY-MM-DD'),'1',absent_digest]);
    stale_operation := at_private.framed_digest(array['attendance-sync-v1',org::text,employee::text,to_char(day,'YYYY-MM-DD'),'0',absent_digest]);
    insert into auth.sessions(id,user_id) values(sid,actor),(other_sid,supervisor);
    claims := jsonb_build_object('iss',issuer,'sub',actor,'session_id',sid,'aud','authenticated',
        'role','authenticated','is_anonymous',false,'iat',now_epoch-10,'exp',now_epoch+600);
    if at_private.require_verified_context(org,claims,issuer) is distinct from actor then
        raise exception 'valid context rejected'; end if;
    for bad in select v from (values
        (claims - 'session_id'), (claims - 'exp'), (claims - 'is_anonymous'),
        (claims || jsonb_build_object('iss','https://other.invalid/auth/v1')),
        (claims || jsonb_build_object('aud','anon')),
        (claims || jsonb_build_object('role','service_role')),
        (claims || jsonb_build_object('is_anonymous',true)),
        (claims || jsonb_build_object('sub','bad')),
        (claims || jsonb_build_object('session_id',other_sid)),
        (claims || jsonb_build_object('exp',now_epoch-1)),
        (claims || jsonb_build_object('exp',(now_epoch+600)::text)),
        (claims || jsonb_build_object('iat',now_epoch+300)),
        (claims || jsonb_build_object('nbf',now_epoch+300))) as cases(v)
    loop
        begin
            perform at_private.dispatch_attendance(org,bad,issuer,employee,day,present,0,operation);
            raise exception 'invalid context accepted';
        exception when insufficient_privilege then null; end;
    end loop;
    begin
        perform at_private.dispatch_attendance(other_org,claims,issuer,employee,day,present,0,operation);
        raise exception 'foreign organization accepted';
    exception when insufficient_privilege then null; end;
    if exists(select 1 from public.at_attendance) or exists(select 1 from public.at_audit_logs) then
        raise exception 'rejected context mutated data'; end if;
    receipt := at_private.dispatch_attendance(org,claims,issuer,employee,day,present,0,operation);
    if receipt.actor_user_id is distinct from actor or receipt.revision is distinct from 1::bigint then
        raise exception 'incorrect dispatch receipt'; end if;
    receipt := at_private.dispatch_attendance(org,claims,issuer,employee,day,present,0,operation);
    if (select count(*) from public.at_audit_logs)<>1 then raise exception 'dispatch duplicated audit'; end if;
    begin
        perform at_private.dispatch_attendance(org,claims,issuer,employee,day-1,present,0,operation);
        raise exception 'historical dispatch accepted';
    exception when check_violation then null; end;
    delete from auth.sessions where id=sid;
    begin
        perform at_private.dispatch_attendance(org,claims,issuer,employee,day,present,0,operation);
        raise exception 'revoked replay accepted';
    exception when insufficient_privilege then null; end;
    -- All five entry points must reject revoked context before evaluating operation arguments.
    begin
        perform at_private.dispatch_grant(org,claims,issuer,null,null,null,null,null,null,null);
        raise exception 'revoked grant accepted';
    exception when insufficient_privilege then null; end;
    begin
        perform at_private.dispatch_correction(org,claims,issuer,null,null,null,null,null,null,null,null,null,null,null);
        raise exception 'revoked correction accepted';
    exception when insufficient_privilege then null; end;
    begin
        perform at_private.dispatch_rollover(org,claims,issuer,null,null);
        raise exception 'revoked rollover accepted';
    exception when insufficient_privilege then null; end;
    begin
        perform at_private.dispatch_pending(org,claims,issuer,null,null,null,null,null,null,null,null,null,null);
        raise exception 'revoked pending accepted';
    exception when insufficient_privilege then null; end;
    if (select count(*) from public.at_attendance)<>1 or (select count(*) from public.at_audit_logs)<>1 then
        raise exception 'revoked context mutated data'; end if;
end $$;
rollback;
