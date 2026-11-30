"""Source manifest coverage and isolated runner checks; not PostgreSQL execution."""
from pathlib import Path
import re
import hashlib
from collections import Counter
import subprocess
import unittest
from unittest.mock import Mock, patch
import run_cloud_sql_checks as gate

ROOT = Path(__file__).resolve().parents[1]
SQL = (ROOT/'tests/schema_shape_preflight.sql').read_text()
DDL = '\n'.join(p.read_text() for p in (ROOT/'server').glob('schema*.sql'))


def tuples(name):
    body = re.search(r'with expected\('+name+r'\) as \(values\s+(.*?)\n    \)', SQL, re.S).group(1)
    return [tuple(re.findall(r"'([^']*)'|\b(true|false)\b", line)) for line in body.splitlines()]


def values(name):
    return [tuple(a or b for a,b in row) for row in tuples(name)]


class SchemaShapePreflight(unittest.TestCase):
    def test_manifest_covers_columns_and_types(self):
        tables = {row[0] for row in values('rel')}
        actual = set(values('rel,col,typ,required'))
        self.assertEqual(len(tables),30)
        self.assertEqual(len(actual),267)
        expected = set()
        for table in tables:
            body = re.search(r'create table '+re.escape(table)+r' \(\n(.*?)\n\);', DDL, re.S).group(1)
            for m in re.finditer(r'(?:^|,)[ \t\n]*(\w+) (uuid|text|bigint|boolean|date|timestamptz)\b( not null| primary key)?',body,re.M):
                name,typ,required=m.groups()
                expected.add((table,name,typ,'true' if required else 'false'))
        self.assertEqual(actual,expected)

    def test_manifest_covers_primary_unique_foreign_keys_and_indexes(self):
        def compact(x): return ','.join(v.strip() for v in x.split(','))
        expected=set(); idx=set()
        for (table,) in values('rel'):
            body=re.search(r'create table '+re.escape(table)+r' \(\n(.*?)\n\);',DDL,re.S).group(1)
            for kind,cols in re.findall(r'\b(primary key|unique)\s*\(([^)]+)\)',body):
                expected.add((table,'p' if kind=='primary key' else 'u',compact(cols),'',''))
            for col in re.findall(r'\b(\w+) uuid primary key\b',body):
                expected.add((table,'p',col,'',''))
            for cols,ref,refcols in re.findall(r'foreign key\s*\(([^)]+)\) references (\w+\.\w+)\s*\(([^)]+)\)',body):
                expected.add((table,'f',compact(cols),ref,compact(refcols)))
            for col,ref,refcols in re.findall(r'\b(\w+) uuid not null references (\w+\.\w+)\(([^)]+)\)',body):
                expected.add((table,'f',col,ref,compact(refcols)))
            for cols in re.findall(r'create index \w+ on '+re.escape(table)+r'\(([^)]+)\);',DDL):
                idx.add((table,compact(cols)))
        self.assertEqual(set(values('rel,kind,cols,ref,refcols')),expected)
        self.assertEqual(len(expected),100)
        self.assertEqual(set(values('rel,cols')),idx)
        self.assertEqual(len(idx),7)

    def test_read_only_catalog_guard(self):
        for fragment in ('repeatable read read only','set local row_security = off','set local search_path = pg_catalog',
                         't.relrowsecurity','a.attnotnull=e.required','a.atttypid=to_regtype(e.typ)',
                         'c.convalidated','not c.condeferrable','c.confrelid=to_regclass',
                         'c.conkey','c.confkey','i.indisvalid','i.indisready','i.indislive',
                         'i.indpred is null','i.indexprs is null','k.ord<=i.indnkeyatts',
                         'bad_tables<>0 or bad_columns<>0 or bad_keys<>0 or bad_indexes<>0'):
            self.assertIn(fragment,SQL)
        self.assertTrue(SQL.strip().endswith('rollback;'))
        self.assertNotRegex(SQL,r'(?mi)^\s*(grant|revoke|create|alter|drop|insert|update|delete)\s')
        self.assertIn('check_schema_shape(sql)',(ROOT/'tests/run_cloud_sql_checks.py').read_text())

    def test_trigger_manifest_covers_all_source_definitions(self):
        pattern = r'create trigger (\w+) (before|after) (.*?) on ([\w.]+)\s+for each row(?: when \((.*?)\))? execute function ([\w.]+)\(\);'
        expected = set()
        for name,timing,events,table,predicate,handler in re.findall(pattern, DDL):
            events,_,cols = events.partition(' of ')
            mask = 1 + (2 if timing == 'before' else 0) + sum({'insert':4,'update':16,'delete':8}[event] for event in events.split(' or '))
            expected.add((table,name,handler+'()',mask,','.join(c.strip() for c in cols.split(',')),predicate))
        actual = {(table,name,handler,int(mask),cols,predicate) for table,name,handler,mask,cols,predicate in re.findall(
            r"\('([^']+)','([^']+)','([^']+)',(\d+),'([^']*)','([^']*)'\)", SQL)}
        self.assertEqual(len(expected),33)
        self.assertEqual(len(re.findall(r'(?mi)^create trigger ',DDL)),len(expected))
        self.assertEqual(actual,expected)
        for guard in ("t.tgenabled in ('O','A')",'t.tgtype=e.events','t.tgfoid=to_regprocedure(e.handler)',
                      'not t.tgisinternal','t.tgnargs=0','t.tgconstraint=0','t.tgattr::smallint[]',
                      't.tgqual is null','pg_get_triggerdef(t.oid)',"WHEN (old.is_frozen) EXECUTE FUNCTION"):
            self.assertIn(guard,SQL)

    def test_handler_fingerprints_match_source_and_reject_drift(self):
        expected = {}
        for handler,body in re.findall(r'create function ([\w.]+)\(\) returns trigger\s+.*?as \$\$(.*?)\$\$;',DDL,re.S):
            expected[handler+'()'] = hashlib.md5(body.encode()).hexdigest()
        self.assertEqual(len(expected),6)
        self.assertEqual(dict(values('handler,body_md5')),expected)
        self.assertNotEqual(expected['public.at_reject_immutable_change()'],hashlib.md5(b' begin return old; end; ').hexdigest())
        for guard in ('md5(p.prosrc)=e.body_md5','not p.prosecdef',"p.prorettype='trigger'::regtype",'p.proconfig in',
                      'or bad_triggers<>0 or bad_handlers<>0'):
            self.assertIn(guard,SQL)

    def test_negative_trigger_probes_restore_exact_handler(self):
        runner = (ROOT/'tests/run_cloud_sql_checks.py').read_text()
        self.assertIn('disable trigger at_audit_immutable',runner)
        self.assertIn('enable replica trigger at_receipt_immutable',runner)
        self.assertIn('begin return old; end;',runner)
        # Extract the SQL actually passed to the mock runner, not a duplicate fixture.
        statements = []
        pending = False
        def simulate(*args,**kwargs):
            nonlocal pending
            if '-f' in args:
                if pending:
                    raise subprocess.CalledProcessError(3,args,stderr='schema shape preflight: target mismatch')
                return subprocess.CompletedProcess(args,0,stderr='PASS: selected target schema shape only')
            statements.append(kwargs['input'])
            pending = not pending
            return subprocess.CompletedProcess(args,0)
        with patch('builtins.print'):
            gate.check_schema_shape(Mock(side_effect=simulate))
        restored = re.search(r'\$\$(.*?)\$\$;',statements[-1],re.S).group(1)
        self.assertEqual(hashlib.md5(restored.encode()).hexdigest(),dict(values('handler,body_md5'))['public.at_reject_immutable_change()'])
        self.assertFalse(pending)

    def test_check_manifest_matches_source(self):
        expected_counts = set()
        expected_signatures = set()
        source_checks = set()
        for (table,) in values('rel'):
            body = re.search(r'create table '+re.escape(table)+r' \(\n(.*?)\n\);', DDL, re.S).group(1)
            cols = {col for rel,col,_,_ in values('rel,col,typ,required') if rel == table}
            # Quoted literals must not be interpreted as column identifiers.
            tokens = re.findall(r"'(?:''|[^'])*'|[A-Za-z_]\w*|[()]|[^\s]", body)
            signatures = Counter()
            for i, token in enumerate(tokens):
                if token != 'check' or tokens[i+1] != '(':
                    continue
                depth, j, refs = 1, i+2, set()
                while depth:
                    token = tokens[j]
                    depth += (token == '(') - (token == ')')
                    if token in cols:
                        refs.add(token)
                    j += 1
                signatures[','.join(sorted(refs))] += 1
                source_checks.add((table, ''.join(tokens[i+2:j-1])))
            expected_counts.add((table, sum(signatures.values())))
            expected_signatures.update((table, cols, n) for cols,n in signatures.items())
        actual_counts = {(t,int(n)) for t,n in re.findall(r"\('([^']+)',(\d+)\)",SQL)}
        actual_signatures = {(t,c,int(n)) for t,c,n in re.findall(r"\('([^']+)','([^']+)',(\d+)\)",SQL)}
        self.assertEqual(actual_counts, expected_counts)
        self.assertEqual(sum(n for _,n in actual_counts),71)
        self.assertEqual(actual_signatures,expected_signatures)
        simple = {(t,expr.replace(' ','')) for t,expr in values('rel,expr')}
        self.assertEqual(len(simple),8)
        self.assertTrue(simple <= source_checks)
        for guard in ("c.contype='c'", 'not c.convalidated', 'c.connoinherit',
                      'pg_get_expr(c.conbin,c.conrelid,true)=e.expr', 'bad_checks+count(*)'):
            self.assertIn(guard,SQL)

    def test_defaults_include_absence_and_match_source(self):
        expected = set()
        for (table,) in values('rel'):
            body = re.search(r'create table '+re.escape(table)+r' \(\n(.*?)\n\);', DDL, re.S).group(1)
            for col,expr in re.findall(r"(\w+) \w+(?: not null| primary key)? default (now\(\)|clock_timestamp\(\)|gen_random_uuid\(\)|false|true|'')",body):
                expected.add((table,col,"''::text" if expr=="''" else expr))
        raw=SQL.split('with expected(rel,col,expr) as (values',1)[1].split('), target_tables',1)[0]
        actual={(t,c,e.replace("''","'")) for t,c,e in re.findall(r"\('([^']+)','([^']+)','((?:''|[^'])*)'\)",raw)}
        self.assertEqual(len(actual),11)
        self.assertEqual(actual,expected)
        for guard in ('join pg_attrdef d on d.adrelid=a.attrelid and d.adnum=a.attnum',
                      'pg_get_expr(d.adbin,d.adrelid,true)', 'full join actual a using(rel,col)',
                      'e.expr is distinct from a.expr'):
            self.assertIn(guard,SQL)

    def test_internal_ri_handlers_and_probes(self):
        handlers={(name,int(mask),child) for name,mask,child in re.findall(r"\('(RI_FKey_\w+)',(\d+),(true|false)\)",SQL)}
        self.assertEqual(handlers,{('RI_FKey_check_ins',5,'true'),('RI_FKey_check_upd',17,'true'),
                                   ('RI_FKey_noaction_del',9,'false'),('RI_FKey_noaction_upd',17,'false')})
        self.assertEqual(sum(row[1]=='f' for row in values('rel,kind,cols,ref,refcols')),64)
        for guard in ('t.tgconstraint=c.oid', 't.tgisinternal', "t.tgenabled in ('O','A')", 't.tgtype=h.events',
                      'not t.tgdeferrable and not t.tginitdeferred',
                      't.tgrelid=case when h.child_side then c.conrelid else c.confrelid end',
                      't.tgconstrrelid=case when h.child_side then c.confrelid else c.conrelid end',
                      "n.nspname='pg_catalog' and p.proname=h.handler", 'or bad_checks<>0 or bad_defaults<>0 or bad_ri<>0'):
            self.assertIn(guard,SQL)
        runner=(ROOT/'tests/run_cloud_sql_checks.py').read_text()
        for probe in ('check (revision >= 0)', 'alter column is_frozen set default true',
                      'alter column revision set default 1', 'disable trigger %I', 'enable trigger %I',
                      "p.proname='RI_FKey_check_ins'"):
            self.assertIn(probe,runner)

    def test_runner_probes_and_restoration(self):
        state={'checks':0,'mutated':False,'rejected':0}
        def simulate(*args,**kwargs):
            if '-f' in args:
                state['checks']+=1
                if state['mutated']:
                    state['rejected']+=1
                    raise subprocess.CalledProcessError(3,args,stderr='schema shape preflight: target mismatch')
                return subprocess.CompletedProcess(args,0,stderr='PASS: selected target schema shape only')
            state['mutated']=not state['mutated']
            return subprocess.CompletedProcess(args,0)
        with patch('builtins.print'):
            gate.check_schema_shape(Mock(side_effect=simulate))
        self.assertEqual(state,{'checks':25,'mutated':False,'rejected':12})

    def test_runner_fails_on_unexpected_success_or_sql_error(self):
        sql=Mock(return_value=subprocess.CompletedProcess([],0,stderr='PASS: selected target schema shape only'))
        with self.assertRaisesRegex(RuntimeError,'Unexpected schema shape'):
            gate.check_schema_shape(sql)
        self.assertIn('set not null',sql.call_args.kwargs['input'])
        err=subprocess.CalledProcessError(3,[],stderr='syntax error')
        with self.assertRaises(subprocess.CalledProcessError):
            gate.check_schema_shape(Mock(side_effect=err))
