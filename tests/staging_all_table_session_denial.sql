-- Diagnostic only: approved Al-Tamamtest synthetic staging, never production.
-- Check all application tables for fail-closed read isolation, not just employee tables.
-- Empty tables provide no positive row-level evidence. No actual JWT or HTTPS login.
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '20s';
DO $probe$
DECLARE r record; t record; claims jsonb; bad_claims jsonb; other_sid uuid;
        checked int := 0; rejected int := 0; populated int := 0; tables int := 0;
        visible boolean; seen_roles text[] := '{}';
BEGIN
  IF current_setting('transaction_read_only') <> 'on' THEN RAISE EXCEPTION 'not read only'; END IF;
  FOR t IN SELECT c.relname,c.relrowsecurity FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
    WHERE n.nspname='public' AND c.relkind IN ('r','p') AND left(c.relname,3)='at_' ORDER BY c.relname
  LOOP
    IF NOT t.relrowsecurity THEN RAISE EXCEPTION 'RLS disabled: %',t.relname; END IF;
    EXECUTE format('SELECT EXISTS (SELECT 1 FROM public.%I)',t.relname) INTO visible;
    IF visible THEN populated:=populated+1; END IF;
    tables:=tables+1;
  END LOOP;
  IF tables<>33 OR populated=0 THEN RAISE EXCEPTION 'unexpected or empty inventory'; END IF;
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
    SELECT s.id INTO other_sid FROM auth.sessions s JOIN auth.users u ON u.id=s.user_id
      WHERE s.user_id<>r.user_id AND (s.not_after IS NULL OR s.not_after>statement_timestamp())
        AND u.deleted_at IS NULL AND NOT u.is_anonymous
        AND (u.banned_until IS NULL OR u.banned_until<=statement_timestamp()) ORDER BY s.created_at DESC LIMIT 1;
    IF other_sid IS NULL THEN RAISE EXCEPTION 'missing foreign session fixture'; END IF;
    claims:=jsonb_build_object('sub',r.user_id,'session_id',r.sid,'role','authenticated','aud','authenticated','is_anonymous',false);
    PERFORM set_config('request.jwt.claims',claims::text,true);
    EXECUTE 'SET LOCAL ROLE authenticated';
    IF current_user<>'authenticated' OR auth.uid() IS DISTINCT FROM r.user_id
      OR at_access.active_membership(r.organization_id) IS DISTINCT FROM true
      OR NOT EXISTS (SELECT 1 FROM public.at_employees) THEN
      RAISE EXCEPTION 'positive control failed';
    END IF;
    FOREACH bad_claims IN ARRAY ARRAY[
      claims-'session_id',
      claims||jsonb_build_object('session_id','not-a-uuid'),
      claims||jsonb_build_object('session_id',other_sid),
      claims-'sub'
    ] LOOP
      PERFORM set_config('request.jwt.claims',bad_claims::text,true);
      FOR t IN SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
        WHERE n.nspname='public' AND c.relkind IN ('r','p') AND left(c.relname,3)='at_' ORDER BY c.relname
      LOOP
        EXECUTE format('SELECT EXISTS (SELECT 1 FROM public.%I)',t.relname) INTO visible;
        IF visible THEN RAISE EXCEPTION 'invalid claim exposed rows in %',t.relname; END IF;
        rejected:=rejected+1;
      END LOOP;
    END LOOP;
    EXECUTE 'RESET ROLE';
    PERFORM set_config('request.jwt.claims','{}',true);
    checked:=checked+1;
  END LOOP;
  IF checked<>3 OR rejected<>396 OR NOT (seen_roles @> ARRAY['admin','super_admin','supervisor']) THEN
    RAISE EXCEPTION 'incomplete denial coverage';
  END IF;
  RAISE NOTICE 'tables=% populated=% empty=% denial_checks=%',tables,populated,tables-populated,rejected;
END $probe$;
SELECT 'PASS: 396 all-table invalid-claim checks, simulated SQL only' AS result,
 (SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind IN ('r','p') AND left(c.relname,3)='at_') AS tables;
ROLLBACK;
