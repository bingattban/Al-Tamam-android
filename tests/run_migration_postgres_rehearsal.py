#!/usr/bin/env python3
"""Real isolated PostgreSQL rehearsal: synthetic JVM export, no production connection."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import uuid

from run_cloud_sql_checks import ROOT, BOOTSTRAP, check_prerequisites
from schema_setup_plan import verify_plan
from migration_destination_write import parse_plan, rehearse_with_retry, LOCKED_TABLES
from migration_destination_read import DestinationRejected, require
from migration_destination_contract import COLUMNS
from migration_rehearsal_audit import audit_report
from verify_migration_review_bridge import fixture

DATABASE = 'altamam_rehearsal_integration'
OWNER = 'altamam_rehearsal_owner'
PORT = 55439


def synthetic_export(command, env):
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric import rsa
    org, lineage, actor = (uuid.uuid4() for _ in range(3))
    key = rsa.generate_private_key(public_exponent=65537, key_size=3072)
    der = key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    raw = fixture(org, lineage, actor, der, hashlib.sha256(der).digest())
    result = subprocess.run([*command, '--rehearsal-plan'], input=raw, stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE, env=env, timeout=90, check=True)
    pin = hashlib.sha256(result.stdout).hexdigest()
    plan = parse_plan(result.stdout, pin)
    require(plan['organization'] == str(org))
    require([r['user_id'] for r in plan['tables']['at_memberships']] == [str(actor)])
    require(plan['tables']['at_employees'][0]['employee_code'] == '00007')
    require(bool(plan['tables']['at_employee_code_registry']))
    return result.stdout, pin, str(org), str(actor)


# Capture relevant catalog metadata as well as every application's table row.
# This is a comparison on one disposable cluster, not a portable schema hash.
BASELINE_SQL = r"""
select 'CATALOG|' || jsonb_build_object(
 'relations', (select jsonb_agg(to_jsonb(q) order by q.n,q.r) from (
   select n.nspname n,c.relname r,c.relkind,c.relrowsecurity,c.relforcerowsecurity,
          pg_get_userbyid(c.relowner) owner,c.relacl::text acl
   from pg_class c join pg_namespace n on n.oid=c.relnamespace
   where n.nspname in ('public','at_private','at_access','auth') and c.relkind in ('r','p','v','m','S')
 ) q),
 'columns', (select jsonb_agg(to_jsonb(q) order by q.n,q.r,q.attnum) from (
   select n.nspname n,c.relname r,a.attnum,a.attname,format_type(a.atttypid,a.atttypmod) typ,
          a.attnotnull,a.attidentity,a.attgenerated,a.attacl::text acl,pg_get_expr(d.adbin,d.adrelid) def
   from pg_attribute a join pg_class c on c.oid=a.attrelid join pg_namespace n on n.oid=c.relnamespace
   left join pg_attrdef d on d.adrelid=c.oid and d.adnum=a.attnum
   where n.nspname in ('public','at_private','at_access','auth') and c.relkind in ('r','p','v','m')
         and a.attnum>0 and not a.attisdropped
 ) q),
 'constraints', (select jsonb_agg(to_jsonb(q) order by q.n,q.r,q.conname) from (
   select n.nspname n,c.relname r,k.conname,k.convalidated,k.condeferrable,k.condeferred,pg_get_constraintdef(k.oid) def
   from pg_constraint k join pg_class c on c.oid=k.conrelid join pg_namespace n on n.oid=c.relnamespace
   where n.nspname in ('public','at_private','at_access','auth')
 ) q),
 'triggers', (select jsonb_agg(to_jsonb(q) order by q.n,q.r,q.tgname) from (
   select n.nspname n,c.relname r,t.tgname,t.tgenabled,t.tgisinternal,pg_get_triggerdef(t.oid) def
   from pg_trigger t join pg_class c on c.oid=t.tgrelid join pg_namespace n on n.oid=c.relnamespace
   where n.nspname in ('public','at_private','at_access','auth')
 ) q),
 'policies', (select jsonb_agg(to_jsonb(p) order by schemaname,tablename,policyname) from pg_policies p
   where schemaname in ('public','at_private','at_access','auth')),
 'indexes', (select jsonb_agg(to_jsonb(i) order by schemaname,tablename,indexname) from pg_indexes i
   where schemaname in ('public','at_private','at_access','auth')),
 'functions', (select jsonb_agg(to_jsonb(q) order by q.n,q.r,q.args) from (
   select n.nspname n,p.proname r,pg_get_function_identity_arguments(p.oid) args,
          pg_get_userbyid(p.proowner) owner,p.proacl::text acl,pg_get_functiondef(p.oid) def
   from pg_proc p join pg_namespace n on n.oid=p.pronamespace
   where n.nspname in ('public','at_private','at_access','auth') and p.prokind in ('f','p')
 ) q),
 'schemas', (select jsonb_agg(to_jsonb(q) order by q.nspname) from (
   select nspname,pg_get_userbyid(nspowner) owner,nspacl::text acl from pg_namespace
   where nspname in ('public','at_private','at_access','auth')
 ) q)
)::text;
select format($q$select 'TABLE|' || %L || '|' || coalesce(jsonb_agg(to_jsonb(t) order by to_jsonb(t)), '[]'::jsonb)::text from %I.%I t;$q$,
    schemaname||'.'||tablename, schemaname, tablename)
    from pg_catalog.pg_tables where schemaname in ('public','at_private','at_access','auth')
    order by schemaname,tablename
\gexec
select 'BASELINE-END';
"""


def capture_baseline(sql):
    output=sql(input=BASELINE_SQL, text=True, capture_output=True).stdout
    lines=output.splitlines()
    require(len(lines)>2 and lines[0].startswith('CATALOG|') and lines[-1]=='BASELINE-END')
    catalog=json.loads(lines[0].split('|',1)[1])
    require(type(catalog) is dict and all(catalog.get(k) for k in
        ('relations','columns','constraints','triggers','policies','indexes','functions','schemas')))
    require(all(line.startswith('TABLE|') for line in lines[1:-1]))
    names=[]
    for line in lines[1:-1]:
        _,name,data=line.split('|',2)
        require(type(json.loads(data)) is list)
        names.append(name)
    require(len(names)==len(set(names)) and (set(LOCKED_TABLES)|{'auth.users','auth.sessions'}) <= set(names))
    return output


def seed_other_organization(raw, pin, org, sql):
    # Duplicate the exported employee UUID and code in another organization, not the target.
    # All interpolated identifiers are canonical UUIDs; values are fixed synthetic literals.
    plan=parse_plan(raw,pin)
    other=str(uuid.uuid4())
    require(other!=org)
    employee=plan['tables']['at_employees'][0]
    employee_id=str(uuid.UUID(employee['id']))
    shift_id=str(uuid.UUID(employee['shift_id']))
    require(employee['employee_code']=='00007')
    sql(input=f"""insert into public.at_organizations(id,name,active) values ('{other}','Other synthetic organization',true);
insert into public.at_shifts(organization_id,id,name) values ('{other}','{shift_id}','Other synthetic shift');
insert into public.at_employees(organization_id,id,employee_code,full_name,rank,shift_id,joined_date,active)
values ('{other}','{employee_id}','00007','Other synthetic employee','','{shift_id}','2024-01-01',true);""",text=True)
    return other


def exercise(raw, pin, org, socket, sql):
    # Data and catalog checks run independently on new psql connections.
    require(parse_plan(raw,pin)['organization']==org)
    def baseline():
        return capture_baseline(sql)
    def run():
        return rehearse_with_retry(raw, pin, database=DATABASE, socket_dir=str(socket), port=PORT, user=OWNER)
    before = baseline()
    for _ in range(2):
        report = run()
        require(audit_report(raw, pin, report)['report_consistent'])
        require(baseline() == before)
    # Deliberately fail a real CHECK after earlier rows (shift and registry) were inserted.
    invalid = parse_plan(raw, pin)
    invalid['tables']['at_employees'][0]['full_name'] = ''
    bad = json.dumps(invalid, ensure_ascii=False).encode('utf-8')
    try:
        rehearse_with_retry(bad, hashlib.sha256(bad).hexdigest(), database=DATABASE,
                            socket_dir=str(socket), port=PORT, user=OWNER)
    except Exception as exc:
        diag=getattr(exc,'diag',None)
        require(getattr(exc,'sqlstate',None)=='23514' and
                getattr(diag,'schema_name',None)=='public' and
                getattr(diag,'table_name',None)=='at_employees' and
                getattr(diag,'constraint_name',None)=='at_employees_full_name_check')
        require(baseline() == before)
    else:
        raise RuntimeError('invalid employee was accepted')
    # Reject active organization before any writes, then verify unchanged state.
    sql(input=f"update public.at_organizations set active=true where id='{org}';", text=True)
    active_baseline = baseline()
    try:
        try:
            run()
        except DestinationRejected:
            require(baseline() == active_baseline)
        else:
            raise RuntimeError('active organization was accepted')
    finally:
        sql(input=f"update public.at_organizations set active=false where id='{org}';", text=True)
    require(baseline() == before)
    # An inactive but nonempty target must also be rejected without modifying its existing row.
    shift=str(uuid.uuid4())
    sql(input=f"insert into public.at_shifts(organization_id,id,name) values ('{org}','{shift}','Existing synthetic shift');",text=True)
    nonempty_baseline=baseline()
    try:
        try:
            run()
        except DestinationRejected:
            require(baseline()==nonempty_baseline)
        else:
            raise RuntimeError('nonempty organization was accepted')
    finally:
        sql(input=f"delete from public.at_shifts where organization_id='{org}' and id='{shift}';",text=True)
    require(baseline()==before)
    # A target may be empty in all 30 projected tables yet retain operational
    # history. The audit row is immutable; leave it only in this disposable DB.
    audit_id=str(uuid.uuid4())
    sql(input=f"insert into public.at_audit_logs(organization_id,id,action_name) values ('{org}','{audit_id}','synthetic-preexisting-audit');",text=True)
    operational_baseline=baseline()
    try:
        run()
    except DestinationRejected:
        require(baseline()==operational_baseline)
    else:
        raise RuntimeError('target with operational history was accepted')
    return {'mode':'isolated-postgres-rehearsal', 'plan_sha256':pin, 'runs':2,
            'table_count':30, 'constraint_failure_rolled_back':True, 'active_target_rejected':True, 'full_row_baseline_unchanged':True, 'catalog_baseline_unchanged':True, 'nonempty_target_rejected':True,'operational_history_rejected':True,
            'write_authorized':False, 'deployment_authorized':False, 'phase_closed':False}


def exercise_contention(raw, pin, socket, sql, connect):
    """Actual lock contention on the isolated cluster; no commit or external endpoint."""
    before = capture_baseline(sql)
    options = dict(database=DATABASE, socket_dir=str(socket), port=PORT, user=OWNER)
    blocker = connect(dbname=DATABASE, host=str(socket), port=PORT, user=OWNER,
                      connect_timeout=5, autocommit=False)
    released = False
    delays = []
    exhausted_delays = []

    def release():
        nonlocal released
        if not released:
            try:
                blocker.rollback()
            finally:
                blocker.close()
                released = True

    def after_timeout(delay):
        # Release only after the retry policy observed a transient SQLSTATE.
        require(delay == 0.25 and not delays and not released)
        delays.append(delay)
        release()

    try:
        with blocker.cursor() as cursor:
            cursor.execute("SET LOCAL statement_timeout = '15s'")
            cursor.execute("SET LOCAL lock_timeout = '5s'")
            cursor.execute("LOCK TABLE public.at_organizations IN ACCESS EXCLUSIVE MODE")
        # The default one-attempt path must propagate a genuine lock timeout.
        try:
            rehearse_with_retry(raw, pin, max_attempts=1, **options)
        except Exception as exc:
            require(getattr(exc, 'sqlstate', None) == '55P03')
        else:
            raise RuntimeError('locked destination was accepted')
        # Keep the blocker through the entire retry budget. No additional retry is allowed.
        def keep_locked(delay):
            require(delay == 0.25 and not exhausted_delays and not released)
            exhausted_delays.append(delay)

        try:
            rehearse_with_retry(raw, pin, max_attempts=2, sleep=keep_locked, **options)
        except Exception as exc:
            require(getattr(exc, 'sqlstate', None) == '55P03')
        else:
            raise RuntimeError('persistent lock was accepted')
        require(exhausted_delays == [0.25] and not released)
        # Still locked: one further failure must trigger exactly one bounded retry.
        report = rehearse_with_retry(raw, pin, max_attempts=2, sleep=after_timeout, **options)
        require(released and delays == [0.25] and report['attempts'] == 2)
        require(audit_report(raw, pin, report)['report_consistent'])
    finally:
        release()
    require(capture_baseline(sql) == before)
    return {'lock_timeout_rejected': True, 'contention_retry_verified': True,
            'contention_baseline_unchanged': True, 'retry_budget_exhausted': True}


def exercise_late_readback_mismatch(raw, pin, socket, sql):
    """Inject a real row change inside the disposable transaction after full readback.
    The test harness alone injects the fault; production rehearsal is unmodified.
    """
    from unittest.mock import patch
    from migration_destination_read import reconcile
    plan = parse_plan(raw, pin)
    employee = plan['tables']['at_employees'][0]
    replacement = 'Synthetic readback mismatch'
    require(employee['full_name'] != replacement)
    before = capture_baseline(sql)
    observed = []
    retries = []

    def inject(cursor, organization, tables):
        require(not observed and organization == plan['organization'])
        counts = reconcile(cursor, organization, tables)
        require(counts == {name: len(rows) for name, rows in plan['tables'].items()})
        observed.append('full-readback')
        cursor.execute(
            'UPDATE public.at_employees SET full_name=%s WHERE organization_id=%s::uuid AND id=%s::uuid',
            (replacement, organization, employee['id']))
        require(cursor.rowcount == 1)
        observed.append('row-changed')
        try:
            reconcile(cursor, organization, tables)
        except DestinationRejected:
            observed.append('mismatch-rejected')
            raise
        raise RuntimeError('modified destination passed reconciliation')

    def no_retry(delay):
        retries.append(delay)
        raise RuntimeError('nontransient mismatch must never retry')

    with patch('migration_destination_write.reconcile', side_effect=inject):
        try:
            rehearse_with_retry(raw, pin, database=DATABASE, socket_dir=str(socket),
                                port=PORT, user=OWNER, max_attempts=3, sleep=no_retry)
        except DestinationRejected as exc:
            # Cleanup uncertainty is not evidence of a successful rollback.
            require(type(exc) is DestinationRejected)
        else:
            raise RuntimeError('late readback mismatch accepted')
    require(observed == ['full-readback', 'row-changed', 'mismatch-rejected'] and not retries)
    require(capture_baseline(sql) == before)
    return {'late_readback_mismatch_rejected': True, 'late_failure_no_retry': True,
            'late_failure_baseline_unchanged': True}


def run(command):
    sources = verify_plan()
    env, binaries = check_prerequisites(with_gateway=True)
    # The real psycopg connection must not inherit libpq routing variables.
    require(not any(k.upper().startswith('PG') for k in os.environ))
    raw, pin, org, actor = synthetic_export(command, env)
    with tempfile.TemporaryDirectory(prefix='altamam-rehearsal-', dir='/tmp') as folder:
        root = Path(folder); data = root/'data'; socket = root/'socket'; socket.mkdir(mode=0o700)
        def cmd(name, *args, **kwargs):
            return subprocess.run([binaries[name], *map(str,args)], env=env, check=True, **kwargs)
        cmd('initdb','-D',data,'--auth=trust','--username=altamam_test','--encoding=UTF8','--no-locale',timeout=90)
        try:
            cmd('pg_ctl','-D',data,'-l',root/'postgres.log','-o',f"-h '' -k {socket} -p {PORT}",'-w','-t','30','start',timeout=45)
            def psql(*args, owner=False, **kwargs):
                return cmd('psql','-X','-w','-qAt','-h',socket,'-p',PORT,'-U',OWNER if owner else 'altamam_test',
                           '-d',DATABASE if owner else 'postgres','-v','ON_ERROR_STOP=1',*args,timeout=180,**kwargs)
            roles, marker, rest = BOOTSTRAP.partition('create schema auth;')
            require(bool(marker))
            psql(input=roles+f'create role {OWNER} login nosuperuser nobypassrls nocreatedb nocreaterole;\ncreate database {DATABASE} owner {OWNER};\n',text=True)
            def sql(*args, **kwargs): return psql(*args,owner=True,**kwargs)
            sql(input=marker+rest,text=True)
            for source,_ in sources:
                sql(input=source.content)
            sql(input=f"insert into auth.users(id) values ('{actor}');\ninsert into public.at_organizations(id,name,active) values ('{org}','Synthetic rehearsal',false);",text=True)
            seed_other_organization(raw,pin,org,sql)
            import psycopg
            contention=exercise_contention(raw,pin,socket,sql,psycopg.connect)
            late_failure=exercise_late_readback_mismatch(raw,pin,socket,sql)
            result=exercise(raw,pin,org,socket,sql)
            result.update(contention)
            result.update(late_failure)
            result['other_organization_seeded']=True
        finally:
            if (data/'postmaster.pid').exists():
                cmd('pg_ctl','-D',data,'-m','immediate','-w','-t','30','stop',timeout=45)
    return result


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--preflight-only',action='store_true')
    parser.add_argument('worker',nargs=argparse.REMAINDER)
    args=parser.parse_args()
    try:
        if args.preflight_only:
            verify_plan()
            try:
                check_prerequisites(with_gateway=True)
            except RuntimeError as exc:
                print('FAIL: '+str(exc),file=sys.stderr)
                return 1
            require(not any(k.upper().startswith('PG') for k in os.environ))
            print('Prerequisites available; no rehearsal executed.')
        else:
            worker=args.worker[1:] if args.worker[:1]==['--'] else args.worker
            require(bool(worker))
            print(json.dumps(run(worker),sort_keys=True))
        return 0
    except Exception as exc:
        # Do not expose SQL arguments, synthetic bundle, or credentials in logs.
        print('FAIL: isolated PostgreSQL rehearsal: '+type(exc).__name__,file=sys.stderr)
        return 1

if __name__=='__main__': raise SystemExit(main())
