-- Only the disposable cluster. The runner holds an audit lock in a second session.
-- Each invocation seeds its own rows and rolls them all back.
begin;
set local statement_timeout = '5s';
set local lock_timeout = 0;
set local altamam.audit_probe_blocked = :'blocked';
insert into auth.users(id) values ('aa000000-0000-4000-8000-000000000001');
insert into public.at_organizations(id,name) values ('bb000000-0000-4000-8000-000000000001','contention probe');
insert into public.at_memberships(organization_id,user_id,role,active) values ('bb000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001','super_admin',true);
insert into auth.sessions(id,user_id) values ('ff000000-0000-4000-8000-000000000001','aa000000-0000-4000-8000-000000000001');
do $$ declare
    org uuid:='bb000000-0000-4000-8000-000000000001';
    actor uuid:='aa000000-0000-4000-8000-000000000001';
    existing uuid:='ee000000-0000-4000-8000-000000000001';
    new_note uuid:='ee000000-0000-4000-8000-000000000002';
    today date:=(clock_timestamp() at time zone 'Asia/Aden')::date;
    issuer text:='https://test.invalid/auth/v1';
    n bigint:=floor(extract(epoch from clock_timestamp()));
    claims jsonb;
    blocked boolean:=current_setting('altamam.audit_probe_blocked')::boolean;
begin
    claims:=jsonb_build_object('iss',issuer,'sub',actor,'session_id','ff000000-0000-4000-8000-000000000001','aud','authenticated','role','authenticated','is_anonymous',false,'iat',n-10,'exp',n+600);
    insert into public.at_reminder_notes(organization_id,id,title,message,author_user_id,reminder_date,reminder_time)
        values(org,existing,'probe','probe',actor,today-1,time '00:00');
    begin
        perform at_private.dispatch_reminder_note(org,claims,issuer,new_note,'new','message',today);
        if blocked then raise exception 'audit lock did not reject note creation'; end if;
    exception when lock_not_available then
        if not blocked or SQLERRM not like '%at_audit_logs%' then raise; end if;
    end;
    -- Acknowledgement does not write audit and should remain available even under the blocker.
    perform at_private.dispatch_reminder_read(org,claims,issuer,existing,0);
    begin
        perform at_private.dispatch_reminder_state(org,claims,issuer,existing,true);
        if blocked then raise exception 'audit lock did not reject note state'; end if;
    exception when lock_not_available then
        if not blocked or SQLERRM not like '%at_audit_logs%' then raise; end if;
    end;
    if blocked then
        if exists(select 1 from public.at_reminder_notes where id=new_note)
           or exists(select 1 from public.at_reminder_notes where id=existing and (stopped or deleted))
           or exists(select 1 from public.at_audit_logs) then
            raise exception 'contention left partial changes'; end if;
    else
        if not exists(select 1 from public.at_reminder_notes where id=new_note)
           or not exists(select 1 from public.at_reminder_notes where id=existing and stopped and deleted)
           or (select count(*) from public.at_audit_logs)<>2 then
            raise exception 'unblocked reminder mutations failed'; end if;
    end if;
    if (select count(*) from public.at_reminder_reads where note_id=existing and user_id=actor and shown_count=1)<>1 then
        raise exception 'independent acknowledgement failed'; end if;
end $$;
rollback;
