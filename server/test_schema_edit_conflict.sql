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
    admin_claims jsonb; supervisor_claims jsonb; admin_sid uuid := 'ff000000-0000-4000-8000-000000000012';
    fence_ticket uuid; fence_response jsonb; cancel_ticket uuid; duplicate_ticket uuid; cancel_op text;
    admin_ticket uuid; supervisor_ticket uuid; root_ticket uuid; other_ticket uuid; ambiguous_ticket uuid; expired_ticket uuid; response jsonb; a text; b text;
    fixture_audit uuid; cleanup_foreign uuid; receipt_count bigint; role_count bigint; legacy_claims jsonb; legacy_op text; role_name text;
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
        values(org,actor,'super_admin',null,true),(org,disabled_actor,'admin',null,true),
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
    insert into auth.sessions(id,user_id) values(admin_sid,disabled_actor);
    admin_claims:=claims||jsonb_build_object('sub',disabled_actor,'session_id',admin_sid);
    supervisor_claims:=claims||jsonb_build_object('sub',supervisor,'session_id',other_sid);
    foreach a in array array['super_admin','admin','supervisor'] loop
      foreach b in array array['super_admin','admin','supervisor'] loop
        if at_private.conflict_override_allowed(a,b) is distinct from (a='super_admin' or (a='admin' and b='supervisor')) then raise exception 'incorrect role matrix'; end if;
      end loop;
    end loop;
    -- All three verified roles must be denied at the retired entry point, even
    -- when the exact operation fingerprint and current revision are valid.
    legacy_op:=at_private.framed_digest(array['attendance-sync-v1',org::text,other_employee::text,to_char(day,'YYYY-MM-DD'),'0',present_digest]);
    foreach legacy_claims in array array[claims,admin_claims,supervisor_claims] loop
        begin
            perform at_private.dispatch_attendance(org,legacy_claims,issuer,other_employee,day,present,0,legacy_op);
            raise exception 'legacy dispatch accepted';
        exception when insufficient_privilege then
            if sqlerrm <> 'ordinary attendance requires an edit ticket' then raise; end if;
        end;
    end loop;
    if exists(select 1 from public.at_attendance) or exists(select 1 from public.at_audit_logs)
       or exists(select 1 from at_private.attendance_receipts) or exists(select 1 from at_private.attendance_edit_roles) then
        raise exception 'retired dispatch mutated data'; end if;
    foreach role_name in array array['anon','authenticated','service_role'] loop
        if has_function_privilege(role_name,'at_private.dispatch_attendance(uuid,jsonb,text,uuid,date,uuid,bigint,text)','EXECUTE')
           or has_function_privilege(role_name,'at_private.apply_attendance_sync(uuid,uuid,uuid,date,uuid,bigint,text)','EXECUTE')
           or has_function_privilege(role_name,'at_private.begin_attendance_edit(uuid,jsonb,text,uuid,date)','EXECUTE')
           or has_function_privilege(role_name,'at_private.submit_attendance_edit(uuid,jsonb,text,uuid,uuid,bigint)','EXECUTE')
           or has_function_privilege(role_name,'at_private.lookup_attendance_receipt(uuid,jsonb,text,uuid,date,bigint,text,text)','EXECUTE') then
            raise exception 'client attendance function executable'; end if;
    end loop;
    -- Cancel a request for a row that is still absent, then reject its delayed delivery.
    fence_ticket:=(at_private.begin_attendance_edit(org,claims,issuer,employee,day)->>'ticket_id')::uuid;
    fence_response:=at_private.fence_attendance_operation(org,claims,issuer,employee,day,0,absent_digest,stale_operation);
    if fence_response->>'result' is distinct from 'fenced' or fence_response->>'actor_user_id' is distinct from actor::text
        or fence_response->>'operation_id' is distinct from stale_operation
        or fence_response->>'expected_revision' is distinct from '0' then raise exception 'fence identity mismatch'; end if;
    if at_private.fence_attendance_operation(org,claims,issuer,employee,day,0,absent_digest,stale_operation) is distinct from fence_response
        then raise exception 'fence replay mismatch'; end if;
    begin
        perform at_private.submit_attendance_edit(org,claims,issuer,fence_ticket,absent);
        raise exception 'delayed fenced ticket accepted';
    exception when check_violation then if sqlerrm <> 'attendance operation fenced' then raise; end if; end;
    begin
        perform at_private.apply_attendance_sync(org,actor,employee,day,absent,0,stale_operation);
        raise exception 'fenced writer accepted';
    exception when check_violation then if sqlerrm <> 'attendance operation fenced' then raise; end if; end;
    begin
        delete from at_private.attendance_operation_fences where organization_id=org;
        raise exception 'fence deletion accepted';
    exception when check_violation then if sqlerrm <> 'immutable history' then raise; end if; end;
    begin
        perform at_private.fence_attendance_operation(org,supervisor_claims,issuer,employee,day,0,absent_digest,stale_operation);
        raise exception 'unscoped fence accepted';
    exception when insufficient_privilege then if sqlerrm <> 'receipt scope not authorized' then raise; end if; end;
    begin
        perform at_private.fence_attendance_operation(org,claims,issuer,employee,day,0,present_digest,stale_operation);
        raise exception 'forged fence accepted';
    exception when invalid_parameter_value then if sqlerrm <> 'invalid receipt lookup' then raise; end if; end;
    -- Another actor may still commit the same fingerprint. Roll back that fixture.
    begin
        perform at_private.apply_attendance_sync(org,disabled_actor,employee,day,absent,0,stale_operation);
        if at_private.fence_attendance_operation(org,claims,issuer,employee,day,0,absent_digest,stale_operation) is distinct from fence_response
            then raise exception 'foreign receipt leaked through fence'; end if;
        raise exception 'rollback actor isolation probe' using errcode='P7777';
    exception when sqlstate 'P7777' then null; end;
    if exists(select 1 from public.at_attendance) or exists(select 1 from public.at_audit_logs)
        or exists(select 1 from at_private.attendance_receipts) then raise exception 'fence mutated attendance'; end if;
    foreach role_name in array array['anon','authenticated','service_role','supabase_auth_admin'] loop
        if has_function_privilege(role_name,'at_private.fence_attendance_operation(uuid,jsonb,text,uuid,date,bigint,text,text)','EXECUTE')
            or has_table_privilege(role_name,'at_private.attendance_operation_fences','SELECT,INSERT,UPDATE,DELETE,TRUNCATE') then
            raise exception 'fence exposed to client'; end if;
    end loop;
    admin_ticket:=(at_private.begin_attendance_edit(org,admin_claims,issuer,other_employee,day)->>'ticket_id')::uuid;
    root_ticket:=(at_private.begin_attendance_edit(org,claims,issuer,other_employee,day)->>'ticket_id')::uuid;
    cancel_ticket:=(at_private.begin_attendance_edit(org,claims,issuer,other_employee,day)->>'ticket_id')::uuid;
    duplicate_ticket:=(at_private.begin_attendance_edit(org,admin_claims,issuer,other_employee,day)->>'ticket_id')::uuid;
    supervisor_ticket:=(at_private.begin_attendance_edit(org,supervisor_claims,issuer,other_employee,day)->>'ticket_id')::uuid;
    response:=at_private.submit_attendance_edit(org,supervisor_claims,issuer,supervisor_ticket,present);
    if response->>'result' is distinct from 'committed' or (response->>'revision')::bigint is distinct from 1::bigint then raise exception 'initial write failed'; end if;
    response:=at_private.submit_attendance_edit(org,admin_claims,issuer,admin_ticket,absent,1);
    if response->>'result' is distinct from 'conflict' or response->>'previous_role' is distinct from 'supervisor' or (response->>'can_override')::boolean is distinct from true then raise exception 'admin conflict not returned'; end if;
    response:=at_private.submit_attendance_edit(org,admin_claims,issuer,duplicate_ticket,absent,1);
    if response->>'result' is distinct from 'conflict' then raise exception 'parallel review missing'; end if;
    response:=at_private.submit_attendance_edit(org,admin_claims,issuer,admin_ticket,absent,1);
    if response->>'result' is distinct from 'committed' or (response->>'revision')::bigint is distinct from 2::bigint then raise exception 'admin override failed'; end if;
    response:=at_private.submit_attendance_edit(org,admin_claims,issuer,admin_ticket,absent,1);
    if (response->>'revision')::bigint is distinct from 2::bigint or (select count(*) from public.at_audit_logs)<>2 then raise exception 'duplicate commit'; end if;
    begin
        update public.at_attendance set status_id=present where organization_id=org and employee_id=other_employee and official_date=day;
        perform at_private.submit_attendance_edit(org,admin_claims,issuer,admin_ticket,absent,1);
        raise exception 'inconsistent edit replay accepted';
    exception when check_violation then
        if sqlerrm <> 'edit receipt inconsistent' then raise; end if;
    end;
    -- Exact read lookup: the operation belongs to the admin, not the root or supervisor.
    next_operation:=at_private.framed_digest(array['attendance-sync-v1',org::text,other_employee::text,to_char(day,'YYYY-MM-DD'),'1',absent_digest]);
    response:=at_private.lookup_attendance_receipt(org,admin_claims,issuer,other_employee,day,1,absent_digest,next_operation);
    if response->>'revision' is distinct from '2' or response->>'actor_user_id' is distinct from disabled_actor::text
        or response->>'expected_revision' is distinct from '1' or response->>'operation_id' is distinct from next_operation then
        raise exception 'lookup receipt mismatch'; end if;
    fence_response:=at_private.fence_attendance_operation(org,admin_claims,issuer,other_employee,day,1,absent_digest,next_operation);
    if fence_response->>'result' is distinct from 'committed' or fence_response->'receipt' is distinct from response
        or exists(select 1 from at_private.attendance_operation_fences f where f.organization_id=org and f.actor_user_id=disabled_actor and f.operation_id=next_operation)
        then raise exception 'committed request fenced'; end if;
    fence_response:=at_private.fence_confirmed_override(org,admin_claims,issuer,admin_ticket,admin_sid,other_employee,day,absent,1,next_operation);
    if fence_response->>'result' is distinct from 'committed' or fence_response->>'ticket_id' is distinct from admin_ticket::text
        or fence_response->>'original_session_id' is distinct from admin_sid::text then raise exception 'override committed proof mismatch'; end if;
    begin
        perform at_private.fence_confirmed_override(org,admin_claims,issuer,duplicate_ticket,admin_sid,other_employee,day,absent,1,next_operation);
        raise exception 'unrelated receipt accepted as override';
    exception when check_violation then
        if sqlerrm <> 'override recovery evidence mismatch' then raise; end if;
    end;
    response:=at_private.submit_attendance_edit(org,claims,issuer,cancel_ticket,absent,2);
    if response->>'result' is distinct from 'conflict' or response->>'can_override' is distinct from 'true' then raise exception 'cancel review missing'; end if;
    cancel_op:=at_private.framed_digest(array['attendance-sync-v1',org::text,other_employee::text,to_char(day,'YYYY-MM-DD'),'2',absent_digest]);
    begin
        perform at_private.fence_confirmed_override(org,claims,issuer,cancel_ticket,admin_sid,other_employee,day,absent,2,cancel_op);
        raise exception 'foreign original session accepted';
    exception when insufficient_privilege then
        if sqlerrm <> 'override recovery ticket unavailable' then raise; end if;
    end;
    begin
        perform at_private.fence_confirmed_override(org,claims,issuer,cancel_ticket,sid,other_employee,day,present,2,cancel_op);
        raise exception 'wrong override review accepted';
    exception when insufficient_privilege then
        if sqlerrm <> 'override recovery review mismatch' then raise; end if;
    end;
    begin
        perform at_private.fence_confirmed_override(org,claims,issuer,cancel_ticket,sid,other_employee,day,absent,2,repeat('b',64));
        raise exception 'wrong override fingerprint accepted';
    exception when invalid_parameter_value then
        if sqlerrm <> 'invalid override fingerprint' then raise; end if;
    end;
    fence_response:=at_private.fence_confirmed_override(org,claims,issuer,cancel_ticket,sid,other_employee,day,absent,2,cancel_op);
    if fence_response->>'result' is distinct from 'fenced' or fence_response->>'ticket_id' is distinct from cancel_ticket::text
        or fence_response is distinct from at_private.fence_confirmed_override(org,claims,issuer,cancel_ticket,sid,other_employee,day,absent,2,cancel_op)
        then raise exception 'override cancellation replay mismatch'; end if;
    begin
        perform at_private.submit_attendance_edit(org,claims,issuer,cancel_ticket,absent,2);
        raise exception 'delayed confirmed override accepted';
    exception when check_violation then
        if sqlerrm <> 'attendance operation fenced' then raise; end if;
    end;
    if (select count(*) from public.at_audit_logs)<>2 or (select revision from public.at_attendance where organization_id=org and employee_id=other_employee and official_date=day)<>2
        then raise exception 'override cancellation mutated attendance'; end if;
    foreach role_name in array array['anon','authenticated','service_role','supabase_auth_admin'] loop
        if has_function_privilege(role_name,'at_private.fence_confirmed_override(uuid,jsonb,text,uuid,uuid,uuid,date,uuid,bigint,text)','EXECUTE') then
            raise exception 'override cancellation exposed'; end if;
    end loop;
    if at_private.lookup_attendance_receipt(org,claims,issuer,other_employee,day,1,absent_digest,next_operation) is not null then
        raise exception 'foreign actor lookup leaked'; end if;
    if at_private.lookup_attendance_receipt(org,claims,issuer,employee,day,0,present_digest,operation) is not null then
        raise exception 'missing receipt lookup leaked'; end if;
    begin
        perform at_private.lookup_attendance_receipt(org,admin_claims,issuer,other_employee,day,1,present_digest,next_operation);
        raise exception 'bad lookup fingerprint accepted';
    exception when invalid_parameter_value then
        if sqlerrm <> 'invalid receipt lookup' then raise; end if;
    end;
    begin
        perform at_private.lookup_attendance_receipt(org,supervisor_claims,issuer,employee,day,0,present_digest,operation);
        raise exception 'unscoped lookup accepted';
    exception when insufficient_privilege then
        if sqlerrm <> 'receipt scope not authorized' then raise; end if;
    end;
    begin
        alter table public.at_audit_logs disable trigger at_audit_immutable;
        update public.at_audit_logs l set action_name='wrong' where l.organization_id=org and l.id=(
            select r.audit_id from at_private.attendance_receipts r where r.organization_id=org and r.operation_id=next_operation);
        perform at_private.lookup_attendance_receipt(org,admin_claims,issuer,other_employee,day,1,absent_digest,next_operation);
        raise exception 'wrong lookup audit accepted';
    exception when check_violation then
        if sqlerrm <> 'receipt lookup inconsistent' then raise; end if;
    end;
    if (select count(*) from public.at_audit_logs)<>2 then raise exception 'lookup mutated audit'; end if;
    -- The receipt must retain matching audit semantics even after ticket commit.
    begin
        alter table public.at_audit_logs disable trigger at_audit_immutable;
        update public.at_audit_logs l set action_name='wrong' where l.organization_id=org and l.id=(
            select r.audit_id from at_private.attendance_receipts r
            join at_private.attendance_edit_tickets t on t.organization_id=r.organization_id and t.committed_operation=r.operation_id
            where t.id=admin_ticket);
        perform at_private.submit_attendance_edit(org,admin_claims,issuer,admin_ticket,absent,1);
        raise exception 'wrong edit receipt audit accepted';
    exception when check_violation then
        if sqlerrm <> 'edit receipt audit inconsistent' then raise; end if;
    end;
    response:=at_private.submit_attendance_edit(org,claims,issuer,root_ticket,present);
    if response->>'previous_role' is distinct from 'admin' or (response->>'can_override')::boolean is distinct from true then raise exception 'root cannot review admin'; end if;
    supervisor_ticket:=(at_private.begin_attendance_edit(org,supervisor_claims,issuer,other_employee,day)->>'ticket_id')::uuid;
    other_ticket:=(at_private.begin_attendance_edit(org,claims,issuer,other_employee,day)->>'ticket_id')::uuid;
    response:=at_private.submit_attendance_edit(org,claims,issuer,other_ticket,present);
    if (response->>'revision')::bigint is distinct from 3::bigint then raise exception 'fresh root edit failed'; end if;
    response:=at_private.submit_attendance_edit(org,admin_claims,issuer,admin_ticket,absent,1);
    if (response->>'revision')::bigint is distinct from 2::bigint or
        (select revision from public.at_attendance where organization_id=org and employee_id=other_employee and official_date=day)<>3
        or (select count(*) from public.at_audit_logs)<>3 then raise exception 'edit replay rewrote later revision'; end if;
    response:=at_private.lookup_attendance_receipt(org,admin_claims,issuer,other_employee,day,1,absent_digest,next_operation);
    if response->>'revision' is distinct from '2' then raise exception 'later revision lookup failed'; end if;
    response:=at_private.submit_attendance_edit(org,claims,issuer,root_ticket,absent,2);
    if response->>'result' is distinct from 'conflict' or (response->>'revision')::bigint is distinct from 3::bigint or response->>'previous_role' is distinct from 'super_admin' then raise exception 'stale confirmation accepted'; end if;
    response:=at_private.submit_attendance_edit(org,supervisor_claims,issuer,supervisor_ticket,absent,3);
    if response->>'result' is distinct from 'conflict' or (response->>'can_override')::boolean is distinct from false then raise exception 'supervisor overwrite accepted'; end if;
    ambiguous_ticket:=(at_private.begin_attendance_edit(org,claims,issuer,other_employee,day)->>'ticket_id')::uuid;
    response:=at_private.submit_attendance_edit(org,claims,issuer,root_ticket,absent,3);
    if response->>'result' is distinct from 'committed' or (response->>'revision')::bigint is distinct from 4::bigint then raise exception 'root confirmed overwrite failed'; end if;
    begin
        perform at_private.submit_attendance_edit(org,supervisor_claims,issuer,root_ticket,absent,3);
        raise exception 'foreign ticket accepted';
    exception when insufficient_privilege then null; end;
    -- Simulate inconsistent historical provenance: a second receipt for revision 4,
    -- with another status. This owner-only fixture is rolled back, never a client API.
    insert into public.at_audit_logs(organization_id,actor_user_id,action_name,target_employee_id)
        values(org,supervisor,'attendance_sync',other_employee) returning id into fixture_audit;
    insert into at_private.attendance_receipts(organization_id,operation_id,actor_user_id,employee_id,
        official_date,status_id,expected_revision,revision,content_digest,audit_id)
        values(org,repeat('a',64),supervisor,other_employee,day,present,3,4,present_digest,fixture_audit);
    response:=at_private.submit_attendance_edit(org,claims,issuer,ambiguous_ticket,present);
    if response->>'result' is distinct from 'conflict' or response->>'previous_role' is not null
        or (response->>'can_override')::boolean is distinct from false then raise exception 'ambiguous provenance allowed'; end if;
    response:=at_private.submit_attendance_edit(org,claims,issuer,ambiguous_ticket,present,4);
    if response->>'result' is distinct from 'conflict' or (response->>'can_override')::boolean is distinct from false
        or (select revision from public.at_attendance where organization_id=org and employee_id=other_employee and official_date=day)<>4
        then raise exception 'ambiguous confirmation accepted'; end if;
    -- An expired uncommitted ticket cannot create an audit or attendance mutation.
    expired_ticket:=(at_private.begin_attendance_edit(org,claims,issuer,other_employee,day)->>'ticket_id')::uuid;
    update at_private.attendance_edit_tickets set expires_at=clock_timestamp()-interval '1 second' where id=expired_ticket;
    begin
        perform at_private.submit_attendance_edit(org,claims,issuer,expired_ticket,present);
        raise exception 'expired uncommitted ticket accepted';
    exception when insufficient_privilege then null; end;
    -- Force expiry of the already-committed ticket inside a subtransaction.
    -- The expected exception rolls the fixture's expiry change back.
    begin
        update at_private.attendance_edit_tickets set expires_at=clock_timestamp()-interval '1 second' where id=admin_ticket;
        perform at_private.submit_attendance_edit(org,admin_claims,issuer,admin_ticket,absent,1);
        raise exception 'expired committed ticket accepted';
    exception when insufficient_privilege then null; end;
    -- Same organization/status but a different actor's receipt: FK alone allows this.
    begin
        update at_private.attendance_edit_tickets
            set committed_operation=(select committed_operation from at_private.attendance_edit_tickets where id=root_ticket)
            where id=admin_ticket;
        perform at_private.submit_attendance_edit(org,admin_claims,issuer,admin_ticket,absent,1);
        raise exception 'foreign receipt replay accepted';
    exception when insufficient_privilege then null; end;
    -- Direct boundary tests, independent of machine time and without sleeping.
    begin
        perform at_private.require_fresh_edit_ticket(clock_timestamp(),day);
        raise exception 'expiry boundary accepted';
    exception when insufficient_privilege then null; end;
    begin
        perform at_private.require_fresh_edit_ticket(clock_timestamp()+interval '30 minutes',day-1);
        raise exception 'previous official day accepted';
    exception when serialization_failure then null; end;
    if (select revision from public.at_attendance where organization_id=org and employee_id=other_employee and official_date=day)<>4
        then raise exception 'invalid ticket changed attendance'; end if;
    -- Expired ticket cleanup is bounded and tenant-scoped, preserving all receipts and roles.
    insert into public.at_shifts(organization_id,id,name) values(other_org,shift,'other shift');
    insert into public.at_employees(organization_id,id,employee_code,full_name,rank,shift_id,joined_date)
        values(other_org,employee,'001','foreign employee','test',shift,day-30);
    insert into public.at_memberships(organization_id,user_id,role,active) values(other_org,actor,'super_admin',true);
    insert into at_private.attendance_edit_tickets(organization_id,actor_user_id,session_id,employee_id,official_date,base_revision,expires_at)
        values(other_org,actor,sid,employee,day,0,clock_timestamp()-interval '1 hour') returning id into cleanup_foreign;
    select count(*) into receipt_count from at_private.attendance_receipts;
    select count(*) into role_count from at_private.attendance_edit_roles;
    update at_private.attendance_edit_tickets set expires_at=clock_timestamp()-interval '2 hours' where id=admin_ticket;
    begin
        perform at_private.prune_expired_edit_tickets(org,0);
        raise exception 'invalid cleanup limit accepted';
    exception when invalid_parameter_value then null; end;
    begin
        perform at_private.prune_expired_edit_tickets(null,1);
        raise exception 'missing cleanup scope accepted';
    exception when invalid_parameter_value then null; end;
    if at_private.prune_expired_edit_tickets(org,1)<>1 then raise exception 'bounded cleanup failed'; end if;
    if exists(select 1 from at_private.attendance_edit_tickets where id=admin_ticket)
        or not exists(select 1 from at_private.attendance_edit_tickets where id=expired_ticket) then
        raise exception 'oldest cleanup order failed'; end if;
    if at_private.prune_expired_edit_tickets(org,1000)<>1 then raise exception 'remaining cleanup failed'; end if;
    if at_private.prune_expired_edit_tickets(org,1000)<>0 then raise exception 'cleanup retry failed'; end if;
    if not exists(select 1 from at_private.attendance_edit_tickets where id=cleanup_foreign)
        or not exists(select 1 from at_private.attendance_edit_tickets where id=root_ticket) then
        raise exception 'cleanup removed foreign or active ticket'; end if;
    if (select count(*) from at_private.attendance_receipts)<>receipt_count
        or (select count(*) from at_private.attendance_edit_roles)<>role_count
        or (select count(*) from public.at_audit_logs)<>5 then raise exception 'cleanup changed permanent history'; end if;
    begin
        perform at_private.submit_attendance_edit(org,admin_claims,issuer,admin_ticket,absent,1);
        raise exception 'pruned ticket accepted';
    exception when insufficient_privilege then null; end;
    response:=at_private.lookup_attendance_receipt(org,admin_claims,issuer,other_employee,day,1,absent_digest,next_operation);
    if response->>'revision' is distinct from '2' then raise exception 'pruned ticket lookup failed'; end if;
    -- The old route must still reject an otherwise valid fresh write after commits.
    legacy_op:=at_private.framed_digest(array['attendance-sync-v1',org::text,other_employee::text,to_char(day,'YYYY-MM-DD'),'4',present_digest]);
    begin
        perform at_private.dispatch_attendance(org,claims,issuer,other_employee,day,present,4,legacy_op);
        raise exception 'legacy overwrite accepted';
    exception when insufficient_privilege then
        if sqlerrm <> 'ordinary attendance requires an edit ticket' then raise; end if;
    end;
    if (select revision from public.at_attendance where organization_id=org and employee_id=other_employee and official_date=day)<>4
        or (select count(*) from at_private.attendance_receipts)<>receipt_count
        or (select count(*) from at_private.attendance_edit_roles)<>role_count then
        raise exception 'legacy overwrite mutated history'; end if;
    delete from auth.sessions where id=sid;
    begin
        perform at_private.lookup_attendance_receipt(org,claims,issuer,employee,day,0,present_digest,operation);
        raise exception 'revoked lookup accepted';
    exception when insufficient_privilege then null; end;

    begin
        perform at_private.submit_attendance_edit(org,claims,issuer,root_ticket,absent,3);
        raise exception 'revoked session accepted';
    exception when insufficient_privilege then null; end;
    if (select count(*) from public.at_audit_logs)<>5 then raise exception 'rejected writes changed audit'; end if;
end $$;
rollback;
