-- Owner-only dispatch boundary, after schema_access_gate.sql.
-- The caller MUST verify the exact JWT cryptographically with the configured Auth issuer
-- (or validate it through that issuer's Auth service) before constructing these claims.
-- This SQL does NOT verify JWT signatures. Never expose these functions or accept claims
-- or issuer from a client body. No deployment, external endpoint or credentials included.
begin;
create function at_private.require_verified_context(p_org uuid, p_claims jsonb, p_issuer text)
returns uuid language plpgsql volatile security invoker set search_path = '' as $$
declare
    actor uuid;
    session_id uuid;
    expires numeric;
    issued numeric;
    now_epoch numeric;
begin
    if p_org is null or p_claims is null or pg_catalog.jsonb_typeof(p_claims) is distinct from 'object'
        or pg_catalog.octet_length(p_claims::text)>32768
        or p_issuer is null or p_issuer !~ '^https://[A-Za-z0-9.-]+/auth/v1$'
        or pg_catalog.jsonb_typeof(p_claims->'iss') is distinct from 'string'
        or p_claims->>'iss' is distinct from p_issuer
        or pg_catalog.jsonb_typeof(p_claims->'role') is distinct from 'string'
        or p_claims->>'role' is distinct from 'authenticated'
        or ((p_claims->'aud') is distinct from '"authenticated"'::jsonb
            and (p_claims->'aud') is distinct from '["authenticated"]'::jsonb)
        or (p_claims->'is_anonymous') is distinct from 'false'::jsonb
        or pg_catalog.jsonb_typeof(p_claims->'sub') is distinct from 'string'
        or pg_catalog.jsonb_typeof(p_claims->'session_id') is distinct from 'string'
        or coalesce(p_claims->>'sub','') !~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
        or coalesce(p_claims->>'session_id','') !~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
        or pg_catalog.jsonb_typeof(p_claims->'exp') is distinct from 'number'
        or pg_catalog.jsonb_typeof(p_claims->'iat') is distinct from 'number'
        or coalesce(p_claims->>'exp','') !~ '^[0-9]{1,12}$'
        or coalesce(p_claims->>'iat','') !~ '^[0-9]{1,12}$'
        or (p_claims ? 'nbf' and (pg_catalog.jsonb_typeof(p_claims->'nbf') is distinct from 'number'
            or coalesce(p_claims->>'nbf','') !~ '^[0-9]{1,12}$')) then
        raise exception 'invalid verified context' using errcode='42501';
    end if;
    actor := (p_claims->>'sub')::uuid;
    session_id := (p_claims->>'session_id')::uuid;
    expires := (p_claims->>'exp')::numeric;
    issued := (p_claims->>'iat')::numeric;
    now_epoch := extract(epoch from pg_catalog.clock_timestamp());
    if actor='00000000-0000-0000-0000-000000000000'::uuid
        or session_id='00000000-0000-0000-0000-000000000000'::uuid
        or issued>now_epoch or expires<=now_epoch or expires<=issued
        or (p_claims ? 'nbf' and (p_claims->>'nbf')::numeric>now_epoch) then
        raise exception 'invalid verified context' using errcode='42501';
    end if;
    -- Locks in require_active_role survive until the caller transaction completes.
    -- Each underlying transaction independently enforces its operation-level role and scope.
    perform at_private.require_active_role(p_org,actor,session_id);
    return actor;
end;
$$;
revoke all on function at_private.require_verified_context(uuid,jsonb,text) from public,anon,authenticated,service_role;
create function at_private.dispatch_attendance(p_org uuid,p_claims jsonb,p_issuer text,
    p_employee uuid,p_date date,p_status uuid,p_expected bigint,p_operation text) returns at_private.attendance_receipts
language plpgsql volatile security invoker set search_path = '' as $$
declare actor uuid; result at_private.attendance_receipts;
begin
    actor := at_private.require_verified_context(p_org,p_claims,p_issuer);
    -- Ordinary dispatch only for today; historical changes require the correction path.
    if p_date is distinct from (pg_catalog.clock_timestamp() at time zone 'Asia/Aden')::date then
        raise exception 'historical attendance requires correction' using errcode='23514';
    end if;
    result := at_private.apply_attendance_sync(p_org,actor,p_employee,p_date,p_status,p_expected,p_operation);
    -- If expiry or membership is no longer valid, abort the entire transaction, including receipts.
    perform at_private.require_verified_context(p_org,p_claims,p_issuer);
    return result;
end;
$$;
revoke all on function at_private.dispatch_attendance(uuid,jsonb,text,uuid,date,uuid,bigint,text) from public,anon,authenticated,service_role;
create function at_private.dispatch_grant(p_org uuid,p_claims jsonb,p_issuer text,
    p_grant uuid,p_type text,p_shift uuid,p_members uuid[],p_start date,p_end date,p_reason text) returns uuid
language plpgsql volatile security invoker set search_path = '' as $$
declare actor uuid; result uuid;
begin
    actor := at_private.require_verified_context(p_org,p_claims,p_issuer);
    result := at_private.apply_grant_sync(p_org,actor,p_grant,p_type,p_shift,p_members,p_start,p_end,p_reason);
    -- If expiry or membership is no longer valid, abort the entire transaction, including receipts.
    perform at_private.require_verified_context(p_org,p_claims,p_issuer);
    return result;
end;
$$;
revoke all on function at_private.dispatch_grant(uuid,jsonb,text,uuid,text,uuid,uuid[],date,date,text) from public,anon,authenticated,service_role;
create function at_private.dispatch_correction(p_org uuid,p_claims jsonb,p_issuer text,
    p_operation uuid,p_employee uuid,p_date date,p_reviewed_today date,p_old uuid,p_new uuid,p_expected bigint,p_exceptional boolean,p_reason text,p_anchor uuid,p_anchor_revision bigint) returns at_private.correction_receipts
language plpgsql volatile security invoker set search_path = '' as $$
declare actor uuid; result at_private.correction_receipts;
begin
    actor := at_private.require_verified_context(p_org,p_claims,p_issuer);
    result := at_private.apply_correction_sync(p_org,actor,p_operation,p_employee,p_date,p_reviewed_today,p_old,p_new,p_expected,p_exceptional,p_reason,p_anchor,p_anchor_revision);
    -- If expiry or membership is no longer valid, abort the entire transaction, including receipts.
    perform at_private.require_verified_context(p_org,p_claims,p_issuer);
    return result;
end;
$$;
revoke all on function at_private.dispatch_correction(uuid,jsonb,text,uuid,uuid,date,date,uuid,uuid,bigint,boolean,text,uuid,bigint) from public,anon,authenticated,service_role;
create function at_private.dispatch_rollover(p_org uuid,p_claims jsonb,p_issuer text,
    p_employee uuid,p_date date) returns boolean
language plpgsql volatile security invoker set search_path = '' as $$
declare actor uuid; result boolean;
begin
    actor := at_private.require_verified_context(p_org,p_claims,p_issuer);
    result := at_private.apply_rollover_sync(p_org,actor,p_employee,p_date);
    -- If expiry or membership is no longer valid, abort the entire transaction, including receipts.
    perform at_private.require_verified_context(p_org,p_claims,p_issuer);
    return result;
end;
$$;
revoke all on function at_private.dispatch_rollover(uuid,jsonb,text,uuid,date) from public,anon,authenticated,service_role;
create function at_private.dispatch_pending(p_org uuid,p_claims jsonb,p_issuer text,
    p_operation uuid,p_employee uuid,p_first date,p_through date,p_reviewed_today date,p_pending uuid,p_new uuid,p_origin uuid,p_boundary_revision bigint,p_reason text) returns at_private.pending_resolution_receipts
language plpgsql volatile security invoker set search_path = '' as $$
declare actor uuid; result at_private.pending_resolution_receipts;
begin
    actor := at_private.require_verified_context(p_org,p_claims,p_issuer);
    result := at_private.resolve_pending_sync(p_org,actor,p_operation,p_employee,p_first,p_through,p_reviewed_today,p_pending,p_new,p_origin,p_boundary_revision,p_reason);
    -- If expiry or membership is no longer valid, abort the entire transaction, including receipts.
    perform at_private.require_verified_context(p_org,p_claims,p_issuer);
    return result;
end;
$$;
revoke all on function at_private.dispatch_pending(uuid,jsonb,text,uuid,uuid,date,date,date,uuid,uuid,uuid,bigint,text) from public,anon,authenticated,service_role;
commit;
