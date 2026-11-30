-- Draft only; never deploy until pre-link acceptance. Apply after schema_session_dispatch.sql.
begin;
create table public.at_reminder_notes (
    organization_id uuid not null references public.at_organizations(id),
    id uuid not null,
    title text not null check (char_length(btrim(title)) between 1 and 120),
    message text not null check (char_length(btrim(message)) between 1 and 2000),
    author_user_id uuid not null,
    reminder_date date not null check (isfinite(reminder_date)),
    reminder_time time(0) not null default '00:00' check (reminder_time < time '24:00' and extract(second from reminder_time)=0),
    repeat_count integer not null default 1 check (repeat_count between 1 and 100),
    interval_minutes integer not null default 5 check (interval_minutes in (5,15,30,45,60)),
    stopped boolean not null default false,
    deleted boolean not null default false check (not deleted or stopped),
    created_at timestamptz not null default clock_timestamp(),
    primary key (organization_id,id),
    foreign key (organization_id,author_user_id) references public.at_memberships(organization_id,user_id)
);
create index at_notes_org_time on public.at_reminder_notes(organization_id,reminder_date,created_at,id);
-- Preserve immutable content; only monotonic stop/delete transitions are allowed.
create function at_private.guard_reminder_note_state() returns trigger language plpgsql security invoker set search_path='' as $$
begin
    if TG_OP='DELETE' then raise exception 'note deletion requires tombstone' using errcode='42501'; end if;
    if (to_jsonb(new)-'stopped'-'deleted') is distinct from (to_jsonb(old)-'stopped'-'deleted')
        or (old.stopped and not new.stopped) or (old.deleted and not new.deleted) then
        raise exception 'immutable reminder' using errcode='42501'; end if;
    return new;
end; $$;
revoke all on function at_private.guard_reminder_note_state() from public,anon,authenticated,service_role;
create trigger at_notes_immutable before update or delete on public.at_reminder_notes
    for each row execute function at_private.guard_reminder_note_state();
create table public.at_reminder_reads (
    organization_id uuid not null,
    note_id uuid not null,
    user_id uuid not null,
    read_at timestamptz not null default clock_timestamp(),
    shown_count integer not null default 1 check (shown_count between 1 and 100),
    next_at timestamptz not null default clock_timestamp(),
    primary key (organization_id,note_id,user_id),
    foreign key (organization_id,note_id) references public.at_reminder_notes(organization_id,id),
    foreign key (organization_id,user_id) references public.at_memberships(organization_id,user_id)
);
alter table public.at_reminder_notes enable row level security;
alter table public.at_reminder_reads enable row level security;
revoke all on table public.at_reminder_notes, public.at_reminder_reads from public,anon,authenticated,service_role;
grant select on table public.at_reminder_notes, public.at_reminder_reads to authenticated;
create policy at_notes_read on public.at_reminder_notes for select to authenticated
    using (at_access.active_membership(organization_id) and not deleted and (
        (not stopped and reminder_date + reminder_time <= (pg_catalog.statement_timestamp() at time zone 'Asia/Aden'))
        or exists (select 1 from public.at_memberships m
            where m.organization_id=at_reminder_notes.organization_id and m.user_id=(select auth.uid())
              and m.active and m.role in ('admin','super_admin'))));
create policy at_note_read_receipts on public.at_reminder_reads for select to authenticated
    using (user_id=(select auth.uid()) and at_access.active_membership(organization_id));
-- Trusted dispatch only. Client cannot choose actor or grant itself an admin role.
create function at_private.dispatch_reminder_note(p_org uuid,p_claims jsonb,p_issuer text,p_id uuid,p_title text,p_message text,p_reminder_date date,p_reminder_time time default time '00:00',p_repeat_count integer default 1,p_interval_minutes integer default 5)
returns uuid language plpgsql volatile security invoker set search_path = '' as $$
declare actor uuid; actor_role text; existing public.at_reminder_notes;
begin
    actor := at_private.require_verified_context(p_org,p_claims,p_issuer);
    select role into actor_role from public.at_memberships where organization_id=p_org and user_id=actor;
    if actor_role is null or actor_role not in ('admin','super_admin') then raise exception 'note not authorized' using errcode='42501'; end if;
    if p_id is null or p_title is null or p_message is null or p_reminder_date is null or not pg_catalog.isfinite(p_reminder_date) or char_length(btrim(p_title)) not between 1 and 120
       or char_length(btrim(p_message)) not between 1 and 2000 or p_reminder_time is null or p_reminder_time >= time '24:00' or extract(second from p_reminder_time)<>0 or p_repeat_count is null or p_repeat_count not between 1 and 100 or p_interval_minutes is null or p_interval_minutes not in (5,15,30,45,60) then raise exception 'invalid note' using errcode='22023'; end if;
    -- Acquire the audit write lock before modifying notes; fail fast under attendance contention.
    lock table public.at_audit_logs in row exclusive mode nowait;
    lock table public.at_reminder_notes in share row exclusive mode nowait;
    select * into existing from public.at_reminder_notes where organization_id=p_org and id=p_id;
    if found then
        if existing.author_user_id is distinct from actor or existing.title is distinct from btrim(p_title)
            or existing.message is distinct from btrim(p_message) or existing.reminder_date is distinct from p_reminder_date or existing.reminder_time is distinct from p_reminder_time or existing.repeat_count is distinct from p_repeat_count or existing.interval_minutes is distinct from p_interval_minutes then raise exception 'note replay mismatch' using errcode='42501'; end if;
    else
        if p_reminder_date < (pg_catalog.statement_timestamp() at time zone 'Asia/Aden')::date then
            raise exception 'invalid reminder date' using errcode='22023'; end if;
        insert into public.at_reminder_notes(organization_id,id,title,message,author_user_id,reminder_date,reminder_time,repeat_count,interval_minutes) values(p_org,p_id,btrim(p_title),btrim(p_message),actor,p_reminder_date,p_reminder_time,p_repeat_count,p_interval_minutes);
        insert into public.at_audit_logs(organization_id,actor_user_id,action_name) values(p_org,actor,'reminder_note_created');
    end if;
    perform at_private.require_verified_context(p_org,p_claims,p_issuer);
    return p_id;
end;
$$;
revoke all on function at_private.dispatch_reminder_note(uuid,jsonb,text,uuid,text,text,date,time,integer,integer) from public,anon,authenticated,service_role;
create function at_private.dispatch_reminder_state(p_org uuid,p_claims jsonb,p_issuer text,p_id uuid,p_delete boolean)
returns void language plpgsql volatile security invoker set search_path='' as $$
declare actor uuid; actor_role text; changed integer;
begin
    actor := at_private.require_verified_context(p_org,p_claims,p_issuer);
    select role into actor_role from public.at_memberships where organization_id=p_org and user_id=actor;
    if actor_role is null or actor_role not in ('admin','super_admin') or p_delete is null then
        raise exception 'note state not authorized' using errcode='42501'; end if;
    -- Acquire the audit write lock before modifying notes; fail fast under attendance contention.
    lock table public.at_audit_logs in row exclusive mode nowait;
    lock table public.at_reminder_notes in share row exclusive mode nowait;
    update public.at_reminder_notes set stopped=true,deleted=(deleted or p_delete)
      where organization_id=p_org and id=p_id and not deleted and (not stopped or p_delete);
    get diagnostics changed = row_count;
    if changed>0 then
        insert into public.at_audit_logs(organization_id,actor_user_id,action_name)
        values(p_org,actor,case when p_delete then 'reminder_note_deleted' else 'reminder_note_stopped' end);
    end if;
    perform at_private.require_verified_context(p_org,p_claims,p_issuer);
end; $$;
revoke all on function at_private.dispatch_reminder_state(uuid,jsonb,text,uuid,boolean) from public,anon,authenticated,service_role;

-- Expected count makes repeated acknowledgement idempotent and isolates users.
create function at_private.dispatch_reminder_read(p_org uuid,p_claims jsonb,p_issuer text,p_id uuid,p_expected integer default 0)
returns void language plpgsql volatile security invoker set search_path = '' as $$
declare actor uuid; note public.at_reminder_notes; receipt public.at_reminder_reads; n timestamptz; actual integer;
begin
    actor := at_private.require_verified_context(p_org,p_claims,p_issuer);
    lock table public.at_reminder_notes in share row exclusive mode nowait;
    lock table public.at_reminder_reads in share row exclusive mode nowait;
    n := pg_catalog.clock_timestamp();
    select * into note from public.at_reminder_notes where organization_id=p_org and id=p_id;
    if not found or note.deleted or note.stopped or note.reminder_date + note.reminder_time > (n at time zone 'Asia/Aden') then
        raise exception 'note not available' using errcode='42501'; end if;
    select * into receipt from public.at_reminder_reads where organization_id=p_org and note_id=p_id and user_id=actor;
    actual := coalesce(receipt.shown_count,0);
    if p_expected is null or p_expected<0 or p_expected>actual then raise exception 'invalid reminder count' using errcode='22023'; end if;
    if p_expected=actual then
        if actual>=note.repeat_count or (receipt.next_at is not null and receipt.next_at>n) then
            raise exception 'reminder not due' using errcode='42501'; end if;
        insert into public.at_reminder_reads(organization_id,note_id,user_id,read_at,shown_count,next_at)
        values(p_org,p_id,actor,n,actual+1,n+pg_catalog.make_interval(mins => note.interval_minutes))
        on conflict (organization_id,note_id,user_id) do update set shown_count=excluded.shown_count, read_at=excluded.read_at,next_at=excluded.next_at;
    end if;
    perform at_private.require_verified_context(p_org,p_claims,p_issuer);
end;
$$;
revoke all on function at_private.dispatch_reminder_read(uuid,jsonb,text,uuid,integer) from public,anon,authenticated,service_role;
commit;
