-- Diagnostic only: approved Al-Tamamtest synthetic staging, never production.
-- Run the entire script in one connection; no deployment or application writes.
-- Simulates SQL claim context using existing test sessions, NOT a signed JWT.
-- No account IDs, session IDs or row contents are returned.
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '10s';
DO $probe$
DECLARE r record; expected_count bigint; seen_count bigint; checked int := 0; seen_roles text[] := '{}';
BEGIN
  IF current_setting('transaction_read_only') <> 'on' THEN RAISE EXCEPTION 'not read only'; END IF;
  FOR r IN SELECT m.organization_id,m.user_id,m.role,s.id AS sid
      FROM public.at_memberships m JOIN public.at_organizations o ON o.id=m.organization_id
      JOIN auth.users u ON u.id=m.user_id
      JOIN LATERAL (SELECT id FROM auth.sessions s WHERE s.user_id=m.user_id AND (s.not_after IS NULL OR s.not_after>statement_timestamp()) ORDER BY s.created_at DESC LIMIT 1) s ON true
      WHERE m.active AND o.active AND u.deleted_at IS NULL AND NOT u.is_anonymous AND (u.banned_until IS NULL OR u.banned_until<=statement_timestamp()) ORDER BY m.role
  LOOP
    IF r.role=ANY(seen_roles) THEN RAISE EXCEPTION 'duplicate role fixture'; END IF;
    seen_roles:=array_append(seen_roles,r.role);
    SELECT count(*) INTO expected_count FROM public.at_employees e WHERE e.organization_id=r.organization_id AND (r.role IN ('admin','super_admin') OR EXISTS (SELECT 1 FROM public.at_supervisor_scope sc WHERE sc.organization_id=e.organization_id AND sc.employee_id=e.id AND sc.user_id=r.user_id));
    IF expected_count=0 OR NOT EXISTS (SELECT 1 FROM public.at_employees WHERE organization_id<>r.organization_id) THEN RAISE EXCEPTION 'insufficient fixture'; END IF;
    IF r.role='supervisor' AND NOT EXISTS (SELECT 1 FROM public.at_employees e WHERE e.organization_id=r.organization_id AND NOT EXISTS (SELECT 1 FROM public.at_supervisor_scope sc WHERE sc.organization_id=e.organization_id AND sc.employee_id=e.id AND sc.user_id=r.user_id)) THEN RAISE EXCEPTION 'insufficient denied fixture'; END IF;
    PERFORM set_config('request.jwt.claims',jsonb_build_object('sub',r.user_id,'session_id',r.sid,'role','authenticated','aud','authenticated','is_anonymous',false)::text,true);
    EXECUTE 'SET LOCAL ROLE authenticated';
    IF current_user<>'authenticated' OR auth.uid() IS DISTINCT FROM r.user_id THEN RAISE EXCEPTION 'role simulation mismatch'; END IF;
    SELECT count(*) INTO seen_count FROM public.at_employees;
    IF seen_count<>expected_count OR EXISTS (SELECT 1 FROM public.at_employees WHERE organization_id<>r.organization_id) THEN RAISE EXCEPTION 'employee visibility mismatch'; END IF;
    IF (SELECT count(*) FROM public.at_memberships)<>1 OR NOT EXISTS (SELECT 1 FROM public.at_memberships m WHERE m.user_id=r.user_id AND m.organization_id=r.organization_id AND m.role=r.role) THEN RAISE EXCEPTION 'membership visibility mismatch'; END IF;
    IF r.role='supervisor' AND EXISTS (SELECT 1 FROM public.at_employees e WHERE NOT EXISTS (SELECT 1 FROM public.at_supervisor_scope sc WHERE sc.organization_id=e.organization_id AND sc.employee_id=e.id AND sc.user_id=r.user_id)) THEN RAISE EXCEPTION 'supervisor scope mismatch'; END IF;
    PERFORM set_config('request.jwt.claims',jsonb_build_object('sub',r.user_id,'session_id','00000000-0000-0000-0000-000000000000','role','authenticated','aud','authenticated','is_anonymous',false)::text,true);
    IF EXISTS (SELECT 1 FROM public.at_memberships) OR EXISTS (SELECT 1 FROM public.at_employees) OR EXISTS (SELECT 1 FROM public.at_organizations) THEN RAISE EXCEPTION 'missing session visible'; END IF;
    EXECUTE 'RESET ROLE';
    PERFORM set_config('request.jwt.claims','{}',true);
    checked:=checked+1;
  END LOOP;
  IF checked<>3 OR NOT (seen_roles @> ARRAY['admin','super_admin','supervisor']) THEN RAISE EXCEPTION 'incomplete role fixture'; END IF;
END $probe$;
SELECT 'PASS: three role RLS and missing-session denial, simulated SQL claims only' AS result;
ROLLBACK;
