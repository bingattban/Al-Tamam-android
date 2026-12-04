"""Offline hosting package tests; real source, no host or cloud access."""
import ast
import base64
import csv
import hashlib
import contextlib
import os
import io
import json
from pathlib import Path
import stat
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'server'))
import pilot_host_bundle as bundle
import pilot_host_dependency_review as review
import pilot_host_wheelhouse_review as wheelreview
import pilot_host_wheel_target_review as targetreview
import pilot_host_wheel_metadata_review as metadatareview
import pilot_host_dependency_closure as closure
import pilot_host_vulnerability_evidence as vuln
import pilot_host_platform_match as platformmatch
import pilot_host_native_review as nativereview
import pilot_host_native_mappings as mappedreview
import pilot_host_installed_files as installedreview
import pilot_host_external_preflight as startupreview
import pilot_host_interpreter_entrypoints as entryreview
import pilot_host_stdlib_review as stdlibreview


class HostBundleTests(unittest.TestCase):
    def setUp(self):
        self.ref='x'*20
        self.data=bundle.build(self.ref)
        self.sha=bundle.digest(self.data)

    def test_deterministic_exact_members_and_manifest(self):
        self.assertEqual(self.data,bundle.build(self.ref))
        self.assertEqual(bundle.verify(self.data,expected_sha256=self.sha,project_ref=self.ref),self.sha)
        with zipfile.ZipFile(io.BytesIO(self.data)) as archive:
            self.assertEqual(sorted(archive.namelist()),sorted((*bundle.FILES,'manifest.json')))
            manifest=json.loads(archive.read('manifest.json'))
            self.assertFalse(manifest['deployment_authorized'])
            self.assertFalse(manifest['private_state_included'])
            self.assertFalse(manifest['dependencies_included'])
            self.assertEqual(len(manifest['files']),len(bundle.FILES))

    def test_local_import_closure_and_syntax(self):
        with zipfile.ZipFile(io.BytesIO(self.data)) as archive:
            for module in bundle.MODULES:
                source=archive.read('server/'+module+'.py')
                tree=ast.parse(source)
                compile(tree,module+'.py','exec')
                names=set()
                for node in ast.walk(tree):
                    if isinstance(node,ast.Import):
                        names.update(alias.name.split('.')[0] for alias in node.names)
                    elif isinstance(node,ast.ImportFrom):
                        self.assertEqual(node.level,0)
                        names.add(node.module.split('.')[0])
                self.assertFalse(names-set(bundle.MODULES)-sys.stdlib_module_names-
                                 {'jwt','cryptography','psycopg'},module)

    def test_wrong_digest_project_and_modified_source_rejected(self):
        with self.assertRaises(ValueError):
            bundle.verify(self.data,expected_sha256='0'*64,project_ref=self.ref)
        with self.assertRaises(ValueError):
            bundle.verify(self.data,expected_sha256=self.sha,project_ref='y'*20)
        out=io.BytesIO()
        with zipfile.ZipFile(io.BytesIO(self.data)) as original,zipfile.ZipFile(out,'w') as modified:
            for member in original.infolist():
                data=original.read(member)
                if member.filename=='server/fence_gateway.py':
                    data+=b'\n# changed'
                modified.writestr(member,data)
        changed=out.getvalue()
        with self.assertRaises(ValueError):
            bundle.verify(changed,expected_sha256=bundle.digest(changed),project_ref=self.ref)

    def test_extra_member_rejected_even_with_matching_archive_digest(self):
        out=io.BytesIO(self.data)
        with zipfile.ZipFile(out,'a') as archive:
            archive.writestr('database-password','synthetic-not-exportable')
        changed=out.getvalue()
        with self.assertRaises(ValueError):
            bundle.verify(changed,expected_sha256=bundle.digest(changed),project_ref=self.ref)

    def test_source_allowlist_and_symlink_denial(self):
        with tempfile.TemporaryDirectory() as directory:
            source=Path(directory)
            for name in bundle.MODULES:
                (source/(name+'.py')).write_bytes((bundle.SOURCE/(name+'.py')).read_bytes())
            (source/'database-password').write_text('synthetic-secret')
            self.assertEqual(bundle.build(self.ref,source=source),self.data)
            target=source/(bundle.MODULES[0]+'.py')
            target.unlink()
            target.symlink_to(bundle.SOURCE/target.name)
            with self.assertRaises(OSError):
                bundle.build(self.ref,source=source)

    def test_export_new_private_file_no_overwrite(self):
        with tempfile.TemporaryDirectory() as directory:
            target=Path(directory)/'pilot.zip'
            with patch('socket.socket',side_effect=AssertionError('offline')), \
                    patch('subprocess.Popen',side_effect=AssertionError('no subprocess')):
                self.assertEqual(bundle.export(target,project_ref=self.ref),self.sha)
                self.assertEqual(target.read_bytes(),self.data)
                self.assertEqual(stat.S_IMODE(target.stat().st_mode),0o600)
                with self.assertRaises(FileExistsError):
                    bundle.export(target,project_ref=self.ref)
            self.assertEqual(target.read_bytes(),self.data)


    def test_file_verification_is_read_only_and_offline(self):
        with tempfile.TemporaryDirectory() as directory:
            target=Path(directory)/'pilot.zip'
            target.write_bytes(self.data)
            with patch('socket.socket',side_effect=AssertionError('offline')), \
                    patch('subprocess.Popen',side_effect=AssertionError('no subprocess')), \
                    patch.object(zipfile.ZipFile,'extractall',side_effect=AssertionError('no extraction')), \
                    patch.object(zipfile.ZipFile,'extract',side_effect=AssertionError('no extraction')):
                self.assertEqual(bundle.verify_file(target,expected_sha256=self.sha,project_ref=self.ref),self.sha)
            self.assertEqual(target.read_bytes(),self.data)
            self.assertEqual(list(Path(directory).iterdir()),[target])

    def test_file_verification_rejects_bad_digest_project_and_corruption(self):
        with tempfile.TemporaryDirectory() as directory:
            target=Path(directory)/'pilot.zip'
            target.write_bytes(self.data)
            for sha,ref in [('0'*64,self.ref),(self.sha,'y'*20),('bad',self.ref)]:
                with self.subTest(sha=sha,ref=ref),self.assertRaises(ValueError):
                    bundle.verify_file(target,expected_sha256=sha,project_ref=ref)
            target.write_bytes(self.data+b'x')
            with self.assertRaises(ValueError):
                bundle.verify_file(target,expected_sha256=self.sha,project_ref=self.ref)

    def test_file_verification_rejects_links_special_and_oversize(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory)
            target=root/'pilot.zip'
            target.write_bytes(self.data)
            alias=root/'alias.zip'
            alias.symlink_to(target)
            with self.assertRaises(OSError):
                bundle.verify_file(alias,expected_sha256=self.sha,project_ref=self.ref)
            alias.unlink()
            os.link(target,alias)
            with self.assertRaises(ValueError):
                bundle.verify_file(target,expected_sha256=self.sha,project_ref=self.ref)
            alias.unlink()
            os.mkfifo(alias)
            with self.assertRaises(ValueError):
                bundle.verify_file(alias,expected_sha256=self.sha,project_ref=self.ref)
            alias.unlink()
            with target.open('wb') as stream:
                stream.truncate(bundle.MAX_ARCHIVE+1)
            with self.assertRaises(ValueError):
                bundle.verify_file(target,expected_sha256=self.sha,project_ref=self.ref)

    def test_cli_requires_independent_digest_and_reports_only_verified_hash(self):
        with tempfile.TemporaryDirectory() as directory:
            target=Path(directory)/'pilot.zip'
            target.write_bytes(self.data)
            args=['--project-ref',self.ref,'--verify',str(target)]
            out=io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(bundle.main(args+['--expected-sha256',self.sha]),0)
            self.assertEqual(out.getvalue(),'PILOT_HOST_BUNDLE_VERIFIED_SHA256='+self.sha+'\n')
            out=io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(bundle.main(args+['--expected-sha256','0'*64]),1)
            self.assertEqual(out.getvalue(),'PILOT_HOST_BUNDLE_REJECTED\n')
            with contextlib.redirect_stderr(io.StringIO()),self.assertRaises(SystemExit) as failure:
                bundle.main(args)
            self.assertEqual(failure.exception.code,2)

class DependencyReviewTests(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root=Path(self.tmp.name)
        for name,version in [('psycopg','3.0'),('PyJWT','2.0'),('cryptography','40.0'),('cffi','1.0')]:
            self.distribution(name,version)

    def distribution(self,name,version):
        directory=self.root/(name+'-'+version+'.dist-info')
        directory.mkdir()
        (directory/'METADATA').write_text('Metadata-Version: 2.1\nName: '+name+'\nVersion: '+version+'\n',encoding='utf-8')
        return directory

    def snapshot(self):
        return review.snapshot([self.root,self.root],python_version='3.12.0',openssl_version='test OpenSSL')

    def test_exact_inventory_and_independent_approval(self):
        evidence=self.snapshot()
        self.assertEqual(evidence['distributions'],{'cffi':'1.0','cryptography':'40.0','psycopg':'3.0','pyjwt':'2.0'})
        approved=review.canonical(evidence)
        review.compare(evidence,approved,bundle.digest(approved))
        with self.assertRaises(ValueError):
            review.compare(evidence,approved,'0'*64)
        changed=dict(evidence,python='3.13.0')
        with self.assertRaises(ValueError):
            review.compare(changed,approved,bundle.digest(approved))

    def test_unapproved_extra_and_duplicate_distribution(self):
        evidence=self.snapshot()
        approved=review.canonical(evidence)
        self.distribution('extra','1.0')
        with self.assertRaises(ValueError):
            review.compare(self.snapshot(),approved,bundle.digest(approved))
        self.distribution('pyjwt','3.0')
        with self.assertRaises(ValueError):
            self.snapshot()

    def test_missing_required_distribution(self):
        empty=self.root/'empty'
        empty.mkdir()
        with self.assertRaises(ValueError):
            review.inventory([empty])

    def test_approval_file_rejects_links_and_oversize(self):
        path=self.root/'approval.json'
        data=review.canonical(self.snapshot())
        path.write_bytes(data)
        self.assertEqual(review.read_approval(path),data)
        link=self.root/'alias.json'
        link.symlink_to(path)
        with self.assertRaises(ValueError):
            review.read_approval(link)
        link.unlink()
        os.link(path,link)
        with self.assertRaises(ValueError):
            review.read_approval(path)
        link.unlink()
        path.write_bytes(b'x'*(review.MAX_APPROVAL+1))
        with self.assertRaises(ValueError):
            review.read_approval(path)

    def test_cli_fail_closed_and_no_external_actions(self):
        observed=self.snapshot()
        approved=review.canonical(observed)
        path=self.root/'approval.json'
        path.write_bytes(approved)
        args=['--approval',str(path),'--expected-sha256',bundle.digest(approved)]
        with patch.object(review,'current_snapshot',return_value=observed), \
                patch('socket.socket',side_effect=AssertionError('no network')), \
                patch('subprocess.Popen',side_effect=AssertionError('no subprocess')), \
                contextlib.redirect_stdout(io.StringIO()) as out:
            self.assertEqual(review.main(args),0)
            self.assertIn('PACKAGE_INTEGRITY_AND_DEPLOYMENT_NOT_VERIFIED',out.getvalue())
        with patch.object(review,'current_snapshot',side_effect=ValueError('unsafe environment')), \
                contextlib.redirect_stdout(io.StringIO()) as out:
            self.assertEqual(review.main(args),1)
            self.assertEqual(out.getvalue(),'PILOT_DEPENDENCY_REVIEW_REJECTED\n')


class WheelhouseReviewTests(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root=Path(self.tmp.name)
        self.wheelhouse=self.root/'wheels'
        self.wheelhouse.mkdir()
        self.entries={}
        for name in ('psycopg','PyJWT','cryptography'):
            filename=name+'-1.0-py3-none-any.whl'
            data=('synthetic archive bytes '+name).encode()
            (self.wheelhouse/filename).write_bytes(data)
            self.entries[filename]={'size':len(data),'sha256':bundle.digest(data)}

    def approval(self):
        return review.canonical({'format':wheelreview.FORMAT,'wheels':self.entries})

    def verify(self, data=None):
        data=self.approval() if data is None else data
        return wheelreview.verify(self.wheelhouse,approval=data,expected_sha256=bundle.digest(data))

    def test_exact_wheelhouse_offline(self):
        before={p.name:p.read_bytes() for p in self.wheelhouse.iterdir()}
        with patch('socket.socket',side_effect=AssertionError('no network')), \
                patch('subprocess.Popen',side_effect=AssertionError('no install')), \
                patch('zipfile.ZipFile',side_effect=AssertionError('no extraction')):
            self.assertEqual(self.verify(),3)
        self.assertEqual(before,{p.name:p.read_bytes() for p in self.wheelhouse.iterdir()})
        with self.assertRaises(ValueError):
            wheelreview.verify(self.wheelhouse,approval=self.approval(),expected_sha256='0'*64)

    def test_modified_and_truncated_bytes(self):
        target=self.wheelhouse/next(iter(self.entries))
        original=target.read_bytes()
        target.write_bytes(b'x'+original[1:])
        with self.assertRaises(ValueError):
            self.verify()
        target.write_bytes(original[:-1])
        with self.assertRaises(ValueError):
            self.verify()

    def test_missing_extra_and_links(self):
        target=self.wheelhouse/next(iter(self.entries))
        original=target.read_bytes()
        target.unlink()
        with self.assertRaises(ValueError):
            self.verify()
        target.write_bytes(original)
        extra=self.wheelhouse/'unexpected.txt'
        extra.write_bytes(b'x')
        with self.assertRaises(ValueError):
            self.verify()
        extra.unlink()
        outside=self.root/'outside'
        outside.write_bytes(original)
        target.unlink()
        target.symlink_to(outside)
        with self.assertRaises((OSError,ValueError)):
            self.verify()
        target.unlink()
        os.link(outside,target)
        with self.assertRaises(ValueError):
            self.verify()

    def test_approval_rejects_duplicate_missing_and_invalid_entries(self):
        data=b'{"format":"x","format":"y","wheels":{}}'
        with self.assertRaises(ValueError):
            wheelreview.parse_approval(data,bundle.digest(data))
        original=dict(self.entries)
        self.entries['pyjwt-2.0-py3-none-any.whl']=next(iter(original.values()))
        with self.assertRaises(ValueError):
            self.verify()
        self.entries=dict(original)
        self.entries.pop(next(iter(original)))
        with self.assertRaises(ValueError):
            self.verify()
        self.entries=dict(original)
        self.entries['../unsafe-1.0-py3-none-any.whl']=next(iter(original.values()))
        with self.assertRaises(ValueError):
            self.verify()
        self.entries=dict(original)
        self.entries[next(iter(original))]={'size':wheelreview.MAX_WHEEL_BYTES+1,'sha256':'a'*64}
        with self.assertRaises(ValueError):
            self.verify()

    def test_cli_reports_match_or_rejection(self):
        approved=self.approval()
        path=self.root/'approval.json'
        path.write_bytes(approved)
        args=['--wheelhouse',str(self.wheelhouse),'--approval',str(path),'--expected-sha256',bundle.digest(approved)]
        with contextlib.redirect_stdout(io.StringIO()) as out:
            self.assertEqual(wheelreview.main(args),0)
            self.assertIn('INSTALLATION_AND_DEPLOYMENT_NOT_VERIFIED',out.getvalue())
        with contextlib.redirect_stdout(io.StringIO()) as out:
            self.assertEqual(wheelreview.main(args[:-1]+['0'*64]),1)
            self.assertEqual(out.getvalue(),'PILOT_WHEELHOUSE_REVIEW_REJECTED\n')


class WheelTargetReviewTests(unittest.TestCase):
    def setUp(self):
        self.entries={}
        for filename in ('psycopg-3.2.1-py3-none-any.whl',
                         'PyJWT-2.9.0-py2.py3-none-any.whl',
                         'cryptography-44.0.0-cp39-abi3-manylinux_2_28_x86_64.whl'):
            self.entries[filename]={'size':1,'sha256':'a'*64}
        self.target={'format':targetreview.FORMAT,
                     'distributions':{'psycopg':'3.2.1','pyjwt':'2.9.0','cryptography':'44.0.0'},
                     'tags':['cp39-abi3-manylinux_2_28_x86_64','py3-none-any']}

    def documents(self):
        wheels=review.canonical({'format':wheelreview.FORMAT,'wheels':self.entries})
        target=review.canonical(self.target)
        return wheels,target

    def verify(self):
        wheels,target=self.documents()
        return targetreview.verify(wheels,bundle.digest(wheels),target,bundle.digest(target))

    def test_exact_versions_and_compressed_tags(self):
        self.assertEqual(self.verify(),3)
        self.assertEqual(targetreview.wheel_tags('PyJWT-2.9.0-py2.py3-none-any.whl'),
                         {'py2-none-any','py3-none-any'})
        self.assertEqual(targetreview.wheel_tags('a-1.0-1-py3-none-any.whl'),{'py3-none-any'})

    def test_wrong_platform_and_version_are_rejected(self):
        self.target['tags']=['py3-none-any']
        with self.assertRaises(ValueError):
            self.verify()
        self.target['tags']=['cp39-abi3-manylinux_2_28_x86_64','py3-none-any']
        self.target['distributions']['pyjwt']='2.9.1'
        with self.assertRaises(ValueError):
            self.verify()

    def test_extra_and_missing_distribution_are_rejected(self):
        self.target['distributions']['cffi']='1.0'
        with self.assertRaises(ValueError):
            self.verify()
        self.target['distributions'].pop('cffi')
        self.entries['cffi-1.0-py3-none-any.whl']={'size':1,'sha256':'b'*64}
        with self.assertRaises(ValueError):
            self.verify()

    def test_invalid_target_and_digest_are_rejected(self):
        wheels,target=self.documents()
        with self.assertRaises(ValueError):
            targetreview.verify(wheels,bundle.digest(wheels),target,'0'*64)
        with self.assertRaises(ValueError):
            targetreview.verify(wheels,'0'*64,target,bundle.digest(target))
        self.target['tags']=['py3-none-any','py3-none-any']
        with self.assertRaises(ValueError):
            self.verify()
        self.target['tags']=['py3-none-any']
        self.target['distributions']['PyJWT']='2.9.0'
        with self.assertRaises(ValueError):
            self.verify()
        with self.assertRaises(ValueError):
            targetreview.wheel_tags('x-1.0-py3.py3-none-any.whl')

    def test_cli_is_offline_and_fail_closed(self):
        wheels,target=self.documents()
        with tempfile.TemporaryDirectory() as directory:
            w=Path(directory)/'wheels.json'
            t=Path(directory)/'target.json'
            w.write_bytes(wheels)
            t.write_bytes(target)
            args=['--wheel-approval',str(w),'--wheel-sha256',bundle.digest(wheels),
                  '--target-approval',str(t),'--target-sha256',bundle.digest(target)]
            with patch('socket.socket',side_effect=AssertionError('no network')), \
                    patch('subprocess.Popen',side_effect=AssertionError('no install')), \
                    patch('zipfile.ZipFile',side_effect=AssertionError('no archive access')), \
                    contextlib.redirect_stdout(io.StringIO()) as out:
                self.assertEqual(targetreview.main(args),0)
                self.assertIn('HOST_COMPATIBILITY_AND_INSTALLATION_NOT_VERIFIED',out.getvalue())
            with contextlib.redirect_stdout(io.StringIO()) as out:
                self.assertEqual(targetreview.main(args[:-1]+['0'*64]),1)
                self.assertEqual(out.getvalue(),'PILOT_WHEEL_TARGET_REVIEW_REJECTED\n')


class WheelMetadataReviewTests(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root=Path(self.tmp.name)
        self.wheels=self.root/'wheels'
        self.wheels.mkdir()
        self.entries={}
        for name in ('psycopg','PyJWT','cryptography'):
            self.write_wheel(name)

    def write_wheel(self,name,*,internal_name=None,version='1.0',tag='py3-none-any',
                    extra=None,omit_record=False,duplicate_name=False):
        wheel_filename=name+'-1.0-py3-none-any.whl'
        root=name+'-1.0.dist-info/'
        buf=io.BytesIO()
        with zipfile.ZipFile(buf,'w',compression=zipfile.ZIP_DEFLATED) as archive:
            data='Metadata-Version: 2.1\nName: '+(internal_name or name)+'\nVersion: '+version+'\n'
            if duplicate_name:
                data+='Name: '+name+'\n'
            files={root+'METADATA':(data+'\n').encode(),
                   root+'WHEEL':('Wheel-Version: 1.0\nRoot-Is-Purelib: true\nTag: '+tag+'\n\n').encode(),
                   name.lower()+'/__init__.py':b'',
                   name.lower()+'/payload.py':b'VALUE = 1\n'}
            if extra is not None:
                files[extra]=b'unsafe'
            for member_name,payload in files.items():
                archive.writestr(member_name,payload)
            if not omit_record:
                rows=io.StringIO(newline='')
                writer=csv.writer(rows)
                for member_name,payload in files.items():
                    checksum=base64.urlsafe_b64encode(hashlib.sha256(payload).digest()).rstrip(b'=').decode()
                    writer.writerow([member_name,'sha256='+checksum,str(len(payload))])
                writer.writerow([root+'RECORD','',''])
                archive.writestr(root+'RECORD',rows.getvalue())
        data=buf.getvalue()
        (self.wheels/wheel_filename).write_bytes(data)
        self.entries[wheel_filename]={'size':len(data),'sha256':bundle.digest(data)}

    def approval(self):
        return review.canonical({'format':wheelreview.FORMAT,'wheels':self.entries})

    def verify(self):
        data=self.approval()
        return metadatareview.verify(self.wheels,approval=data,expected_sha256=bundle.digest(data))

    def test_fixture_preserves_outer_wheel_names_and_record_members(self):
        expected={name+'-1.0-py3-none-any.whl' for name in ('psycopg','PyJWT','cryptography')}
        self.assertEqual(set(self.entries),expected)
        self.assertEqual({path.name for path in self.wheels.iterdir()},expected)
        for filename in expected:
            path=self.wheels/filename
            self.assertTrue(path.is_file())
            self.assertEqual(bundle.digest(path.read_bytes()),self.entries[filename]['sha256'])
            with zipfile.ZipFile(path) as archive:
                record=next(name for name in archive.namelist() if name.endswith('.dist-info/RECORD'))
                rows=list(csv.reader(io.StringIO(archive.read(record).decode(),newline='')))
                self.assertEqual({row[0] for row in rows},set(archive.namelist()))
                self.assertTrue(any(row[0].endswith('/payload.py') for row in rows))
        self.assertEqual(self.verify(),3)

    def test_internal_metadata_matches_approved_bytes_offline(self):
        before={p.name:p.read_bytes() for p in self.wheels.iterdir()}
        with patch('socket.socket',side_effect=AssertionError('no network')), \
                patch('subprocess.Popen',side_effect=AssertionError('no install')), \
                patch.object(zipfile.ZipFile,'extract',side_effect=AssertionError('no extraction')), \
                patch.object(zipfile.ZipFile,'extractall',side_effect=AssertionError('no extraction')):
            self.assertEqual(self.verify(),3)
        self.assertEqual(before,{p.name:p.read_bytes() for p in self.wheels.iterdir()})

    def test_internal_name_version_and_tags_mismatch(self):
        for kwargs in ({'internal_name':'other'},{'version':'2.0'},{'tag':'cp39-abi3-linux_x86_64'}):
            with self.subTest(kwargs=kwargs):
                self.write_wheel('PyJWT',**kwargs)
                with self.assertRaises(ValueError):
                    self.verify()

    def test_missing_record_duplicate_header_and_unsafe_path(self):
        for kwargs in ({'omit_record':True},{'duplicate_name':True},{'extra':'../unsafe'}):
            with self.subTest(kwargs=kwargs):
                self.write_wheel('psycopg',**kwargs)
                with self.assertRaises(ValueError):
                    self.verify()

    def test_hash_checked_before_metadata_and_nonarchive_rejected(self):
        target=self.wheels/'psycopg-1.0-py3-none-any.whl'
        data=target.read_bytes()
        target.write_bytes(b'x'+data[1:])
        # Earlier valid wheels must still undergo their real metadata checks.
        # Only the altered wheel must never reach the archive parser.
        original_inspect=metadatareview.inspect_bytes

        def inspect_checked(filename, payload):
            self.assertNotEqual(filename,target.name,'unverified bytes reached parser')
            return original_inspect(filename,payload)

        with patch.object(metadatareview,'inspect_bytes',side_effect=inspect_checked) as inspect:
            with self.assertRaisesRegex(ValueError,'wheel digest mismatch'):
                self.verify()
            self.assertEqual([call.args[0] for call in inspect.call_args_list],
                             [name for name in sorted(self.entries) if name < target.name])
        bad=b'not a wheel'
        target.write_bytes(bad)
        self.entries[target.name]={'size':len(bad),'sha256':bundle.digest(bad)}
        with self.assertRaises(zipfile.BadZipFile):
            self.verify()

    def rewrite_record_wheel(self, transform):
        target=self.wheels/'psycopg-1.0-py3-none-any.whl'
        with zipfile.ZipFile(target) as archive:
            files={name:archive.read(name) for name in archive.namelist()}
        record='psycopg-1.0.dist-info/RECORD'
        rows=list(csv.reader(io.StringIO(files.pop(record).decode(),newline='')))
        transform(files,rows)
        output=io.StringIO(newline='')
        csv.writer(output).writerows(rows)
        files[record]=output.getvalue().encode()
        buf=io.BytesIO()
        with zipfile.ZipFile(buf,'w',compression=zipfile.ZIP_DEFLATED) as archive:
            for name,data in files.items():
                archive.writestr(name,data)
        data=buf.getvalue()
        target.write_bytes(data)
        self.entries[target.name]={'size':len(data),'sha256':bundle.digest(data)}

    def test_record_rejects_modified_file_even_with_approved_archive_hash(self):
        self.rewrite_record_wheel(lambda files,rows: files.update({'psycopg/payload.py':b'VALUE = 2\n'}))
        with self.assertRaisesRegex(ValueError,'RECORD digest mismatch'):
            self.verify()

    def test_record_requires_exact_file_coverage(self):
        for mode in ('missing','extra','duplicate','self'):
            with self.subTest(mode=mode):
                self.write_wheel('psycopg')
                def mutate(files,rows):
                    if mode=='missing':
                        rows.pop(0)
                    elif mode=='extra':
                        rows.append(['unknown.py','sha256='+'A'*43,'0'])
                    elif mode=='duplicate':
                        rows.append(rows[0][:])
                    else:
                        rows.pop()
                self.rewrite_record_wheel(mutate)
                with self.assertRaisesRegex(ValueError,'RECORD'):
                    self.verify()

    def test_record_rejects_wrong_size_weak_hash_and_nonempty_self(self):
        for mode in ('size','weak','self','padding'):
            with self.subTest(mode=mode):
                self.write_wheel('psycopg')
                def mutate(files,rows):
                    if mode=='size':
                        rows[0][2]='0'
                    elif mode=='weak':
                        rows[0][1]='md5='+rows[0][1].split('=',1)[1]
                    elif mode=='self':
                        rows[-1][2]='0'
                    else:
                        rows[0][1]+='='
                self.rewrite_record_wheel(mutate)
                with self.assertRaisesRegex(ValueError,'RECORD'):
                    self.verify()

    def test_record_accepts_sha384_and_sha512(self):
        def mutate(files,rows):
            for row,algorithm in zip(rows,('sha384','sha512')):
                digest=hashlib.new(algorithm,files[row[0]]).digest()
                row[1]=algorithm+'='+base64.urlsafe_b64encode(digest).rstrip(b'=').decode()
        self.rewrite_record_wheel(mutate)
        self.assertEqual(self.verify(),3)

    def test_record_rejects_unlisted_file_and_signed_profile(self):
        for filename in ('psycopg/unlisted.py','psycopg-1.0.dist-info/RECORD.jws'):
            with self.subTest(filename=filename):
                self.write_wheel('psycopg')
                self.rewrite_record_wheel(lambda files,rows: files.update({filename:b'x'}))
                with self.assertRaisesRegex(ValueError,'RECORD|signed wheel'):
                    self.verify()

    def test_cli_and_extra_inventory_fail_closed(self):
        approved=self.approval()
        path=self.root/'approval.json'
        path.write_bytes(approved)
        args=['--wheelhouse',str(self.wheels),'--approval',str(path),'--expected-sha256',bundle.digest(approved)]
        with contextlib.redirect_stdout(io.StringIO()) as out:
            self.assertEqual(metadatareview.main(args),0)
            self.assertIn('DEPENDENCY_AND_INSTALLATION_NOT_VERIFIED',out.getvalue())
        (self.wheels/'extra.txt').write_bytes(b'extra')
        with contextlib.redirect_stdout(io.StringIO()) as out:
            self.assertEqual(metadatareview.main(args),1)
            self.assertEqual(out.getvalue(),'PILOT_WHEEL_METADATA_REVIEW_REJECTED\n')


class DependencyClosureTests(unittest.TestCase):
    def setUp(self):
        self.env=dict(implementation_name='cpython',implementation_version='3.12.3',
                      os_name='posix',platform_machine='x86_64',platform_release='6.8',
                      platform_system='Linux',platform_version='test',
                      python_full_version='3.12.3',platform_python_implementation='CPython',
                      python_version='3.12',sys_platform='linux')
        self.approved=dict(format=closure.FORMAT,environment=self.env,
                           roots={'psycopg':['binary'],'pyjwt':[],'cryptography':[]})
        self.items=[
            self.item('psycopg','3.2.0',['psycopg-binary==3.2.0; extra == "binary"',
                                        'typing-extensions; python_version < "3.10"'],['binary']),
            self.item('psycopg-binary','3.2.0'),
            self.item('pyjwt','2.10.0'),
            self.item('cryptography','44.0.0',['cffi>=1.16']),
            self.item('cffi','1.17.0',['pycparser']),
            self.item('pycparser','2.22')]

    def item(self,name,version,requires=None,extras=None,python='>=3.9'):
        return dict(name=name,version=version,requires_dist=requires or [],
                    provides_extra=extras or [],requires_python=python)

    def test_transitive_dependencies_versions_markers_and_extras(self):
        data=review.canonical(self.approved)
        approved=closure.load_review(data,bundle.digest(data))
        self.assertEqual(closure.verify_closure(self.items,approved),6)

    def test_missing_conflicting_and_unreachable_dependencies(self):
        with self.assertRaisesRegex(ValueError,'missing'):
            closure.verify_closure(self.items[:-1],self.approved)
        self.items[-1]['version']='2.22'
        self.items[4]['version']='1.15'
        with self.assertRaisesRegex(ValueError,'version mismatch'):
            closure.verify_closure(self.items,self.approved)
        self.items[4]['version']='1.17.0'
        with self.assertRaisesRegex(ValueError,'unreachable'):
            closure.verify_closure(self.items+[self.item('unexpected','1.0')],self.approved)

    def test_python_constraint_and_direct_url_rejected(self):
        self.items[0]['requires_python']='>=3.13'
        with self.assertRaisesRegex(ValueError,'Requires-Python'):
            closure.verify_closure(self.items,self.approved)
        self.items[0]['requires_python']='>=3.9'
        self.items[0]['requires_dist'].append('bad @ https://example.invalid/pkg.whl')
        with self.assertRaisesRegex(ValueError,'direct URL'):
            closure.verify_closure(self.items,self.approved)

    def test_extra_propagation_and_cycles(self):
        self.items[4]['requires_dist']=['pycparser[fast]']
        self.items[5]['provides_extra']=['fast']
        self.items[5]['requires_dist']=['cffi; extra == "fast"']
        self.assertEqual(closure.verify_closure(self.items,self.approved),6)
        self.items[5]['provides_extra']=[]
        with self.assertRaisesRegex(ValueError,'extra not provided'):
            closure.verify_closure(self.items,self.approved)

    def test_review_digest_environment_and_roots_fail_closed(self):
        data=review.canonical(self.approved)
        with self.assertRaises(ValueError):
            closure.load_review(data,'0'*64)
        self.env.pop('sys_platform')
        data=review.canonical(self.approved)
        with self.assertRaises(ValueError):
            closure.load_review(data,bundle.digest(data))

    def test_integrated_verified_wheel_inventory(self):
        # Existing fixture generates valid, fully recorded archives for all roots.
        fixture=WheelMetadataReviewTests('test_internal_metadata_matches_approved_bytes_offline')
        fixture.setUp()
        try:
            self.approved['roots']['psycopg']=[]
            approved=review.canonical(self.approved)
            wheels=fixture.approval()
            with patch('socket.socket',side_effect=AssertionError('no network')), \
                    patch('subprocess.Popen',side_effect=AssertionError('no install')):
                self.assertEqual(closure.verify(fixture.wheels,approval=wheels,
                    expected_sha256=bundle.digest(wheels),closure_approval=approved,
                    closure_sha256=bundle.digest(approved)),3)
        finally:
            fixture.doCleanups()



class VulnerabilityEvidenceTests(unittest.TestCase):
    def setUp(self):
        from datetime import datetime, timezone
        self.now=datetime(2026,12,3,12,tzinfo=timezone.utc)
        self.links={'wheel':'a'*64,'target':'b'*64,'closure':'c'*64}
        self.versions={'psycopg':'1.0','pyjwt':'1.0','cryptography':'1.0'}
        self.report=dict(format=vuln.FORMAT,approvals=self.links.copy(),
                         scanner='fixture scanner 1',advisory_source='fixture snapshot',
                         advisories_at='2026-12-02T00:00:00Z',scanned_at='2026-12-03T00:00:00Z',
                         raw_report_sha256='d'*64,
                         packages={n:dict(version=v,status='scanned',findings=[])
                                   for n,v in self.versions.items()})

    def check(self):
        data=review.canonical(self.report)
        return vuln.verify_report(data,bundle.digest(data),links=self.links,
                                  versions=self.versions,now=self.now)

    def test_exact_fresh_evidence(self):
        self.assertEqual(self.check(),3)

    def test_digest_and_binding(self):
        data=review.canonical(self.report)
        with self.assertRaises(ValueError):
            vuln.verify_report(data,'0'*64,links=self.links,versions=self.versions,now=self.now)
        self.report['approvals']['closure']='e'*64
        with self.assertRaisesRegex(ValueError,'binding'):
            self.check()

    def test_stale_future_and_out_of_order(self):
        for advisory,scanned in (('2026-11-25T00:00:00Z','2026-12-03T00:00:00Z'),
                                 ('2026-12-02T00:00:00Z','2026-12-04T00:00:00Z'),
                                 ('2026-12-03T10:00:00Z','2026-12-02T00:00:00Z')):
            with self.subTest(advisory=advisory,scanned=scanned):
                self.report.update(advisories_at=advisory,scanned_at=scanned)
                with self.assertRaisesRegex(ValueError,'stale or future'):
                    self.check()

    def test_skipped_findings_wrong_version_and_missing(self):
        for entry in (dict(version='1.0',status='skipped',findings=[]),
                      dict(version='1.0',status='scanned',findings=['CVE-fixture']),
                      dict(version='2.0',status='scanned',findings=[]),
                      dict(version='1.0',status='scanned',findings=[],ignored=['fixture'])):
            self.report['packages']['pyjwt']=entry
            with self.assertRaises(ValueError):
                self.check()
        self.report['packages'].pop('pyjwt')
        with self.assertRaisesRegex(ValueError,'inventory'):
            self.check()

    def test_complete_offline_chain(self):
        fixture=WheelMetadataReviewTests('test_internal_metadata_matches_approved_bytes_offline')
        fixture.setUp()
        try:
            w=fixture.approval()
            t=review.canonical(dict(format=targetreview.FORMAT,distributions=self.versions,
                                    tags=['py3-none-any']))
            closure_fixture=DependencyClosureTests('test_transitive_dependencies_versions_markers_and_extras')
            closure_fixture.setUp()
            closure_fixture.approved['roots']['psycopg']=[]
            c=review.canonical(closure_fixture.approved)
            self.report['approvals']={'wheel':bundle.digest(w),'target':bundle.digest(t),
                                      'closure':bundle.digest(c)}
            r=review.canonical(self.report)
            kwargs=dict(wheel_approval=w,wheel_sha256=bundle.digest(w),
                        target_approval=t,target_sha256=bundle.digest(t),
                        closure_approval=c,closure_sha256=bundle.digest(c),
                        report=r,report_sha256=bundle.digest(r),now=self.now)
            with patch('socket.socket',side_effect=AssertionError('no network')), \
                    patch('subprocess.Popen',side_effect=AssertionError('no install')):
                self.assertEqual(vuln.verify(fixture.wheels,**kwargs),3)
                (fixture.wheels/'extra.txt').write_text('unexpected')
                with self.assertRaises(ValueError):
                    vuln.verify(fixture.wheels,**kwargs)
        finally:
            fixture.doCleanups()



class HostPlatformMatchTests(unittest.TestCase):
    def setUp(self):
        fixture=DependencyClosureTests('test_transitive_dependencies_versions_markers_and_extras')
        fixture.setUp()
        self.closure=fixture.approved
        self.closure['roots']['psycopg']=[]
        self.target=dict(format=targetreview.FORMAT,
                         distributions={'psycopg':'1.0','pyjwt':'1.0','cryptography':'1.0'},
                         tags=['py3-none-any'])
        self.observed=(self.closure['environment'].copy(),self.target['tags'][:])

    def test_exact_environment_and_tags(self):
        platformmatch.compare(self.closure,self.target,self.observed)

    def test_each_environment_field_mismatch(self):
        for field in self.closure['environment']:
            with self.subTest(field=field):
                observed=self.observed[0].copy()
                observed[field]+='-changed'
                with self.assertRaisesRegex(ValueError,'marker environment'):
                    platformmatch.compare(self.closure,self.target,(observed,self.observed[1]))

    def test_extra_missing_and_different_tags(self):
        for tags in ([],['cp312-abi3-linux_x86_64'],
                     ['cp312-abi3-linux_x86_64','py3-none-any']):
            with self.subTest(tags=tags):
                with self.assertRaisesRegex(ValueError,'compatibility tags'):
                    platformmatch.compare(self.closure,self.target,(self.observed[0],tags))

    def test_snapshot_uses_trusted_packaging_and_bounded_tags(self):
        from packaging.tags import Tag
        with patch('packaging.markers.default_environment',return_value=self.observed[0]), \
                patch('packaging.tags.sys_tags',return_value=iter([Tag('py3','none','any')])):
            self.assertEqual(platformmatch.snapshot(),self.observed)
        with patch('packaging.markers.default_environment',return_value=self.observed[0]), \
                patch('packaging.tags.sys_tags',return_value=iter(
                    Tag('py3','none','test'+str(i)) for i in range(targetreview.MAX_TAGS+1))):
            with self.assertRaisesRegex(ValueError,'tag budget'):
                platformmatch.snapshot()

    def test_full_chain_and_host_mismatch(self):
        fixture=WheelMetadataReviewTests('test_internal_metadata_matches_approved_bytes_offline')
        fixture.setUp()
        try:
            vr=VulnerabilityEvidenceTests('test_exact_fresh_evidence')
            vr.setUp()
            w=fixture.approval()
            t=review.canonical(self.target)
            c=review.canonical(self.closure)
            vr.report['approvals']={'wheel':bundle.digest(w),'target':bundle.digest(t),
                                    'closure':bundle.digest(c)}
            r=review.canonical(vr.report)
            kwargs=dict(wheel_approval=w,wheel_sha256=bundle.digest(w),
                        target_approval=t,target_sha256=bundle.digest(t),
                        closure_approval=c,closure_sha256=bundle.digest(c),
                        report=r,report_sha256=bundle.digest(r),now=vr.now)
            with patch.object(platformmatch,'snapshot',return_value=self.observed):
                self.assertEqual(platformmatch.verify(fixture.wheels,**kwargs),3)
                (fixture.wheels/'extra.txt').write_text('unexpected')
                with self.assertRaises(ValueError):
                    platformmatch.verify(fixture.wheels,**kwargs)
            with patch.object(platformmatch,'snapshot',return_value=(self.observed[0],[])), \
                    patch.object(vuln,'verify',side_effect=AssertionError('must reject host first')):
                with self.assertRaisesRegex(ValueError,'compatibility tags'):
                    platformmatch.verify(fixture.wheels,**kwargs)
        finally:
            fixture.doCleanups()



class NativeRuntimeReviewTests(unittest.TestCase):
    def setUp(self):
        self.versions={'psycopg':'3.2.1','pyjwt':'2.9.0','cryptography':'44.0.0'}
        self.target=review.canonical(dict(format=targetreview.FORMAT,
                                          distributions=self.versions,tags=['py3-none-any']))
        self.installed=dict(format=review.FORMAT,python='3.12.3',openssl='OpenSSL fixture',
                            distributions=dict(self.versions,pip='24.0'))
        self.native=dict(psycopg_impl='binary',libpq_runtime=160004,libpq_build=160004,
                         stdlib_openssl_number=0x30000000,
                         cryptography_openssl_text='OpenSSL fixture',
                         cryptography_openssl_number=0x30100000)
        self.approved=dict(format=nativereview.FORMAT,target_sha256=bundle.digest(self.target),
                           installed=self.installed,native=self.native)

    def args(self):
        data=review.canonical(self.approved)
        return dict(approval=data,expected_sha256=bundle.digest(data),
                    target_approval=self.target,target_sha256=bundle.digest(self.target))

    def test_exact_approved_native_and_installed_inventory(self):
        with patch.object(review,'current_snapshot',return_value=self.installed), \
                patch.object(nativereview,'native_probe',return_value=self.native), \
                patch('socket.socket',side_effect=AssertionError('no network')), \
                patch('subprocess.Popen',side_effect=AssertionError('no subprocess')):
            self.assertEqual(nativereview.verify(**self.args()),3)

    def test_bad_digest_or_binding_rejected_before_probe(self):
        with patch.object(nativereview,'native_probe',side_effect=AssertionError('no import')):
            kwargs=self.args()
            kwargs['expected_sha256']='0'*64
            with self.assertRaisesRegex(ValueError,'digest'):
                nativereview.verify(**kwargs)
            self.approved['target_sha256']='0'*64
            with self.assertRaisesRegex(ValueError,'binding'):
                nativereview.verify(**self.args())

    def test_installed_inventory_and_target_mismatch_rejected_before_import(self):
        observed=dict(self.installed,distributions=dict(self.installed['distributions'],extra='1.0'))
        with patch.object(review,'current_snapshot',return_value=observed), \
                patch.object(nativereview,'native_probe',side_effect=AssertionError('no import')):
            with self.assertRaisesRegex(ValueError,'installed metadata'):
                nativereview.verify(**self.args())
        self.installed['distributions']['psycopg']='3.2.2'
        with patch.object(review,'current_snapshot',return_value=self.installed), \
                patch.object(nativereview,'native_probe',side_effect=AssertionError('no import')):
            with self.assertRaisesRegex(ValueError,'target distribution'):
                nativereview.verify(**self.args())

    def test_each_native_value_must_match(self):
        for key,value in self.native.items():
            with self.subTest(key=key):
                changed=dict(self.native)
                changed[key]=value+1 if type(value) is int else value+'-different'
                with patch.object(review,'current_snapshot',return_value=self.installed), \
                        patch.object(nativereview,'native_probe',return_value=changed):
                    with self.assertRaisesRegex(ValueError,'native runtime'):
                        nativereview.verify(**self.args())

    def test_invalid_native_approval_types(self):
        for key,value in (('libpq_runtime',True),('libpq_build',0),
                          ('psycopg_impl','unknown'),('cryptography_openssl_text',''),
                          ('stdlib_openssl_number',-1)):
            with self.subTest(key=key):
                saved=self.native[key]
                self.native[key]=value
                try:
                    with patch.object(nativereview,'native_probe',side_effect=AssertionError('no import')):
                        with self.assertRaises(ValueError):
                            nativereview.verify(**self.args())
                finally:
                    self.native[key]=saved

    def test_probe_uses_actual_runtime_apis_and_rejects_bad_metadata(self):
        from types import SimpleNamespace
        pq=SimpleNamespace(__impl__='binary',__build_version__=160004,version=lambda:170002)
        backend=SimpleNamespace(openssl_version_text=lambda:'OpenSSL fixture',
                                openssl_version_number=lambda:0x30100000)
        modules={'psycopg':SimpleNamespace(pq=pq),
                 'cryptography.hazmat.backends.openssl.backend':SimpleNamespace(backend=backend)}
        with patch.dict(sys.modules,modules), patch.object(nativereview.ssl,'OPENSSL_VERSION_NUMBER',0x30000000):
            expected=dict(self.native,libpq_runtime=170002)
            self.assertEqual(nativereview.native_probe(),expected)
            pq.__impl__='unknown'
            with self.assertRaises(ValueError):
                nativereview.native_probe()



class NativeMappingReviewTests(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.path=Path(self.tmp.name).resolve()/'lib fixture.so'
        self.data=b'\x7fELFfixture'
        self.path.write_bytes(self.data)
        self.name=str(self.path)
        self.identity=mappedreview.identity(self.path.stat())
        self.entries={self.name:dict(size=len(self.data),sha256=bundle.digest(self.data))}
        self.approved=dict(format=mappedreview.FORMAT,native_sha256='a'*64,files=self.entries)

    def args(self):
        data=review.canonical(self.approved)
        return dict(approval=data,expected_sha256=bundle.digest(data),
                    native_approval=b'fixture',native_sha256='a'*64,
                    target_approval=b'fixture',target_sha256='b'*64)

    def maps(self, suffix=None):
        major,minor,inode=self.identity
        row=f'1000-2000 r-xp 00000000 {major:x}:{minor:x} {inode} {self.name}'
        return (row+(suffix or '')+'\n2000-3000 r-xp 00000000 00:00 0 [vdso]\n').encode()

    def test_parse_realistic_maps_and_duplicate_segments(self):
        data=self.maps()+self.maps()
        self.assertEqual(mappedreview.parse_maps(data),{self.name:self.identity})

    def test_reject_deleted_anonymous_writable_and_conflicting_mappings(self):
        cases=(self.maps(' (deleted)'),
               b'1000-2000 r-xp 00000000 00:00 0\n',
               self.maps().replace(b'r-xp',b'rwxp'),
               self.maps()+self.maps().replace(
                   str(self.identity[2]).encode()+b' ',
                   str(self.identity[2]+1).encode()+b' ',1))
        for data in cases:
            with self.subTest(data=data):
                with self.assertRaises(ValueError):
                    mappedreview.parse_maps(data)

    def test_hash_real_file_and_reject_mutation_and_wrong_identity(self):
        mappedreview.verify_file(self.name,self.entries[self.name],self.identity)
        self.path.write_bytes(b'\x7fELFchanged')
        with self.assertRaisesRegex(ValueError,'digest mismatch'):
            mappedreview.verify_file(self.name,self.entries[self.name],self.identity)
        with self.assertRaisesRegex(ValueError,'identity'):
            mappedreview.verify_file(self.name,self.entries[self.name],
                                     (*self.identity[:2],self.identity[2]+1))

    def test_reject_symlink_and_non_elf(self):
        link=self.path.with_name('alias.so')
        link.symlink_to(self.path)
        with self.assertRaisesRegex(ValueError,'noncanonical'):
            mappedreview.verify_file(str(link),self.entries[self.name],self.identity)
        self.path.write_bytes(b'not an ELF')
        with self.assertRaisesRegex(ValueError,'non-ELF'):
            mappedreview.verify_file(self.name,dict(size=10,sha256=bundle.digest(b'not an ELF')),
                                     self.identity)

    def test_bad_approval_and_binding_rejected_before_native_import(self):
        with patch.object(nativereview,'verify',side_effect=AssertionError('no native probe')):
            kwargs=self.args()
            kwargs['expected_sha256']='0'*64
            with self.assertRaisesRegex(ValueError,'digest'):
                mappedreview.verify(**kwargs)
            self.approved['native_sha256']='c'*64
            with self.assertRaisesRegex(ValueError,'binding'):
                mappedreview.verify(**self.args())

    def test_complete_inventory_and_reject_changes(self):
        observed={self.name:self.identity}
        with patch.object(nativereview,'verify',return_value=3) as prior, \
                patch.object(mappedreview,'read_maps',return_value=observed), \
                patch('socket.socket',side_effect=AssertionError('no network')), \
                patch('subprocess.Popen',side_effect=AssertionError('no subprocess')):
            self.assertEqual(mappedreview.verify(**self.args()),1)
            prior.assert_called_once()
        with patch.object(nativereview,'verify',return_value=3), \
                patch.object(mappedreview,'read_maps',return_value={}):
            with self.assertRaisesRegex(ValueError,'inventory mismatch'):
                mappedreview.verify(**self.args())
        with patch.object(nativereview,'verify',return_value=3), \
                patch.object(mappedreview,'read_maps',side_effect=[observed,{}]):
            with self.assertRaisesRegex(ValueError,'changed during review'):
                mappedreview.verify(**self.args())



class InstalledFilesReviewTests(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root=Path(self.tmp.name).resolve()/'site-packages'
        self.root.mkdir()
        self.pkg=self.root/'sample'
        self.pkg.mkdir()
        self.file=self.pkg/'__init__.py'
        self.data=b'VALUE = 1\n'
        self.file.write_bytes(self.data)
        self.empty=self.pkg/'py.typed'
        self.empty.write_bytes(b'')
        self.approved=dict(format=installedreview.FORMAT,mappings_sha256='a'*64,
                           roots=[str(self.root)],directories=sorted([str(self.root),str(self.pkg)]),
                           files={str(self.file):dict(size=len(self.data),sha256=bundle.digest(self.data)),
                                  str(self.empty):dict(size=0,sha256=bundle.digest(b''))})

    def args(self):
        data=review.canonical(self.approved)
        return dict(approval=data,expected_sha256=bundle.digest(data),mappings_approval=b'fixture',
                    mappings_sha256='a'*64,native_approval=b'fixture',native_sha256='b'*64,
                    target_approval=b'fixture',target_sha256='c'*64)

    def check(self):
        with patch.object(installedreview,'current_roots',return_value=[str(self.root)]), \
                patch.object(mappedreview,'verify',return_value=1):
            return installedreview.verify(**self.args())

    def test_exact_inventory_and_empty_file(self):
        with patch('socket.socket',side_effect=AssertionError('no network')), \
                patch('subprocess.Popen',side_effect=AssertionError('no subprocess')):
            self.assertEqual(self.check(),2)

    def test_modified_missing_and_extra_files(self):
        self.file.write_bytes(b'VALUE = 2\n')
        with self.assertRaisesRegex(ValueError,'digest mismatch'):
            self.check()
        self.file.write_bytes(self.data)
        self.empty.unlink()
        with self.assertRaisesRegex(ValueError,'inventory mismatch'):
            self.check()
        self.empty.write_bytes(b'')
        (self.pkg/'unexpected.py').write_bytes(b'')
        with self.assertRaisesRegex(ValueError,'inventory mismatch'):
            self.check()

    def test_reject_links_and_extra_directory(self):
        link=self.pkg/'alias'
        link.symlink_to(self.file)
        with self.assertRaisesRegex(ValueError,'link or special'):
            self.check()
        link.unlink()
        os.link(self.file,link)
        with self.assertRaisesRegex(ValueError,'link or special'):
            self.check()
        link.unlink()
        link.mkdir()
        with self.assertRaisesRegex(ValueError,'inventory mismatch'):
            self.check()

    def test_reject_bad_digest_binding_and_parent(self):
        kwargs=self.args()
        kwargs['expected_sha256']='0'*64
        with self.assertRaisesRegex(ValueError,'digest'):
            installedreview.verify(**kwargs)
        self.approved['mappings_sha256']='0'*64
        with self.assertRaisesRegex(ValueError,'binding'):
            self.check()
        self.approved['mappings_sha256']='a'*64
        self.approved['files'][str(self.root.parent/'outside')]=dict(size=0,sha256='0'*64)
        with self.assertRaisesRegex(ValueError,'entry'):
            self.check()

    def test_native_gate_not_called_until_files_verified(self):
        self.file.write_bytes(b'VALUE = 2\n')
        with patch.object(installedreview,'current_roots',return_value=[str(self.root)]), \
                patch.object(mappedreview,'verify',side_effect=AssertionError('premature native imports')):
            with self.assertRaisesRegex(ValueError,'digest mismatch'):
                installedreview.verify(**self.args())

    def test_reject_change_during_native_review(self):
        def change(**kwargs):
            self.file.write_bytes(b'changed')
            return 1
        with patch.object(installedreview,'current_roots',return_value=[str(self.root)]), \
                patch.object(mappedreview,'verify',side_effect=change):
            with self.assertRaisesRegex(ValueError,'changed during native review'):
                installedreview.verify(**self.args())

    def test_manifest_read_and_symlink_rejected(self):
        data=review.canonical(self.approved)
        path=self.root.parent/'approval.json'
        path.write_bytes(data)
        self.assertEqual(installedreview.read_manifest(str(path)),data)
        link=path.with_name('alias.json')
        link.symlink_to(path)
        with self.assertRaises(ValueError):
            installedreview.read_manifest(str(link))



class ExternalStartupPreflightTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.prefix = Path(self.tmp.name).resolve() / 'venv'
        version = f'python{sys.version_info.major}.{sys.version_info.minor}'
        self.root = self.prefix / 'lib' / version / 'site-packages'
        self.root.mkdir(parents=True)
        self.cfg = self.prefix / 'pyvenv.cfg'
        self.cfg.write_bytes(b'include-system-site-packages = false\n')
        self.file = self.root / 'sample.py'
        self.file.write_bytes(b'VALUE = 1\n')

    def args(self):
        files = {}
        dirs = [str(self.root)]
        for path in self.root.rglob('*'):
            if path.is_dir():
                dirs.append(str(path))
            else:
                data = path.read_bytes()
                files[str(path)] = dict(size=len(data), sha256=bundle.digest(data))
        approved = dict(format=installedreview.FORMAT, mappings_sha256='a'*64,
                        roots=[str(self.root)], directories=sorted(dirs), files=files)
        data = review.canonical(approved)
        return dict(venv=str(self.prefix), config_sha256=bundle.digest(self.cfg.read_bytes()),
                    approval=data, expected_sha256=bundle.digest(data), mappings_sha256='a'*64)

    def check(self, args=None):
        with patch.object(startupreview, 'external_context'), \
                patch.object(mappedreview, 'verify', side_effect=AssertionError('native imports forbidden')), \
                patch('socket.socket', side_effect=AssertionError('no network')), \
                patch('subprocess.Popen', side_effect=AssertionError('no subprocess')):
            return startupreview.verify(**(self.args() if args is None else args))

    def test_exact_external_inventory_and_standard_lib64_alias(self):
        (self.prefix / 'lib64').symlink_to(self.prefix / 'lib', target_is_directory=True)
        self.assertEqual(self.check(), 1)

    def test_changed_or_unsafe_config_rejected(self):
        args = self.args()
        self.cfg.write_bytes(b'include-system-site-packages = true\n')
        with self.assertRaisesRegex(ValueError, 'configuration digest'):
            self.check(args)
        with self.assertRaisesRegex(ValueError, 'system site packages'):
            self.check()
        self.cfg.write_bytes(b'include-system-site-packages = false\ninclude-system-site-packages = false\n')
        with self.assertRaisesRegex(ValueError, 'system site packages'):
            self.check()

    def test_approved_pth_still_rejected(self):
        (self.root / 'startup.pth').write_bytes(b'import sample\n')
        with self.assertRaisesRegex(ValueError, 'startup hook'):
            self.check()

    def test_approved_customization_module_and_package_rejected(self):
        path = self.root / 'sitecustomize.py'
        path.write_bytes(b'pass\n')
        with self.assertRaisesRegex(ValueError, 'startup hook'):
            self.check()
        path.unlink()
        (self.root / 'usercustomize').mkdir()
        with self.assertRaisesRegex(ValueError, 'startup hook'):
            self.check()

    def test_unapproved_and_modified_files_rejected(self):
        args = self.args()
        self.file.write_bytes(b'VALUE = 2\n')
        with self.assertRaisesRegex(ValueError, 'digest mismatch'):
            self.check(args)
        self.file.write_bytes(b'VALUE = 1\n')
        (self.root / 'extra.py').write_bytes(b'')
        with self.assertRaisesRegex(ValueError, 'inventory mismatch'):
            self.check(args)

    def test_external_context_rejects_candidate_path(self):
        from types import SimpleNamespace
        with patch.object(sys, 'flags', SimpleNamespace(isolated=1, no_site=1)), \
                patch.object(sys, 'dont_write_bytecode', True), \
                patch.object(sys, 'path', [str(self.root)]):
            with self.assertRaisesRegex(ValueError, 'overlaps candidate'):
                startupreview.external_context(self.prefix)

    def test_escaping_lib_alias_rejected(self):
        outside = self.prefix.parent / 'other'
        version = f'python{sys.version_info.major}.{sys.version_info.minor}'
        (outside / version / 'site-packages').mkdir(parents=True)
        (self.prefix / 'lib64').symlink_to(outside, target_is_directory=True)
        with self.assertRaisesRegex(ValueError, 'invalid candidate'):
            self.check()



class InterpreterEntrypointTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.prefix = Path(self.tmp.name).resolve() / 'venv'
        self.bin = self.prefix / 'bin'
        self.bin.mkdir(parents=True)
        self.binary = self.prefix.parent / 'reviewed-python'
        self.data = b'fixture-interpreter-not-executable-code'
        self.binary.write_bytes(self.data)
        self.binary.chmod(0o755)
        for name in entryreview.entrypoint_names():
            (self.bin / name).symlink_to(self.binary)
        self.approved = dict(format=entryreview.FORMAT, venv=str(self.prefix),
                             config_sha256='b'*64, installed_sha256='c'*64,
                             entrypoints={name: dict(link=str(self.binary), resolved=str(self.binary))
                                          for name in entryreview.entrypoint_names()},
                             files={str(self.binary): dict(size=len(self.data),
                                                           sha256=bundle.digest(self.data))})

    def args(self):
        data = review.canonical(self.approved)
        return dict(venv=str(self.prefix), config_sha256='b'*64, approval=b'fixture',
                    expected_sha256='c'*64, mappings_sha256='d'*64,
                    interpreter_approval=data, interpreter_sha256=bundle.digest(data))

    def check(self, args=None, side_effect=None):
        with patch.object(startupreview, 'external_context'), \
                patch.object(startupreview, 'verify', return_value=1, side_effect=side_effect), \
                patch('socket.socket', side_effect=AssertionError('no network')), \
                patch('subprocess.Popen', side_effect=AssertionError('no candidate execution')):
            return entryreview.verify(**(self.args() if args is None else args))

    def test_exact_symlinks_and_file(self):
        self.assertEqual(self.check(), 1)

    def test_regular_copy_supported(self):
        path = self.bin / 'python'
        path.unlink()
        path.write_bytes(self.data)
        path.chmod(0o755)
        self.approved['entrypoints']['python'] = dict(link=None, resolved=str(path))
        self.approved['files'][str(path)] = dict(size=len(self.data), sha256=bundle.digest(self.data))
        self.assertEqual(self.check(), 1)

    def test_modified_binary_before_preflight(self):
        self.binary.write_bytes(b'X' * len(self.data))
        with self.assertRaisesRegex(ValueError, 'digest mismatch'):
            self.check(side_effect=AssertionError('premature preflight'))

    def test_retargeted_link_even_to_same_file(self):
        path = self.bin / 'python'
        path.unlink()
        path.symlink_to('../../reviewed-python')
        with self.assertRaisesRegex(ValueError, 'entrypoint mismatch'):
            self.check()

    def test_nonexecutable_or_missing_entrypoint(self):
        self.binary.chmod(0o644)
        with self.assertRaisesRegex(ValueError, 'regular executable'):
            self.check()
        self.binary.chmod(0o755)
        (self.bin / 'python3').unlink()
        with self.assertRaises(FileNotFoundError):
            self.check()

    def test_invalid_approval_binding_and_coverage(self):
        args = self.args()
        args['interpreter_sha256'] = '0'*64
        with self.assertRaisesRegex(ValueError, 'approval digest'):
            self.check(args)
        self.approved['installed_sha256'] = 'e'*64
        with self.assertRaisesRegex(ValueError, 'prior binding'):
            self.check()
        self.approved['installed_sha256'] = 'c'*64
        self.approved['files']['/unrelated'] = dict(size=4, sha256='0'*64)
        with self.assertRaisesRegex(ValueError, 'file coverage'):
            self.check()

    def test_change_during_preflight(self):
        def change(**kwargs):
            self.binary.write_bytes(b'changed')
            return 1
        with self.assertRaisesRegex(ValueError, 'changed during preflight'):
            self.check(side_effect=change)



class StdlibReviewTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name).resolve()
        self.prefix = self.base / 'venv'
        self.prefix.mkdir()
        self.root = self.base / 'lib' / f'python{sys.version_info.major}.{sys.version_info.minor}'
        self.root.mkdir(parents=True)
        self.data = b'# reviewed fixture\n'
        for name in stdlibreview.REQUIRED:
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(self.data)
        self.approved = dict(format=stdlibreview.FORMAT, venv=str(self.prefix),
                             interpreter_sha256='a'*64, roots=[str(self.root)],
                             directories=sorted([str(self.root)] + [str(p) for p in self.root.rglob('*')
                                                                     if p.is_dir()]),
                             files={str(p): dict(size=len(self.data), sha256=bundle.digest(self.data))
                                    for p in self.root.rglob('*') if p.is_file()})

    def args(self):
        data = review.canonical(self.approved)
        return dict(venv=str(self.prefix), config_sha256='b'*64, approval=b'fixture',
                    expected_sha256='c'*64, mappings_sha256='d'*64,
                    interpreter_approval=b'fixture', interpreter_sha256='a'*64,
                    stdlib_approval=data, stdlib_sha256=bundle.digest(data))

    def check(self, args=None, side_effect=None):
        with patch.object(startupreview, 'external_context'), \
                patch.object(entryreview, 'verify', return_value=1, side_effect=side_effect), \
                patch('socket.socket', side_effect=AssertionError('no network')), \
                patch('subprocess.Popen', side_effect=AssertionError('no candidate execution')):
            return stdlibreview.verify(**(self.args() if args is None else args))

    def test_exact_inventory(self):
        self.assertEqual(self.check(), 1)

    def test_modified_file_before_interpreter_review(self):
        (self.root / 'os.py').write_bytes(b'X' * len(self.data))
        with self.assertRaisesRegex(ValueError, 'digest mismatch'):
            self.check(side_effect=AssertionError('premature interpreter review'))

    def test_missing_and_extra_files_or_directories(self):
        path = self.root / 'os.py'
        path.unlink()
        with self.assertRaisesRegex(ValueError, 'inventory mismatch'):
            self.check()
        path.write_bytes(self.data)
        extra = self.root / 'extra'
        extra.mkdir()
        with self.assertRaisesRegex(ValueError, 'inventory mismatch'):
            self.check()
        extra.rmdir()
        extra.write_bytes(b'')
        with self.assertRaisesRegex(ValueError, 'inventory mismatch'):
            self.check()

    def test_links_rejected(self):
        (self.root / 'alias').symlink_to(self.root / 'os.py')
        with self.assertRaisesRegex(ValueError, 'link or special'):
            self.check()

    def test_digest_and_interpreter_binding(self):
        args = self.args()
        args['stdlib_sha256'] = '0'*64
        with self.assertRaisesRegex(ValueError, 'approval digest'):
            self.check(args)
        self.approved['interpreter_sha256'] = 'e'*64
        with self.assertRaisesRegex(ValueError, 'interpreter binding'):
            self.check()

    def test_required_files_and_overlapping_roots(self):
        entry = self.approved['files'].pop(str(self.root / 'site.py'))
        with self.assertRaisesRegex(ValueError, 'missing required'):
            self.check()
        self.approved['files'][str(self.root / 'site.py')] = entry
        replacement = str(self.prefix / self.root.name)
        self.approved['roots'] = [replacement]
        self.approved['directories'] = sorted(p.replace(str(self.root), replacement, 1)
                                              for p in self.approved['directories'])
        self.approved['files'] = {p.replace(str(self.root), replacement, 1): e
                                  for p, e in self.approved['files'].items()}
        with self.assertRaisesRegex(ValueError, 'overlapping stdlib root'):
            self.check()

    def test_change_during_interpreter_review(self):
        def change(**kwargs):
            (self.root / 'os.py').write_bytes(b'changed')
            return 1
        with self.assertRaisesRegex(ValueError, 'changed during interpreter review'):
            self.check(side_effect=change)


if __name__=='__main__':
    unittest.main()
