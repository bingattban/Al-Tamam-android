-- Diagnostic only: approved Al-Tamamtest synthetic staging, never production.
-- Verify the current uninstalled gateway baseline and owner-only hook evidence.
-- This is NOT proof of Auth hook registration, token issuance or leave denial.
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '10s';
DO $probe$
DECLARE hook record; r record; result jsonb; sample_claims jsonb := '{"probe":"synthetic"}';
        seen_roles text[] := '{}'; checked int := 0;
BEGIN
  IF current_setting('transaction_read_only') <> 'on' THEN RAISE EXCEPTION 'not read only'; END IF;
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname IN ('altamam_fence_gateway','altamam_fence_executor'))
     OR EXISTS (SELECT 1 FROM pg_namespace WHERE nspname='at_pilot_exec') THEN
    RAISE EXCEPTION 'gateway baseline changed: review before acceptance';
  END IF;
  SELECT p.oid,p.proowner,p.prosecdef,p.proconfig,n.oid AS schema_oid,p.proacl
    INTO STRICT hook FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
    WHERE p.oid=to_regprocedure('at_access.block_supervisor_leave_token(jsonb)');
  IF session_user<>current_user OR hook.proowner<>current_user::regrole::oid
     OR NOT hook.prosecdef OR hook.proconfig IS DISTINCT FROM ARRAY['search_path=""']::text[]
     OR NOT has_schema_privilege('supabase_auth_admin',hook.schema_oid,'USAGE')
     OR NOT has_function_privilege('supabase_auth_admin',hook.oid,'EXECUTE')
     OR has_function_privilege('supabase_auth_admin',hook.oid,'EXECUTE WITH GRANT OPTION')
     OR EXISTS (SELECT 1 FROM aclexplode(coalesce(hook.proacl,acldefault('f',hook.proowner))) a
       WHERE a.grantee<>hook.proowner AND
       (a.grantee<>'supabase_auth_admin'::regrole::oid OR a.privilege_type<>'EXECUTE' OR a.is_grantable)) THEN
    RAISE EXCEPTION 'unexpected hook owner or ACL';
  END IF;
  IF EXISTS (SELECT 1 FROM unnest(ARRAY['anon','authenticated','service_role']) AS x(role_name)
    WHERE has_function_privilege(x.role_name,hook.oid,'EXECUTE')) THEN
    RAISE EXCEPTION 'client role has hook execute privilege';
  END IF;
  IF EXISTS (SELECT 1 FROM public.at_leave_permission_grants WHERE is_frozen AND grant_type='leave'
    AND (statement_timestamp() AT TIME ZONE 'Asia/Aden')::date BETWEEN start_date AND end_date) THEN
    RAISE EXCEPTION 'leave fixtures changed: use separate reviewed leave test';
  END IF;
  FOR r IN SELECT m.user_id,m.role FROM public.at_memberships m
    JOIN public.at_organizations o ON o.id=m.organization_id
    JOIN auth.users u ON u.id=m.user_id
    WHERE m.active AND o.active AND u.deleted_at IS NULL AND NOT u.is_anonymous
      AND (u.banned_until IS NULL OR u.banned_until<=statement_timestamp())
  LOOP
    IF r.role=ANY(seen_roles) THEN RAISE EXCEPTION 'duplicate role fixture'; END IF;
    seen_roles:=array_append(seen_roles,r.role);
    result:=at_access.block_supervisor_leave_token(jsonb_build_object('user_id',r.user_id,'claims',sample_claims));
    IF result IS DISTINCT FROM jsonb_build_object('claims',sample_claims) THEN
      RAISE EXCEPTION 'unexpected hook result for no-leave fixture';
    END IF;
    checked:=checked+1;
  END LOOP;
  IF checked<>3 OR NOT (seen_roles @> ARRAY['admin','super_admin','supervisor']) THEN
    RAISE EXCEPTION 'incomplete role fixture';
  END IF;
END $probe$;
SELECT 'PASS: gateway absent, hook ACL and three no-leave owner calls; hosted Auth unverified' AS result;
ROLLBACK;
