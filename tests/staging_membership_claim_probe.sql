-- Diagnostic only: approved Al-Tamamtest synthetic staging, never production.
-- Simulated SQL claims against existing test sessions; no JWT/HTTPS Auth acceptance.
-- No fixture identifiers or row contents are returned; no changes to sessions or data.
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '10s';
DO $probe$
DECLARE r record; foreign_org uuid; other_sid uuid; claims jsonb;
        bad_claims jsonb; checked int := 0; rejected int := 0; seen_roles text[] := '{}';
BEGIN
  IF current_setting('transaction_read_only') <> 'on' THEN RAISE EXCEPTION 'not read only'; END IF;
  IF (SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
      WHERE n.nspname='at_access' AND p.proname='active_membership' AND p.prosecdef
        AND p.proconfig @> ARRAY['search_path=""'])<>1 THEN
    RAISE EXCEPTION 'unexpected membership helper security configuration';
  END IF;
  FOR r IN SELECT m.organization_id,m.user_id,m.role,s.id AS sid
    FROM public.at_memberships m JOIN public.at_organizations o ON o.id=m.organization_id
    JOIN auth.users u ON u.id=m.user_id
    JOIN LATERAL (SELECT id FROM auth.sessions s WHERE s.user_id=m.user_id
      AND (s.not_after IS NULL OR s.not_after>statement_timestamp()) ORDER BY s.created_at DESC LIMIT 1) s ON true
    WHERE m.active AND o.active AND u.deleted_at IS NULL AND NOT u.is_anonymous
      AND (u.banned_until IS NULL OR u.banned_until<=statement_timestamp()) ORDER BY m.role
  LOOP
    IF r.role=ANY(seen_roles) THEN RAISE EXCEPTION 'duplicate role fixture'; END IF;
    seen_roles:=array_append(seen_roles,r.role);
    SELECT o.id INTO foreign_org FROM public.at_organizations o
      WHERE o.id<>r.organization_id AND NOT EXISTS (SELECT 1 FROM public.at_memberships m
        WHERE m.organization_id=o.id AND m.user_id=r.user_id AND m.active) ORDER BY o.id LIMIT 1;
    SELECT s.id INTO other_sid FROM auth.sessions s JOIN auth.users u ON u.id=s.user_id
      WHERE s.user_id<>r.user_id AND (s.not_after IS NULL OR s.not_after>statement_timestamp())
        AND u.deleted_at IS NULL AND NOT u.is_anonymous
        AND (u.banned_until IS NULL OR u.banned_until<=statement_timestamp()) ORDER BY s.created_at DESC LIMIT 1;
    IF foreign_org IS NULL OR other_sid IS NULL THEN RAISE EXCEPTION 'insufficient negative fixtures'; END IF;
    claims:=jsonb_build_object('sub',r.user_id,'session_id',r.sid,'role','authenticated','aud','authenticated','is_anonymous',false);
    PERFORM set_config('request.jwt.claims',claims::text,true);
    EXECUTE 'SET LOCAL ROLE authenticated';
    IF current_user<>'authenticated' OR auth.uid() IS DISTINCT FROM r.user_id THEN RAISE EXCEPTION 'role simulation mismatch'; END IF;
    IF at_access.active_membership(r.organization_id) IS DISTINCT FROM true
       OR at_access.active_membership(foreign_org) IS DISTINCT FROM false
       OR at_access.active_membership(NULL::uuid) IS DISTINCT FROM false THEN
      RAISE EXCEPTION 'membership positive or foreign/null organization mismatch';
    END IF;
    FOREACH bad_claims IN ARRAY ARRAY[
      claims-'session_id',
      claims||jsonb_build_object('session_id','not-a-uuid'),
      claims||jsonb_build_object('session_id',other_sid),
      claims-'sub'
    ] LOOP
      PERFORM set_config('request.jwt.claims',bad_claims::text,true);
      IF at_access.active_membership(r.organization_id) IS DISTINCT FROM false
         OR EXISTS (SELECT 1 FROM public.at_memberships)
         OR EXISTS (SELECT 1 FROM public.at_employees)
         OR EXISTS (SELECT 1 FROM public.at_organizations) THEN
        RAISE EXCEPTION 'invalid claim context unexpectedly authorized';
      END IF;
      rejected:=rejected+1;
    END LOOP;
    EXECUTE 'RESET ROLE';
    PERFORM set_config('request.jwt.claims','{}',true);
    checked:=checked+1;
  END LOOP;
  IF checked<>3 OR rejected<>12 OR NOT (seen_roles @> ARRAY['admin','super_admin','supervisor']) THEN
    RAISE EXCEPTION 'incomplete membership fixture';
  END IF;
END $probe$;
SELECT 'PASS: three membership roles and twelve invalid claim contexts, simulated SQL only' AS result;
ROLLBACK;
