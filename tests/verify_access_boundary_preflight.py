"""Source/runner tests; not execution of PostgreSQL catalog queries."""
from pathlib import Path
import hashlib
import re
import subprocess
import unittest
from unittest.mock import Mock, patch
import run_cloud_sql_checks as gate

ROOT = Path(__file__).resolve().parents[1]
SQL = (ROOT/'tests/access_boundary_preflight.sql').read_text()
DDL = '\n'.join(p.read_text() for p in (ROOT/'server').glob('schema*.sql'))


def manifest(columns):
    return re.search(r'with expected\('+columns+r'\) as \(values\s+(.*?)\n    \)',SQL,re.S).group(1)


class AccessBoundaryPreflight(unittest.TestCase):
    def test_table_policy_and_routine_manifest(self):
        tables = set(re.findall(r"\('([^']+)'\)",manifest('rel')))
        self.assertEqual(tables,set(re.findall(r'^create table (\w+\.\w+) \(',DDL,re.M)))
        self.assertEqual(len(tables),42)
        policies=set(re.findall(r"\('([^']+)','([^']+)',(true|false)\)",manifest('rel,policy_name,permissive')))
        self.assertEqual(policies,{(t,n,'false' if r else 'true') for n,t,r in re.findall(r'^create policy (\w+) on (\w+\.\w+)( as restrictive)? for select to authenticated',DDL,re.M)})
        self.assertEqual(len(policies),34)
        self.assertEqual(gate.EXPECTED_POLICY_COUNT,len(policies))
        functions=set(re.findall(r"\('([^']+)'\)",manifest('routine')))
        self.assertEqual(functions,set(re.findall(r'^create function (\w+\.\w+)\(',DDL,re.M)))
        self.assertEqual(len(functions),35)

    def test_exposed_helper_bodies_and_allowlist(self):
        hooks=re.findall(r"\('([^']+)','([^']+)','([0-9a-f]+)'\)",manifest('signature,role_name,body_md5'))
        self.assertEqual({(sig,role) for sig,role,_ in hooks},set(re.findall(r'^grant execute on function (\S+) to (\w+);',DDL,re.M)))
        self.assertEqual(len(hooks),2)
        for sig,role,digest in hooks:
            body=re.search(r'^create function '+re.escape(sig.split('(')[0])+r'\(.*?as \$\$(.*?)\$\$;',DDL,re.M|re.S)[1]
            self.assertEqual(hashlib.md5(body.encode()).hexdigest(),digest)
        for part in ('p.prosecdef',"p.provolatile='s'",'md5(p.prosrc)=e.body_md5',"p.prokind='f'",'p.proconfig in'):
            self.assertIn(part,SQL)

    def test_catalog_guards_and_read_only_contract(self):
        for part in ('repeatable read read only','set local search_path = pg_catalog','set local row_security = off',
                     'full join actual a using(rel,policy_name)',"a.polcmd<>'r'",'a.polroles is distinct from array[auth_oid]',
                     'a.polpermissive is distinct from e.permissive','or not a.has_qual or a.has_check',
                     'has_any_column_privilege','SELECT WITH GRANT OPTION','EXECUTE WITH GRANT OPTION',
                     'has_sequence_privilege','has_schema_privilege','pg_auth_members m where m.member=r.oid',
                     'r.rolbypassrls','or bad_functions<>0 or bad_function_acl<>0 or bad_hooks<>0 or bad_sequences<>0',
                     'rollback;'):
            self.assertIn(part,SQL)
        self.assertNotRegex(SQL,r'(?im)^\s*(grant|revoke|alter|create|drop|insert|update|delete)\s')
        self.assertIn('check_access_boundary(sql)',(ROOT/'tests/run_cloud_sql_checks.py').read_text())

    def test_runner_rejects_drift_and_restores(self):
        state={'checks':0,'mutated':False,'rejected':0}
        def simulate(*args,**kwargs):
            if '-f' in args:
                state['checks']+=1
                if state['mutated']:
                    state['rejected']+=1
                    raise subprocess.CalledProcessError(3,args,stderr='access boundary preflight: target mismatch')
                return subprocess.CompletedProcess(args,0,stderr='PASS: isolated access boundary shape only')
            state['mutated']=not state['mutated']
            return subprocess.CompletedProcess(args,0)
        with patch('builtins.print'):
            gate.check_access_boundary(Mock(side_effect=simulate))
        self.assertEqual(state,{'checks':27,'mutated':False,'rejected':13})

    def test_runner_rejects_unexpected_success_and_unrelated_errors(self):
        sql=Mock(return_value=subprocess.CompletedProcess([],0,stderr='PASS: isolated access boundary shape only'))
        with self.assertRaisesRegex(RuntimeError,'Unexpected access boundary'):
            gate.check_access_boundary(sql)
        self.assertIn('drop policy at_probe_open',sql.call_args.kwargs['input'])
        err=subprocess.CalledProcessError(3,[],stderr='syntax error')
        with self.assertRaises(subprocess.CalledProcessError):
            gate.check_access_boundary(Mock(side_effect=err))

    def test_all_final_routine_definitions_match_source(self):
        source = '\n'.join((ROOT/'server'/f'schema{suffix}.sql').read_text() for suffix in gate.SUFFIXES)
        actual = {}
        for match in re.finditer(r'^create (?:or replace )?function (\w+\.\w+)\((.*?)\)\s+returns (\S+)\s+language (\w+)(.*?)\bas \$\$(.*?)\$\$;', source, re.M | re.S):
            name,args,ret,lang,attrs,body = match.groups()
            params = [param.strip().split() for param in args.split(',') if param.strip()]
            signature = name+'('+','.join(param[1] for param in params)+')'
            actual[signature] = (ret,lang,'i' if 'immutable' in attrs else 's' if 'stable' in attrs else 'v',
                str('security definer' in attrs).lower(),str('strict' in attrs).lower(),
                str(sum('default' in param for param in params)),','.join(param[0] for param in params),
                hashlib.md5(body.encode()).hexdigest())
        manifest_rows = re.findall(r"\('([^']+)','([^']+)','([^']+)','([isv])',(true|false),(true|false),(\d+),'([^']*)','([0-9a-f]{32})'\)",
            manifest('signature,return_type,lang,vol,definer,is_strict,defaults,arg_names,body_md5'))
        self.assertEqual(len(manifest_rows),35)
        self.assertEqual({row[0]:row[1:] for row in manifest_rows},actual)
        for part in ('p.oid=to_regprocedure(e.signature)', 'p.prorettype=to_regtype(e.return_type)',
                     'p.prosecdef=e.definer','p.proisstrict=e.is_strict','p.pronargdefaults=e.defaults',
                     'p.proargnames','not p.proretset','not p.proleakproof',"p.proparallel='u'",'p.provariadic=0',
                     'p.proargmodes is null','p.proallargtypes is null','or bad_definitions<>0 or bad_ownership<>0 then'):
            self.assertIn(part,SQL)
        # The final tombstone must be used, not the historical dispatch writer.
        self.assertIn('ordinary attendance requires an edit ticket',source)
        self.assertEqual(actual['at_private.dispatch_attendance(uuid,jsonb,text,uuid,date,uuid,bigint,text)'][-1],
            hashlib.md5(re.search(r'create or replace function at_private.dispatch_attendance.*?as \$\$(.*?)\$\$;',source,re.S)[1].encode()).hexdigest())

    def test_policy_snapshot_read_only_and_canonical(self):
        query=(ROOT/'tests/policy_predicate_fingerprint.sql').read_text()
        for token in ('repeatable read read only','set local search_path = pg_catalog',
                      'pg_get_expr(p.polqual,p.polrelid,false)','pg_get_expr(p.polwithcheck,p.polrelid,false)',
                      'jsonb_build_array','jsonb_agg','collate "C"','rollback;'):
            self.assertIn(token,query)
        self.assertNotRegex(query,r'(?im)^\s*(grant|revoke|alter|create|drop|insert|update|delete)\s')
        runner=(ROOT/'tests/run_cloud_sql_checks.py').read_text()
        self.assertLess(runner.index('trusted_policy_fingerprint = policy_fingerprint(sql)'),runner.index("if suffix != '_session_dispatch':"))
        self.assertIn('check_policy_predicates(sql, trusted_policy_fingerprint, schema_dir)',runner)

    def test_policy_fingerprint_rejects_invalid_count_or_output(self):
        good='34|'+'a'*32
        def result(value):
            return Mock(return_value=subprocess.CompletedProcess([],0,stdout=value+'\n'))
        self.assertEqual(gate.policy_fingerprint(result(good)),good)
        for bad in ('','33|'+'a'*32,'35|'+'a'*32,'34|missing',good+'\n'+good,'34|'+'x'*32):
            with self.subTest(bad=bad),self.assertRaisesRegex(RuntimeError,'Unexpected policy predicate'):
                gate.policy_fingerprint(result(bad))
        with self.assertRaisesRegex(RuntimeError,'Invalid trusted'):
            gate.check_policy_predicates(Mock(), '34|missing')

    def test_policy_predicate_probes_detect_and_restore(self):
        good='34|'+'a'*32; bad='34|'+'b'*32
        state={'mutated':False,'reads':0,'writes':[]}
        def simulate(*args,**kwargs):
            if '-f' in args:
                state['reads']+=1
                return subprocess.CompletedProcess([],0,stdout=(bad if state['mutated'] else good)+'\n')
            stmt=kwargs['input']; state['writes'].append(stmt)
            state['mutated']=stmt.endswith('using (true);')
            return subprocess.CompletedProcess([],0)
        with patch('builtins.print'):
            gate.check_policy_predicates(Mock(side_effect=simulate),good)
        self.assertEqual(state['reads'],5)
        self.assertFalse(state['mutated'])
        self.assertEqual(len(state['writes']),4)
        self.assertIn('at_supervisor_scope',state['writes'][1])
        self.assertIn('at_access.active_membership(organization_id)',state['writes'][3])
        # A real drift must never be silently accepted as the new baseline.
        with self.assertRaisesRegex(RuntimeError,'Unexpected policy predicate drift'):
            gate.check_policy_predicates(Mock(return_value=subprocess.CompletedProcess([],0,stdout=bad)),good)

    def test_ownership_is_pinned_to_isolated_installer(self):
        for token in ("rolname='altamam_test'", "current_user<>'altamam_test'", "session_user<>'altamam_test'",
                      'n.nspowner as owner_oid', 'select c.relowner', 'select p.proowner',
                      'owner_oid is distinct from trusted_owner', 'pg_auth_members where roleid=trusted_owner',
                      'or bad_ownership<>0 then'):
            self.assertIn(token, SQL)
        runner=(ROOT/'tests/run_cloud_sql_checks.py').read_text()
        for target in ('schema at_private', 'table public.at_attendance', 'function at_access.active_membership(uuid)'):
            self.assertIn('alter '+target+' owner to at_owner_probe;', runner)
            self.assertIn('alter '+target+' owner to altamam_test;', runner)
        self.assertIn('grant altamam_test to at_owner_probe;',runner)
        self.assertIn('revoke altamam_test from at_owner_probe;',runner)
