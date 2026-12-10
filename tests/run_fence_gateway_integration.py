#!/usr/bin/env python3
"""Real DB-API integration, ONLY inside run_cloud_sql_checks's disposable cluster.
Uses real cryptographic JWTs signed by ephemeral test keys, not hosted Supabase.
No production DSN or credentials accepted. psycopg 3 is a test-only prerequisite.
"""
import json
import os
from pathlib import Path
import re
import sys
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'server'))
import fence_gateway as gateway
from crypto_jwk_fixtures import p256_jwk

ISSUER = 'https://test.invalid/auth/v1'


def check(condition, message):
    if not condition:
        raise RuntimeError(message)


def private_socket(value):
    path = Path(value)
    check(path.is_absolute() and path == path.resolve() and
          path.parent.parent == Path('/tmp') and path.name == 'socket' and
          re.fullmatch(r'altamam-pg-[a-z0-9_]+', path.parent.name) is not None,
          'Not a disposable cluster socket')
    for directory in (path.parent, path):
        stat = directory.stat()
        check(directory.is_dir() and stat.st_uid == os.geteuid() and
              stat.st_mode & 0o077 == 0, 'Unsafe socket directory')
    check((path.parent / 'data' / 'PG_VERSION').is_file(), 'Missing private cluster')
    return path


class DeferredCommitFailure:
    """Trigger a genuine commit-time unique violation in the same transaction."""
    def __init__(self, connection):
        self.connection = connection
        self.commit_sqlstate = None

    def __getattr__(self, name):
        return getattr(self.connection, name)

    def commit(self):
        with self.connection.cursor() as cur:
            cur.execute('create temp table gateway_commit_probe (id int unique deferrable initially deferred) on commit drop')
            cur.execute('insert into gateway_commit_probe values (1), (1)')
        try:
            self.connection.commit()
        except Exception as exc:
            self.commit_sqlstate = getattr(exc, "sqlstate", None)
            raise
        raise AssertionError('Deferred constraint unexpectedly succeeded')



class TransactionPolicyProbe:
    """Start with unsafe session defaults; verify effective settings at COMMIT."""
    SETTINGS_SQL = ("select current_setting('synchronous_commit'), "
                    "(select setting::int from pg_settings where name='lock_timeout'), "
                    "(select setting::int from pg_settings where name='statement_timeout'), "
                    "(select setting::int from pg_settings where name='idle_in_transaction_session_timeout')")

    def __init__(self, connection):
        self.connection = connection
        self.checked = False
        with connection.cursor() as cursor:
            for setting in ('synchronous_commit = off', 'lock_timeout = 0',
                            'statement_timeout = 0', 'idle_in_transaction_session_timeout = 0'):
                cursor.execute('SET SESSION ' + setting)
        connection.commit()

    def __getattr__(self, name):
        return getattr(self.connection, name)

    def commit(self):
        with self.connection.cursor() as cursor:
            cursor.execute(self.SETTINGS_SQL)
            check(cursor.fetchone() == ('on', 5000, 15000, 15000),
                  'Gateway did not enforce transaction-local settings')
        self.connection.commit()
        with self.connection.cursor() as cursor:
            cursor.execute(self.SETTINGS_SQL)
            check(cursor.fetchone() == ('off', 0, 0, 0),
                  'Gateway leaked transaction settings to the session')
        self.connection.rollback()
        self.checked = True

def direct_role_boundary(connect, normal, claims, settle, rejected, fence_count):
    """Exercise the actual schema under a fresh NOINHERIT/NOBYPASSRLS login.

    Only disposable PostgreSQL fixtures are modified. Do not mistake the
    existing owner's successful operation for a limited-login acceptance.
    No broad table write grants, role membership or SECURITY DEFINER changes.
    """
    from cloud_pilot_plan import screen_pilot_role
    role='altamam_fence_gateway'
    functions=(
        'at_private.fence_attendance_operation(uuid,jsonb,text,uuid,date,bigint,text,text)',
        'at_private.fence_confirmed_override(uuid,jsonb,text,uuid,uuid,uuid,date,uuid,bigint,text)',
    )
    def candidate():
        return connect(role)

    def denied(sql, args=()):
        with candidate() as conn:
            try:
                conn.execute(sql,args)
            except Exception as exc:
                check(getattr(exc,'sqlstate',None)=='42501','Expected insufficient privilege')
                conn.rollback()
            else:
                raise RuntimeError('Limited login unexpectedly permitted operation')

    with connect() as conn:
        conn.execute('create role altamam_fence_gateway login noinherit nosuperuser nocreatedb nocreaterole noreplication nobypassrls')
    try:
        with candidate() as conn, conn.cursor() as cur:
            screen_pilot_role(cur)
        check(fence_count(normal)==0,'Expected unprocessed fence')
        rejected(normal,claims,candidate)
        check(fence_count(normal)==0,'Unprovisioned login wrote fence')
        with connect() as conn:
            conn.execute('grant usage on schema at_private to altamam_fence_gateway')
            for function in functions:
                conn.execute('grant execute on function '+function+' to altamam_fence_gateway')
        # EXECUTE alone cannot supply the privileges required by nested
        # SECURITY INVOKER routines. Capture the real SQLSTATE as evidence.
        args=(normal['organization_id'],json.dumps(claims),ISSUER,normal['employee_id'],
              normal['official_date'],int(normal['expected_revision']),
              normal['content_digest'],normal['operation_id'])
        denied(gateway.NORMAL_SQL,args)
        rejected(normal,claims,candidate)
        check(fence_count(normal)==0,'Entry-point-only grant wrote fence')
        with connect() as conn:
            conn.execute('grant select on public.at_organizations to altamam_fence_gateway')
            conn.execute('grant select on at_private.attendance_operation_fences to altamam_fence_gateway')
        # SELECT is not enough for the table and row locks used by the
        # invoker path. Never solve this by broadening the login blindly.
        denied('lock table public.at_organizations in share mode nowait')
        denied('select id from public.at_organizations for share nowait')
        denied('delete from at_private.attendance_operation_fences where false')
        denied('update public.at_organizations set name=name where false')
        # The owner can write valid evidence; the direct login still cannot
        # read it through the private table without an applicable RLS policy.
        check(settle(normal,claims)['result']=='fenced' and fence_count(normal)==1,
              'Owner reference operation failed')
        with candidate() as conn:
            count=conn.execute('select count(*) from at_private.attendance_operation_fences where organization_id=%s and actor_user_id=%s and operation_id=%s',
                               (normal['organization_id'],normal['actor_user_id'],normal['operation_id'])).fetchone()[0]
            check(count==0,'Private fence rows exposed despite RLS')
        rejected(normal,claims,candidate)
        check(fence_count(normal)==1,'Rejected replay changed durable evidence')
    finally:
        with connect() as conn:
            # Drop only the synthetic role and its fixture grants. No schema
            # object ownership was granted and no existing ACL was replaced.
            conn.execute('drop owned by altamam_fence_gateway')
            conn.execute('drop role altamam_fence_gateway')
    print('PASS: actual fence schema direct-login denial, lock privilege gap and private RLS isolation',flush=True)


def managed_creator_rehearsal(connect):
    """Transactional simulation of the hosted PostgreSQL 16+ creator boundary."""
    from pilot_execution_candidate import (candidate_statements, LOGIN, EXECUTOR,
        LOCK_TABLES, AUTH_TABLES, FENCE_TABLE, DEPENDENCIES)
    with connect() as conn:
        version=int(conn.execute('show server_version_num').fetchone()[0])
        if version<160000:
            print('SKIP: managed non-superuser rehearsal requires PostgreSQL 16+',flush=True)
            conn.rollback()
            return
        # No real service roles, passwords, or remote connections. Roll back
        # every change, including role creation and temporary ownership.
        owner='pilot_managed_creator'
        try:
            conn.execute(f'create role {owner} login createrole bypassrls noinherit')
            conn.execute(f'grant create on database postgres to {owner}')
            for schema in ('public','at_private'):
                conn.execute(f'alter schema {schema} owner to {owner}')
            conn.execute('alter schema auth owner to supabase_auth_admin')
            conn.execute(f'grant usage on schema auth to {owner}')
            for table in AUTH_TABLES:
                conn.execute(f'alter table {table} owner to supabase_auth_admin')
                conn.execute(f'grant select,update on {table} to {owner}')
            for table in LOCK_TABLES+(FENCE_TABLE,):
                conn.execute(f'alter table {table} owner to {owner}')
            for function in DEPENDENCIES:
                conn.execute(f'alter function {function} owner to {owner}')
            conn.execute(f'set session authorization {owner}')
            row=conn.execute("select rolsuper,rolcreaterole,rolbypassrls from pg_roles where rolname=current_user").fetchone()
            check(row==(False,True,True),'Expected non-superuser creator')
            check(conn.execute("select has_table_privilege(current_user,'auth.users','UPDATE WITH GRANT OPTION')").fetchone()==(False,),
                  'Managed fixture unexpectedly has Auth grant option')
            for statement in candidate_statements(managed_auth=True):
                conn.execute(statement)
            check(conn.execute("select current_user=session_user, pg_has_role(current_user,%s,'SET'), pg_has_role(current_user,%s,'USAGE'), has_schema_privilege(%s,'at_pilot_exec','CREATE')",
                               (EXECUTOR,EXECUTOR,EXECUTOR)).fetchone()==(True,False,False,False),
                  'Managed creator temporary authority was not removed')
        finally:
            conn.rollback()
        check(conn.execute("select count(*) from pg_roles where rolname in (%s,%s,%s)",(owner,LOGIN,EXECUTOR)).fetchone()==(0,),
              'Managed rehearsal leaked roles')
        check(conn.execute("select to_regnamespace('at_pilot_exec') is null").fetchone()==(True,),
              'Managed rehearsal leaked schema')
    print('PASS: non-superuser managed creator provisioning and rollback',flush=True)


def integration(connect):
    org, shift, actor, admin, supervisor, sid, admin_sid, supervisor_sid, employee, other, present, absent = [str(uuid4()) for _ in range(12)]

    def query(sql, args=()):
        with connect() as conn:
            return conn.execute(sql, args).fetchone()

    with connect() as conn:
        day, month, epoch = conn.execute("select (clock_timestamp() at time zone 'Asia/Aden')::date, date_trunc('month',clock_timestamp() at time zone 'Asia/Aden')::date, floor(extract(epoch from clock_timestamp()))::bigint").fetchone()
        with conn.cursor() as cur:
            for user, session in ((actor,sid),(admin,admin_sid),(supervisor,supervisor_sid)):
                cur.execute('insert into auth.users(id) values (%s)', (user,))
                cur.execute('insert into auth.sessions(id,user_id) values (%s,%s)', (session,user))
            cur.execute('insert into public.at_organizations(id,name) values (%s,%s)', (org,'gateway synthetic'))
            cur.execute('insert into public.at_shifts(organization_id,id,name) values (%s,%s,%s)', (org,shift,'shift'))
            for emp, code in ((employee,'001'),(other,'002')):
                cur.execute('insert into public.at_employees(organization_id,id,employee_code,full_name,rank,shift_id,joined_date) values (%s,%s,%s,%s,%s,%s,%s::date-30)', (org,emp,code,'test employee','test',shift,day))
                cur.execute('insert into public.at_employee_history values (%s,%s,%s::date-30,1,%s,%s,%s,%s)', (org,emp,day,code,'test employee','test',shift))
            for user, role, linked in ((actor,'super_admin',None),(admin,'admin',None),(supervisor,'supervisor',employee)):
                cur.execute('insert into public.at_memberships(organization_id,user_id,role,linked_employee_id,active) values (%s,%s,%s,%s,true)', (org,user,role,linked))
            cur.execute('insert into public.at_supervisor_scope values (%s,%s,%s)', (org,supervisor,other))
            for status, code, symbol, color in ((present,'present','P','#0000FF'),(absent,'absent','A','#FF0000')):
                cur.execute('insert into public.at_statuses(organization_id,id,code_key,name,symbol,color_hex) values (%s,%s,%s,%s,%s,%s)', (org,status,code,code,symbol,color))
                cur.execute('insert into public.at_status_history values (%s,%s,%s::date-30,1,%s,%s,%s)', (org,status,day,code,symbol,color))
            cur.execute("insert into public.at_months values (%s,%s,'OPEN')", (org,month))

    def claims(user, session):
        return dict(iss=ISSUER,sub=user,session_id=session,aud='authenticated',role='authenticated',is_anonymous=False,iat=epoch-10,exp=epoch+600)

    root_claims, admin_claims, sup_claims = claims(actor,sid), claims(admin,admin_sid), claims(supervisor,supervisor_sid)

    def request(c, emp, status, revision, ticket=None, base=None):
        digest = gateway.digest('attendance-status-v1', status)
        r = dict(protocol='attendance-override-fence-v1' if ticket else 'attendance-fence-v1', action='fence', request_id=str(uuid4()), session_id=c['session_id'], organization_id=org, actor_user_id=c['sub'], employee_id=emp, official_date=day.isoformat(), expected_revision=str(revision), content_digest=digest)
        r['operation_id'] = gateway.digest('attendance-sync-v1',org,emp,r['official_date'],str(revision),digest)
        if ticket:
            r.update(ticket_id=ticket,original_session_id=c['session_id'],status_id=status,base_revision=str(base))
        return r

    import jwt
    from cryptography.hazmat.primitives.asymmetric import ec
    from jwt_verifier import TrustedJwtVerifier
    signing_key = ec.generate_private_key(ec.SECP256R1())
    jwk = p256_jwk(signing_key.public_key(), 'integration')
    verifier = TrustedJwtVerifier(ISSUER, {'keys': [jwk]})

    def settle(r, c, factory=connect, *, key=signing_key, restricted_execution=False):
        token = jwt.encode(c, key, algorithm='ES256', headers={'kid': 'integration'})
        return json.loads(gateway.settle(json.dumps(r).encode(), token, issuer=ISSUER, verify_jwt=verifier, connect=factory, restricted_execution=restricted_execution))

    def rejected(r, c, factory=connect):
        try:
            settle(r,c,factory)
        except gateway.GatewayRejected:
            return
        raise RuntimeError('Unexpected final evidence')

    def fence_count(r):
        return query('select count(*) from at_private.attendance_operation_fences where organization_id=%s and actor_user_id=%s and operation_id=%s', (org,r['actor_user_id'],r['operation_id']))[0]

    def ticket(c, emp):
        return query('select at_private.begin_attendance_edit(%s::uuid,%s::jsonb,%s::text,%s::uuid,%s::date)',(org,json.dumps(c),ISSUER,emp,day))[0]['ticket_id']

    def submit(c, t, status, expected=None):
        args=(org,json.dumps(c),ISSUER,t,status)
        sql='select at_private.submit_attendance_edit(%s::uuid,%s::jsonb,%s::text,%s::uuid,%s::uuid'
        if expected is not None:
            sql+=',%s::bigint'; args+=(expected,)
        return query(sql+')', args)[0]

    # Separate synthetic fence for the limited-login boundary. Do not alter the
    # original normal/override/commit-failure fixtures or their assertions.
    direct_role_boundary(connect,request(root_claims,other,absent,0),
                         root_claims,settle,rejected,fence_count)

    # Ordinary cancellation: actual rollback on deferred COMMIT error, then durable fence.
    normal = request(root_claims,employee,absent,0)
    failing_connection=DeferredCommitFailure(connect())
    rejected(normal,root_claims,lambda:failing_connection)
    check(failing_connection.commit_sqlstate=="23505", "Did not reach deferred unique violation at COMMIT")
    check(fence_count(normal)==0,'Fence leaked through failed COMMIT')
    delayed=ticket(root_claims,employee)
    probe = TransactionPolicyProbe(connect())
    check(settle(normal,root_claims,lambda:probe)['result']=='fenced' and fence_count(normal)==1 and probe.checked,
          'Missing durable normal fence or unverified transaction policy')
    check(settle(normal,root_claims)['result']=='fenced' and fence_count(normal)==1,'Normal replay duplicated fence')
    try:
        submit(root_claims,delayed,absent)
    except Exception as exc:
        check(getattr(exc,'sqlstate',None)=='23514' and 'attendance operation fenced' in str(exc),'Unexpected delayed write error')
    else:
        raise RuntimeError('Delayed normal write accepted')
    # A different operation really commits; settle returns the original receipt.
    check(submit(root_claims,ticket(root_claims,employee),present)['result']=='committed','Normal write failed')
    committed=request(root_claims,employee,present,0)
    proof=settle(committed,root_claims)
    check(proof['result']=='committed' and proof['revision']=='1' and fence_count(committed)==0,'Normal commit proof mismatch')
    # Two roles create real conflict tickets, admin commits one, root fences another.
    admin_ticket=ticket(admin_claims,other); root_ticket=ticket(root_claims,other)
    restricted_root_ticket=ticket(root_claims,other)
    check(submit(sup_claims,ticket(sup_claims,other),present)['result']=='committed','Supervisor write failed')
    check(submit(admin_claims,admin_ticket,absent,1)['result']=='conflict','Admin review missing')
    check(submit(admin_claims,admin_ticket,absent,1)['result']=='committed','Admin override failed')
    committed_override=request(admin_claims,other,absent,1,admin_ticket,0)
    proof=settle(committed_override,admin_claims)
    check(proof['result']=='committed' and proof['revision']=='2' and fence_count(committed_override)==0,'Override commit proof mismatch')
    check(submit(root_claims,root_ticket,present,2)['result']=='conflict','Root review missing')
    cancel=request(root_claims,other,present,2,root_ticket,0)
    rejected(dict(cancel,base_revision='1'),root_claims)
    check(fence_count(cancel)==0,'Wrong base revision leaked fence')
    # A separate live connection holds an incompatible lock; no final evidence allowed.
    with connect() as blocker:
        blocker.execute('lock table public.at_attendance in share row exclusive mode')
        rejected(cancel,root_claims)
        check(fence_count(cancel)==0,'Contended operation leaked fence')
    check(settle(cancel,root_claims)['result']=='fenced' and fence_count(cancel)==1,'Missing durable override fence')
    check(settle(cancel,root_claims)['result']=='fenced' and fence_count(cancel)==1,'Override replay duplicated fence')
    try:
        submit(root_claims,root_ticket,present,2)
    except Exception as exc:
        check(getattr(exc,'sqlstate',None)=='23514' and 'attendance operation fenced' in str(exc),'Unexpected delayed override error')
    else:
        raise RuntimeError('Delayed override accepted')
    check(query('select count(*) from public.at_audit_logs where organization_id=%s',(org,))[0]==3,'Fence changed audit history')
    check(query('select revision from public.at_attendance where organization_id=%s and employee_id=%s and official_date=%s',(org,other,day))[0]==2,'Fence changed attendance')
    # Positive restricted execution, in a separate disposable role fixture.
    from pilot_execution_candidate import candidate_statements, cleanup_statements, LOGIN, EXECUTOR
    from cloud_pilot_plan import screen_pilot_role
    # Negative preflight: the original exact private helper must not drift or
    # gain another caller. All modifications below are rolled back locally.
    for mutation in (
        'alter function at_private.require_session_binding(uuid,uuid) stable',
        'grant execute on function at_private.require_session_binding(uuid,uuid) to authenticated',
    ):
        with connect() as conn:
            conn.execute(mutation)
            try:
                conn.execute(candidate_statements(managed_auth=True)[0])
            except Exception as exc:
                check(getattr(exc,'sqlstate',None)=='42501', 'Unexpected managed preflight error')
                conn.rollback()
            else:
                conn.rollback()
                raise RuntimeError('Managed Auth preflight accepted helper drift')
    with connect() as conn:
        for statement in candidate_statements(managed_auth=True):
            conn.execute(statement)
    try:
        # Simulate a named role introduced by hosted default ACLs and reject
        # excess effective grants. Each mutation is isolated and rolled back.
        for mutation, expected in (
            ('grant usage on schema at_pilot_exec to pilot_acl_probe', 'pilot schema ACL boundary rejected'),
            ('grant create on schema at_pilot_exec to '+LOGIN, 'pilot schema ACL boundary rejected'),
            ('grant usage on schema at_pilot_exec to '+LOGIN+' with grant option', 'pilot schema ACL boundary rejected'),
            ('grant execute on function at_pilot_exec.fence_normal(uuid,jsonb,text,uuid,date,bigint,text,text) to pilot_acl_probe', 'pilot wrapper ACL boundary rejected'),
            ('grant execute on function at_pilot_exec.fence_override(uuid,jsonb,text,uuid,uuid,uuid,date,uuid,bigint,text,bigint) to '+LOGIN+' with grant option', 'pilot wrapper ACL boundary rejected'),
        ):
            with connect() as conn:
                conn.execute('create role pilot_acl_probe nologin')
                conn.execute(mutation)
                try:
                    conn.execute(candidate_statements(managed_auth=True)[-1])
                except Exception as exc:
                    check(getattr(exc,'sqlstate',None)=='42501' and expected in str(exc),
                          'Unexpected managed ACL postflight error')
                    conn.rollback()
                else:
                    conn.rollback()
                    raise RuntimeError('Managed postflight accepted excessive ACL')
        with connect() as conn:
            conn.execute(candidate_statements(managed_auth=True)[-1])
        print('PASS: managed gateway rejects excess schema and wrapper ACLs',flush=True)
        def limited():
            return connect(LOGIN)
        def scoped_settle(r,c):
            return settle(r,c,limited,restricted_execution=True)
        def scoped_rejected(r,c):
            try:
                scoped_settle(r,c)
            except gateway.GatewayRejected:
                return
            raise RuntimeError('Restricted gateway accepted rejected request')
        def sql_denied(sql):
            with limited() as conn:
                try:
                    conn.execute(sql)
                except Exception as exc:
                    check(getattr(exc,'sqlstate',None)=='42501','Unexpected restricted SQL error')
                    conn.rollback()
                else:
                    raise RuntimeError('Restricted login escaped execution boundary')
        with limited() as conn, conn.cursor() as cur:
            screen_pilot_role(cur)
            cur.execute("select pg_catalog.pg_has_role(current_user,%s,'MEMBER')",(EXECUTOR,))
            check(cur.fetchone()==(False,),'Login is member of executor')
        # The baseline is intentionally derived ONLY inside this disposable fixture.
        # A hosted startup must use independently reviewed external evidence.
        from pilot_privilege_inventory import inventory_pilot_privileges
        from pilot_catalog_review import inventory_catalog
        from pilot_startup_review import StartupApproval, SCHEMAS, review_connection
        from cloud_pilot_plan import PilotConfigRejected
        with limited() as conn:
            privileges=inventory_pilot_privileges(conn)
            catalog=inventory_catalog(conn,schemas=SCHEMAS)
        approval=StartupApproval('x'*20,privileges,catalog.sha256)
        review_connection(limited,approval=approval,project_ref='x'*20)
        with connect() as conn:
            conn.execute('grant select on public.at_organizations to altamam_fence_gateway')
        try:
            try:
                review_connection(limited,approval=approval,project_ref='x'*20)
            except PilotConfigRejected:
                pass
            else:
                raise RuntimeError('Startup review accepted unexpected table grant')
        finally:
            with connect() as conn:
                conn.execute('revoke select on public.at_organizations from altamam_fence_gateway')
        review_connection(limited,approval=approval,project_ref='x'*20)
        print('PASS: combined startup review rejects unexpected actual grant',flush=True)
        sql_denied('set role altamam_fence_executor')
        sql_denied('select id from auth.users')
        sql_denied('select id from auth.sessions')
        with connect() as conn:
            for principal in (LOGIN, EXECUTOR):
                for relation in ('auth.users', 'auth.sessions'):
                    row = conn.execute(
                        "select has_schema_privilege(%s,'auth','USAGE'), "
                        "has_table_privilege(%s,%s,'SELECT'), has_table_privilege(%s,%s,'UPDATE')",
                        (principal, principal, relation, principal, relation)).fetchone()
                    check(row == (False, False, False), 'Managed Auth privileges escaped boundary')
            row = conn.execute(
                "select prosecdef,has_function_privilege(%s,oid,'EXECUTE'),"
                "has_function_privilege(%s,oid,'EXECUTE') from pg_proc "
                "where oid='at_private.require_session_binding(uuid,uuid)'::regprocedure",
                (LOGIN, EXECUTOR)).fetchone()
            check(row == (True, False, True), 'Managed helper execution boundary mismatch')
        print('PASS: managed Auth lock helper without direct Auth privileges',flush=True)
        sql_denied('select * from at_private.attendance_edit_tickets')
        sql_denied('select * from at_private.attendance_operation_fences')
        sql_denied('update public.at_organizations set name=name where false')
        # Reserve the other employee's absent/revision-2 operation for the
        # new restricted override; use a distinct ordinary fence fixture.
        fresh=request(root_claims,employee,present,1)
        check(fence_count(fresh)==0,'Restricted normal fixture already processed')
        with connect() as blocker:
            blocker.execute('select id from auth.sessions where id=%s for update', (root_claims['session_id'],))
            scoped_rejected(fresh,root_claims)
            check(fence_count(fresh)==0,'Auth session lock contention leaked fence')
        print('PASS: managed Auth row lock contention fails closed',flush=True)
        check(scoped_settle(fresh,root_claims)['result']=='fenced' and fence_count(fresh)==1,
              'Restricted normal fence did not commit')
        check(scoped_settle(fresh,root_claims)['result']=='fenced' and fence_count(fresh)==1,
              'Restricted normal replay changed evidence')
        check(scoped_settle(committed,root_claims)['result']=='committed',
              'Restricted normal receipt unavailable')
        check(scoped_settle(committed_override,admin_claims)['revision']=='2',
              'Restricted override receipt unavailable')
        check(scoped_settle(cancel,root_claims)['result']=='fenced' and fence_count(cancel)==1,
              'Restricted override replay unavailable')
        scoped_rejected(dict(cancel,base_revision='1'),root_claims)
        check(fence_count(cancel)==1,'Wrong base changed durable evidence')
        # New override: distinct reviewed ticket and operation, never fenced
        # by the owner path. The prior owner-only override tests remain intact.
        review=submit(root_claims,restricted_root_ticket,absent)
        check(review['result']=='conflict' and review['revision']==2 and review['can_override'] is True,
              'Restricted fresh override review missing')
        new_override=request(root_claims,other,absent,2,restricted_root_ticket,0)
        check(fence_count(new_override)==0,'Fresh restricted override already processed')
        # Base validation is inside the wrapper AFTER the tentative insert.
        # Rejection must roll back that insert, not merely hide its response.
        scoped_rejected(dict(new_override,base_revision='1'),root_claims)
        check(fence_count(new_override)==0,'Wrong base leaked a restricted override fence')
        wrong_actor=request(admin_claims,other,absent,2,restricted_root_ticket,0)
        wrong_actor['original_session_id']=root_claims['session_id']
        scoped_rejected(wrong_actor,admin_claims)
        check(fence_count(wrong_actor)==0 and fence_count(new_override)==0,
              'Foreign actor leaked restricted override evidence')
        with connect() as blocker:
            blocker.execute('lock table public.at_attendance in share row exclusive mode')
            scoped_rejected(new_override,root_claims)
            check(fence_count(new_override)==0,'Contended restricted override leaked fence')
        failure=DeferredCommitFailure(limited())
        try:
            settle(new_override,root_claims,lambda:failure,restricted_execution=True)
        except gateway.GatewayRejected:
            check(failure.commit_sqlstate=='23505',
                  'Restricted override did not reach deferred commit violation')
        else:
            raise RuntimeError('Restricted override emitted evidence after failed commit')
        check(fence_count(new_override)==0,'Restricted override survived failed COMMIT')
        check(scoped_settle(new_override,root_claims)['result']=='fenced' and fence_count(new_override)==1,
              'Fresh restricted override did not durably commit')
        check(scoped_settle(new_override,root_claims)['result']=='fenced' and fence_count(new_override)==1,
              'Fresh restricted override replay duplicated fence')
        try:
            submit(root_claims,restricted_root_ticket,absent,2)
        except Exception as exc:
            check(getattr(exc,'sqlstate',None)=='23514' and 'attendance operation fenced' in str(exc),
                  'Unexpected delayed restricted override error')
        else:
            raise RuntimeError('Delayed restricted override accepted')
        check(query('select revision from public.at_attendance where organization_id=%s and employee_id=%s and official_date=%s',(org,other,day))[0]==2,
              'Restricted override changed attendance')
        # Exercise the composed service (real verifier, journal and DB), not
        # only the reference gateway. JWKS transport alone is a local fixture.
        from tempfile import TemporaryDirectory
        from unittest.mock import patch
        from fence_service import FenceService
        from revocation_journal import RevocationJournal
        service_issuer='https://'+'x'*20+'.supabase.co/auth/v1'
        with TemporaryDirectory() as state:
            journal=Path(state)/'revoked.txt'
            RevocationJournal.initialize(journal,service_issuer)
            service=FenceService(service_issuer,connect=limited,
                                 revocation_path=journal,restricted_execution=True)
            def service_settle(r,c,key=signing_key):
                token=jwt.encode(dict(c,iss=service_issuer),key,algorithm='ES256',
                                 headers={'kid':'integration'})
                return json.loads(service.settle(json.dumps(r).encode(),token))
            try:
                with patch('jwks_https.HttpsJwksSource.__call__',
                           return_value=json.dumps({'keys':[jwk]}).encode()) as fetch:
                    service.refresh_keys()
                    fetch.assert_called_once_with(service_issuer+'/.well-known/jwks.json')
                    check(service_settle(fresh,root_claims)['result']=='fenced' and fence_count(fresh)==1,
                          'Restricted service normal replay failed')
                    check(service_settle(new_override,root_claims)['result']=='fenced' and fence_count(new_override)==1,
                          'Restricted service override replay failed')
                    check(service_settle(committed_override,admin_claims)['revision']=='2',
                          'Restricted service committed receipt failed')
                    for r,c,key in ((dict(new_override,base_revision='1'),root_claims,signing_key),
                                    (fresh,root_claims,ec.generate_private_key(ec.SECP256R1()))):
                        try:
                            service_settle(r,c,key)
                        except gateway.GatewayRejected:
                            pass
                        else:
                            raise RuntimeError('Restricted service accepted invalid evidence')
                    check(fence_count(new_override)==1 and fence_count(fresh)==1,
                          'Rejected service request changed durable evidence')
                    fetch.assert_called_once()
            finally:
                service.close()
        print('PASS: composed restricted service with signed JWT and real PostgreSQL',flush=True)
        scoped_rejected(request(sup_claims,employee,absent,1),sup_claims)
        check(query('select count(*) from public.at_audit_logs where organization_id=%s',(org,))[0]==3,
              'Restricted gateway modified attendance audit')
        from pilot_edit_execution_candidate import extension_statements, extension_cleanup, DEPENDENCIES as EDIT_DEPENDENCIES
        from attendance_edit_gateway_integration import run as run_edit_gateway
        fresh_edit_employee = str(uuid4())
        with connect() as conn:
            conn.execute('insert into public.at_employees(organization_id,id,employee_code,full_name,rank,shift_id,joined_date) values (%s,%s,%s,%s,%s,%s,%s::date-30)',
                         (org,fresh_edit_employee,'EDIT-LIMITED','test employee','test',shift,day))
            conn.execute('insert into public.at_employee_history values (%s,%s,%s::date-30,1,%s,%s,%s,%s)',
                         (org,fresh_edit_employee,day,'EDIT-LIMITED','test employee','test',shift))
            # Resolve every exact routine signature in the real schema before
            # applying the extension; no guessed overloads or partial grants.
            for signature in EDIT_DEPENDENCIES:
                check(conn.execute('select to_regprocedure(%s) is not null', (signature,)).fetchone()==(True,),
                      'Missing edit dependency: '+signature)
            for statement in extension_statements():
                conn.execute(statement)
        try:
            sql_denied('set role altamam_fence_executor')
            sql_denied('update public.at_attendance set revision=revision where false')
            sql_denied('select * from at_private.attendance_edit_tickets')
            sql_denied('select * from at_private.attendance_receipts')
            sql_denied('delete from public.at_attendance where false')
            sql_denied('select id from auth.users')
            run_edit_gateway(connect, issuer=ISSUER, verifier=verifier,
                sign=lambda c: jwt.encode(c, signing_key, algorithm='ES256', headers={'kid':'integration'}),
                root_claims=root_claims, admin_claims=admin_claims, org=org, employee=fresh_edit_employee,
                day=day, present=present, absent=absent, check=check, deferred_failure=DeferredCommitFailure,
                execution_connect=limited)
            # Exercise the actual service/host/HTTP composition using signed
            # disposable JWTs and the same restricted database entry points.
            from attendance_edit_http import EditTestService, EditTestHost, PATH as EDIT_PATH
            from attendance_edit_gateway import EditUnconfirmed
            with TemporaryDirectory() as edit_state:
                edit_journal=Path(edit_state)/'revoked.txt'
                RevocationJournal.initialize(edit_journal,service_issuer)
                edit_service=EditTestService(service_issuer,connect=limited,revocation_path=edit_journal)
                edit_host=EditTestHost(edit_service,workers=1,response_timeout_ms=10000)
                try:
                    with patch('jwks_https.HttpsJwksSource.__call__',
                               return_value=json.dumps({'keys':[jwk]}).encode()):
                        edit_service.refresh_keys()
                    # An independent fresh row preserves the original test evidence.
                    edit_http_employee=str(uuid4())
                    with connect() as conn:
                        conn.execute('insert into public.at_employees(organization_id,id,employee_code,full_name,rank,shift_id,joined_date) values (%s,%s,%s,%s,%s,%s,%s::date-30)',
                                     (org,edit_http_employee,'EDIT-HTTP','test employee','test',shift,day))
                        conn.execute('insert into public.at_employee_history values (%s,%s,%s::date-30,1,%s,%s,%s,%s)',
                                     (org,edit_http_employee,day,'EDIT-HTTP','test employee','test',shift))
                    def http_call(req,c):
                        raw=json.dumps(req).encode('ascii')
                        token=jwt.encode(dict(c,iss=service_issuer),signing_key,algorithm='ES256',headers={'kid':'integration'})
                        response=edit_host.request(method='POST',target=EDIT_PATH,body=raw,
                            headers=(('Content-Type','application/json'),('Content-Length',str(len(raw))),
                                     ('Authorization','Bearer '+token)))
                        if response.status!=200:
                            raise EditUnconfirmed('attendance edit outcome unconfirmed')
                        return json.loads(response.body)
                    from attendance_receipt_http import ReceiptTestService, ReceiptTestHost, PATH as RECEIPT_PATH
                    from attendance_receipt_gateway import ReceiptUnconfirmed
                    receipt_journal=Path(edit_state)/'receipt-revoked.txt'
                    RevocationJournal.initialize(receipt_journal,service_issuer)
                    receipt_service=ReceiptTestService(service_issuer,connect=limited,revocation_path=receipt_journal)
                    receipt_host=ReceiptTestHost(receipt_service,workers=1,response_timeout_ms=10000)
                    try:
                        with patch('jwks_https.HttpsJwksSource.__call__',
                                   return_value=json.dumps({'keys':[jwk]}).encode()):
                            receipt_service.refresh_keys()
                        def receipt_http_call(req,c):
                            raw=json.dumps(req).encode('ascii')
                            token=jwt.encode(dict(c,iss=service_issuer),signing_key,algorithm='ES256',headers={'kid':'integration'})
                            response=receipt_host.request(method='POST',target=RECEIPT_PATH,body=raw,
                                headers=(('Content-Type','application/json'),('Content-Length',str(len(raw))),
                                         ('Authorization','Bearer '+token)))
                            if response.status!=200:
                                raise ReceiptUnconfirmed('attendance receipt outcome unconfirmed')
                            return json.loads(response.body)
                        run_edit_gateway(connect,issuer=ISSUER,verifier=verifier,
                            sign=lambda c:jwt.encode(c,signing_key,algorithm='ES256',headers={'kid':'integration'}),
                            root_claims=root_claims,admin_claims=admin_claims,org=org,employee=edit_http_employee,
                            day=day,present=present,absent=absent,check=check,deferred_failure=DeferredCommitFailure,
                            execution_connect=limited,http_call=http_call,receipt_http_call=receipt_http_call)
                        print('PASS: composed restricted receipt HTTP service with real PostgreSQL',flush=True)
                    finally:
                        check(receipt_host.drain(timeout_ms=10000),'Receipt host did not drain')
                        receipt_service.close()
                    print('PASS: composed restricted edit HTTP service with real PostgreSQL',flush=True)
                finally:
                    check(edit_host.drain(timeout_ms=10000),'Edit host did not drain')
                    edit_service.close()
        finally:
            with connect() as conn:
                for statement in extension_cleanup():
                    conn.execute(statement)
        # Reuse the pre-extension approval; fixture data alone does not change it.
        review_connection(limited,approval=approval,project_ref='x'*20)
        print('PASS: original fence-only approval restored after edit fixture',flush=True)
    finally:
        with connect() as conn:
            for statement in cleanup_statements(managed_auth=True):
                conn.execute(statement)
            row = conn.execute("select prosecdef from pg_proc where oid='at_private.require_session_binding(uuid,uuid)'::regprocedure").fetchone()
            check(row == (False,), 'Managed Auth cleanup failed to restore original helper')
    print('PASS: restricted login normal fence, committed receipts, override replay and direct SQL denial',flush=True)
    # Real normal edit adapter uses a new employee, independent of all prior
    # fence/override fixtures. No hosted DSN or role provisioning is involved.
    from attendance_edit_gateway_integration import run as run_edit_gateway
    fresh_employee = str(uuid4())
    with connect() as conn:
        conn.execute('insert into public.at_employees(organization_id,id,employee_code,full_name,rank,shift_id,joined_date) values (%s,%s,%s,%s,%s,%s,%s::date-30)',
                     (org,fresh_employee,'EDIT-NEW','test employee','test',shift,day))
        conn.execute('insert into public.at_employee_history values (%s,%s,%s::date-30,1,%s,%s,%s,%s)',
                     (org,fresh_employee,day,'EDIT-NEW','test employee','test',shift))
    run_edit_gateway(connect, issuer=ISSUER, verifier=verifier,
        sign=lambda c: jwt.encode(c, signing_key, algorithm='ES256', headers={'kid':'integration'}),
        root_claims=root_claims, admin_claims=admin_claims, org=org, employee=fresh_employee,
        day=day, present=present, absent=absent, check=check, deferred_failure=DeferredCommitFailure)

    # Valid signature is necessary but never sufficient: the database must
    # reject stale membership/session and out-of-scope requests despite metadata.
    blocked = request(sup_claims, employee, absent, 1)
    rejected(blocked, dict(sup_claims, user_metadata={'role':'super_admin'}, app_metadata={'role':'super_admin'}))
    check(fence_count(blocked)==0, 'Out-of-scope JWT leaked fence')
    disabled = request(admin_claims, employee, absent, 1)
    query('update public.at_memberships set active=false where organization_id=%s and user_id=%s returning user_id', (org,admin))
    rejected(disabled, admin_claims)
    check(fence_count(disabled)==0, 'Disabled membership leaked fence')
    revoked = request(root_claims, employee, absent, 1)
    query('delete from auth.sessions where id=%s returning id', (sid,))
    rejected(revoked, root_claims)
    check(fence_count(revoked)==0, 'Revoked live session leaked fence')
    calls = []
    try:
        settle(normal, root_claims, lambda:calls.append(True), key=ec.generate_private_key(ec.SECP256R1()))
    except gateway.GatewayRejected:
        check(not calls, 'Invalid signature opened database connection')
    else:
        raise RuntimeError('Invalid signature accepted')
    print('PASS: transaction-local durability and timeout policy',flush=True)
    print('PASS: signed JWT gateway and live role/session denial',flush=True)
    print('PASS: real gateway normal/override, commit failure, rollback, contention and replay',flush=True)


def pilot_role_screen(connect, connect_candidate):
    from cloud_pilot_plan import screen_pilot_role, PilotConfigRejected

    def reject(conn):
        with conn.cursor() as cursor:
            try:
                screen_pilot_role(cursor)
            except PilotConfigRejected:
                return
            raise RuntimeError('Unsafe pilot login accepted')

    with connect() as conn:
        conn.execute('create role altamam_fence_gateway login noinherit')
    try:
        with connect_candidate() as conn, conn.cursor() as cursor:
            screen_pilot_role(cursor)
        with connect() as conn:
            reject(conn)  # privileged owner cannot substitute for the pilot login
            conn.execute('set local role altamam_fence_gateway')
            reject(conn)  # SET ROLE is not a direct pilot login
        for grant, revoke in (
            ('alter role altamam_fence_gateway bypassrls', 'alter role altamam_fence_gateway nobypassrls'),
            ('alter role altamam_fence_gateway createrole', 'alter role altamam_fence_gateway nocreaterole'),
            ('grant authenticated to altamam_fence_gateway', 'revoke authenticated from altamam_fence_gateway'),
            ('grant create on schema public to altamam_fence_gateway', 'revoke create on schema public from altamam_fence_gateway'),
            ('create schema pilot_owned authorization altamam_fence_gateway', 'drop schema pilot_owned'),
        ):
            with connect() as conn:
                conn.execute(grant)
            try:
                with connect_candidate() as conn:
                    reject(conn)
            finally:
                with connect() as conn:
                    conn.execute(revoke)
    finally:
        with connect() as conn:
            conn.execute('drop role altamam_fence_gateway')
    print('PASS: pilot role direct login and privilege screening', flush=True)


def pilot_privilege_inventory(connect, connect_candidate):
    from pilot_privilege_inventory import inventory_pilot_privileges
    from pilot_privilege_review import compare_privileges

    # All changes below are fixtures in the mandatory disposable test cluster.
    # No real Supabase project or remote DSN can enter this function.
    with connect() as conn:
        conn.execute('create role altamam_fence_gateway login noinherit')
        conn.execute('create schema pilot_acl_probe')
        conn.execute('create table pilot_acl_probe.fixture(id int, secret text)')
        conn.execute('create sequence pilot_acl_probe.seq')
        conn.execute("create function pilot_acl_probe.probe() returns int language sql as 'select 1'")
        conn.execute('grant usage on schema pilot_acl_probe to altamam_fence_gateway')
        conn.execute('grant select(id) on pilot_acl_probe.fixture to altamam_fence_gateway')
        conn.execute('grant insert on pilot_acl_probe.fixture to altamam_fence_gateway with grant option')
        conn.execute('grant usage on sequence pilot_acl_probe.seq to altamam_fence_gateway')
        conn.execute('grant execute on function pilot_acl_probe.probe() to public')
    try:
        with connect_candidate() as conn:
            rows = set(inventory_pilot_privileges(conn))
        expected = {
            ('schema','pilot_acl_probe','pilot_acl_probe','','USAGE',False),
            ('column','pilot_acl_probe','fixture','id','SELECT',False),
            ('relation','pilot_acl_probe','fixture','','INSERT',True),
            ('sequence','pilot_acl_probe','seq','','USAGE',False),
            ('routine','pilot_acl_probe','probe','','EXECUTE',False),
        }
        check(expected <= rows,'Effective grant inventory lost explicit/PUBLIC privileges')
        # Exact review of the deliberately isolated fixture namespace only.
        # The full project/host baseline must be independently reviewed.
        approved = (
            ('schema','pilot_acl_probe','pilot_acl_probe','','USAGE',False),
            ('column','pilot_acl_probe','fixture','id','SELECT',False),
            ('relation','pilot_acl_probe','fixture','','INSERT',False),
            ('column','pilot_acl_probe','fixture','id','INSERT',False),
            ('column','pilot_acl_probe','fixture','secret','INSERT',False),
            ('sequence','pilot_acl_probe','seq','','USAGE',False),
            ('routine','pilot_acl_probe','probe','','EXECUTE',False),
        )
        scoped = lambda data: tuple(row for row in data if row[1]=='pilot_acl_probe')
        report = compare_privileges(scoped(rows),approved=approved)
        check(not report.matches and
              ('relation','pilot_acl_probe','fixture','','INSERT',True) in report.prohibited,
              'Grant option was accepted by exact review')
        with connect() as conn:
            conn.execute('revoke grant option for insert on pilot_acl_probe.fixture from altamam_fence_gateway')
        with connect_candidate() as conn:
            narrowed=set(inventory_pilot_privileges(conn))
        check(compare_privileges(scoped(narrowed),approved=approved).matches,
              'Reviewed fixture grants did not match exactly')
        with connect() as conn:
            version=int(conn.execute('show server_version_num').fetchone()[0])
            if version>=170000:
                conn.execute('grant maintain on pilot_acl_probe.fixture to altamam_fence_gateway')
        if version>=170000:
            with connect_candidate() as conn:
                widened=set(inventory_pilot_privileges(conn))
            report=compare_privileges(scoped(widened),approved=approved)
            check(not report.matches and
                  ('relation','pilot_acl_probe','fixture','','MAINTAIN',False) in report.prohibited,
                  'PostgreSQL 17 MAINTAIN was not rejected')
            with connect() as conn:
                conn.execute('revoke maintain on pilot_acl_probe.fixture from altamam_fence_gateway')
        check(('relation','pilot_acl_probe','fixture','','SELECT',False) not in rows and
              ('column','pilot_acl_probe','fixture','secret','SELECT',False) not in rows,
              'Column SELECT incorrectly widened to whole table')
        with connect() as conn:
            conn.execute('revoke execute on function pilot_acl_probe.probe() from public')
        with connect_candidate() as conn:
            rows = set(inventory_pilot_privileges(conn))
        check(('routine','pilot_acl_probe','probe','','EXECUTE',False) not in rows,
              'Revoked PUBLIC execute still reported')
        report=compare_privileges(scoped(rows),approved=approved)
        check(not report.matches and
              ('routine','pilot_acl_probe','probe','','EXECUTE',False) in report.missing,
              'Missing required execution privilege was accepted')
    finally:
        with connect() as conn:
            conn.execute('drop schema pilot_acl_probe cascade')
            conn.execute('drop role altamam_fence_gateway')
    print('PASS: effective pilot catalog privileges, column scope, grant option and PUBLIC revoke',flush=True)


def pilot_catalog_drift(connect, connect_candidate):
    from pilot_catalog_review import inventory_catalog, verify_reviewed_catalog
    from cloud_pilot_plan import PilotConfigRejected

    schemas=('pilot_catalog_probe',)
    with connect() as conn:
        conn.execute('create role altamam_fence_gateway login noinherit')
        conn.execute('create schema pilot_catalog_probe')
        conn.execute('create table pilot_catalog_probe.fixture(id int)')
        conn.execute('alter table pilot_catalog_probe.fixture enable row level security')
        conn.execute('create policy fixture_read on pilot_catalog_probe.fixture for select to altamam_fence_gateway using (id=1)')
        conn.execute("create function pilot_catalog_probe.probe() returns int language sql security invoker set search_path='' as 'select 1'")
    try:
        with connect_candidate() as conn:
            baseline=inventory_catalog(conn,schemas=schemas)
        # Fixture baseline only; never auto-approve a hosted catalog.
        with connect_candidate() as conn:
            check(verify_reviewed_catalog(conn,approved_sha256=baseline.sha256,schemas=schemas)==baseline,
                  'Unchanged catalog did not match')
        for change,restore in (
            ('alter table pilot_catalog_probe.fixture disable row level security',
             'alter table pilot_catalog_probe.fixture enable row level security'),
            ('alter policy fixture_read on pilot_catalog_probe.fixture using (true)',
             'alter policy fixture_read on pilot_catalog_probe.fixture using (id=1)'),
            ('alter function pilot_catalog_probe.probe() security definer',
             'alter function pilot_catalog_probe.probe() security invoker'),
            ("create or replace function pilot_catalog_probe.probe() returns int language sql security invoker set search_path='' as 'select 2'",
             "create or replace function pilot_catalog_probe.probe() returns int language sql security invoker set search_path='' as 'select 1'"),
        ):
            with connect() as conn:
                conn.execute(change)
            try:
                with connect_candidate() as conn:
                    try:
                        verify_reviewed_catalog(conn,approved_sha256=baseline.sha256,schemas=schemas)
                    except PilotConfigRejected:
                        pass
                    else:
                        raise RuntimeError('Changed catalog was accepted')
            finally:
                with connect() as conn:
                    conn.execute(restore)
            with connect_candidate() as conn:
                check(inventory_catalog(conn,schemas=schemas)==baseline,'Restored catalog mismatch')
    finally:
        with connect() as conn:
            conn.execute('drop schema pilot_catalog_probe cascade')
            conn.execute('drop role altamam_fence_gateway')
    print('PASS: RLS policy and routine catalog drift detection',flush=True)




def main():
    check(len(sys.argv)==2 and os.geteuid()!=0,'Use isolated unprivileged runner')
    socket=private_socket(sys.argv[1])
    check(not any(k.upper().startswith('PG') for k in os.environ),'Unexpected PostgreSQL environment')
    import psycopg
    def connect(user='altamam_test'):
        return psycopg.connect(host=str(socket),port=55439,dbname='postgres',user=user,connect_timeout=5,options='-c statement_timeout=15000 -c lock_timeout=5000',autocommit=False)
    pilot_role_screen(connect, lambda: connect('altamam_fence_gateway'))
    pilot_privilege_inventory(connect, lambda: connect('altamam_fence_gateway'))
    pilot_catalog_drift(connect, lambda: connect('altamam_fence_gateway'))
    managed_creator_rehearsal(connect)
    integration(connect)


if __name__=='__main__':
    main()
