-- Diagnostic only: approved Al-Tamamtest synthetic staging, never production.
-- Effective PostgreSQL ACL snapshot, not an HTTPS/JWT or restricted host acceptance.
-- Counts describe the reviewed schema revision; a changed inventory requires review.
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '10s';
DO $probe$
DECLARE r text; t_count bigint; c_count bigint; readable bigint; writable bigint;
        private_count bigint; public_count bigint; access_count bigint; callable_count bigint;
BEGIN
  IF current_setting('transaction_read_only') <> 'on' THEN RAISE EXCEPTION 'not read only'; END IF;
  SELECT count(*) INTO t_count FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
    WHERE n.nspname='public' AND c.relkind IN ('r','p') AND left(c.relname,3)='at_';
  SELECT count(*) INTO c_count FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
    JOIN pg_attribute a ON a.attrelid=c.oid WHERE n.nspname='public' AND c.relkind IN ('r','p')
    AND left(c.relname,3)='at_' AND a.attnum>0 AND NOT a.attisdropped;
  IF t_count<>33 OR c_count<>257 THEN RAISE EXCEPTION 'table or column inventory changed'; END IF;
  FOR r IN SELECT unnest(ARRAY['anon','authenticated','service_role']) LOOP
    SELECT count(*) FILTER (WHERE has_column_privilege(r,c.oid,a.attnum,'SELECT')),
           count(*) FILTER (WHERE has_column_privilege(r,c.oid,a.attnum,'INSERT') OR has_column_privilege(r,c.oid,a.attnum,'UPDATE'))
      INTO readable,writable FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
      JOIN pg_attribute a ON a.attrelid=c.oid WHERE n.nspname='public' AND c.relkind IN ('r','p')
      AND left(c.relname,3)='at_' AND a.attnum>0 AND NOT a.attisdropped;
    IF writable<>0 OR readable<>(CASE WHEN r='authenticated' THEN c_count ELSE 0 END) THEN
      RAISE EXCEPTION 'unexpected effective column privilege: %',r;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
      WHERE n.nspname='public' AND c.relkind IN ('r','p') AND left(c.relname,3)='at_'
      AND (has_table_privilege(r,c.oid,'DELETE') OR has_table_privilege(r,c.oid,'TRUNCATE'))) THEN
      RAISE EXCEPTION 'unexpected effective table write privilege: %',r;
    END IF;
    SELECT count(*) FILTER (WHERE n.nspname='at_private'),count(*) FILTER (WHERE n.nspname='public'),
      count(*) FILTER (WHERE n.nspname='at_access'),
      count(*) FILTER (WHERE has_schema_privilege(r,n.oid,'USAGE') AND has_function_privilege(r,p.oid,'EXECUTE'))
      INTO private_count,public_count,access_count,callable_count
      FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
      WHERE n.nspname IN ('public','at_private','at_access') AND NOT EXISTS
      (SELECT 1 FROM pg_depend d WHERE d.classid='pg_proc'::regclass AND d.objid=p.oid AND d.deptype='e');
    IF private_count<>29 OR public_count<>4 OR access_count<>2 THEN RAISE EXCEPTION 'routine inventory changed'; END IF;
    IF callable_count<>(CASE WHEN r='authenticated' THEN 1 ELSE 0 END) THEN
      RAISE EXCEPTION 'unexpected effective routine access: %',r;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
      WHERE n.nspname IN ('public','at_private','at_access') AND NOT EXISTS
      (SELECT 1 FROM pg_depend d WHERE d.classid='pg_proc'::regclass AND d.objid=p.oid AND d.deptype='e')
      AND has_schema_privilege(r,n.oid,'USAGE') AND has_function_privilege(r,p.oid,'EXECUTE')
      AND NOT (r='authenticated' AND n.nspname='at_access' AND p.proname='active_membership' AND p.prosecdef)) THEN
      RAISE EXCEPTION 'unexpected callable routine: %',r;
    END IF;
  END LOOP;
END $probe$;
SELECT 'PASS: effective column and application routine privileges, catalog only' AS result;
ROLLBACK;
