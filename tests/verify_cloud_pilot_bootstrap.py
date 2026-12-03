"""Private local provisioning, TLS snapshots and bootstrap composition."""
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'server'))


@unittest.skipUnless(importlib.util.find_spec('jwt') and importlib.util.find_spec('cryptography'),
                     'JWT dependencies required by PostgreSQL acceptance')
class BootstrapTests(unittest.TestCase):
    def setUp(self):
        import cloud_pilot_bootstrap as boot
        self.boot=boot
        tmp=tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.directory=Path(tmp.name)
        self.env=patch.dict(os.environ, {k:v for k,v in os.environ.items()
                                        if not k.upper().startswith('PG') and k.upper() not in
                                        ('SSL_CERT_FILE','SSL_CERT_DIR','SSLKEYLOGFILE','OPENSSL_CONF',
                                         'OPENSSL_MODULES','OPENSSL_CONF_INCLUDE')},clear=True)
        self.env.start()
        self.addCleanup(self.env.stop)
        cert=self.directory/'https-chain.pem'
        key=self.directory/'https-key.pem'
        # Independent disposable roots: PostgreSQL trust must never implicitly
        # authorize the HTTPS server. Sign a non-CA leaf under the HTTPS root.
        for name in ('postgres-root.crt','https-root.pem'):
            ca=self.directory/name
            ca_key=self.directory/(name+'.key')
            subprocess.run(['openssl','req','-x509','-newkey','rsa:2048','-nodes',
                            '-keyout',str(ca_key),'-out',str(ca),'-days','2',
                            '-subj','/CN='+name,'-addext','basicConstraints=critical,CA:TRUE',
                            '-addext','keyUsage=critical,keyCertSign,cRLSign'],
                           check=True,capture_output=True,timeout=15)
            ca.chmod(0o600)
        csr=self.directory/'fixture.csr'
        ext=self.directory/'fixture.ext'
        ext.write_text('basicConstraints=critical,CA:FALSE\nsubjectAltName=DNS:pilot.example\n'
                       'extendedKeyUsage=serverAuth\nkeyUsage=critical,digitalSignature,keyEncipherment\n')
        subprocess.run(['openssl','req','-new','-newkey','rsa:2048','-nodes',
                        '-keyout',str(key),'-out',str(csr),'-subj','/CN=pilot.example'],
                       check=True,capture_output=True,timeout=15)
        subprocess.run(['openssl','x509','-req','-in',str(csr),'-CA',str(self.directory/'https-root.pem'),
                        '-CAkey',str(self.directory/'https-root.pem.key'),'-set_serial','1',
                        '-out',str(cert),'-days','1','-sha256','-extfile',str(ext)],
                       check=True,capture_output=True,timeout=15)
        for name in ('postgres-root.crt.key','https-root.pem.key','fixture.csr','fixture.ext'):
            (self.directory/name).unlink()
        cert.chmod(0o600)
        key.chmod(0o600)
        self.write('database-review.json',json.dumps(dict(
            version=1,project_ref='x'*20,catalog_sha256='a'*64,
            privileges=[['schema','at_pilot_exec','at_pilot_exec','','USAGE',False],
                        ['routine','at_pilot_exec','fence_normal','fixture','EXECUTE',False],
                        ['routine','at_pilot_exec','fence_override','fixture','EXECUTE',False]]
        )).encode())
        self.config=dict(project_ref='x'*20, authority='pilot.example',port=8443,
                         ca_sha256=self.digest('postgres-root.crt'),
                         certificate_sha256=self.digest('https-chain.pem'),
                         key_sha256=self.digest('https-key.pem'),
                         https_ca_sha256=self.digest('https-root.pem'),
                         review_sha256=self.digest('database-review.json'))
        self.save_config()

    def write(self,name,data):
        path=self.directory/name
        path.write_bytes(data)
        path.chmod(0o600)
        return path

    def digest(self,name):
        return hashlib.sha256((self.directory/name).read_bytes()).hexdigest()

    def save_config(self):
        self.write('pilot.json',json.dumps(self.config).encode())

    def load(self):
        return self.boot.load_local(str(self.directory))

    def test_local_check_without_network_or_password(self):
        with patch('socket.create_connection',side_effect=AssertionError('no network')) as dial, \
                patch('socket.socket',side_effect=AssertionError('no socket')):
            config,plan,context=self.load()
        dial.assert_not_called()
        self.assertEqual(config,self.config)
        self.assertFalse(plan['network_enabled'])
        self.assertFalse((self.directory/'database-password').exists())
        self.assertEqual(context.minimum_version.name,'TLSv1_2')
        self.assertFalse(list(self.directory.glob('pilot-tls-*')))

    def test_pinned_valid_certificate_for_wrong_authority_is_rejected(self):
        self.config['authority']='other.example'
        self.save_config()
        with self.assertRaises(self.boot.PilotConfigRejected):
            self.load()

    def test_independently_pinned_wrong_ca_is_rejected(self):
        self.write('https-root.pem',(self.directory/'postgres-root.crt').read_bytes())
        self.config['https_ca_sha256']=self.digest('https-root.pem')
        self.save_config()
        with self.assertRaises(self.boot.PilotConfigRejected):
            self.load()

    def test_https_root_digest_mismatch_and_missing_file_rejected(self):
        root=self.directory/'https-root.pem'
        original=root.read_bytes()
        self.write('https-root.pem',original+b'\n')
        with self.assertRaises(self.boot.PilotConfigRejected):
            self.load()
        root.unlink()
        with self.assertRaises(self.boot.PilotConfigRejected):
            self.load()

    def test_bad_config_rejected(self):
        original=dict(self.config)
        for change in ({'port':443},{'port':True},{'authority':'*.example'},
                       {'project_ref':'evil.invalid'},{'extra':True},
                       {'key_sha256':'0'*64}):
            with self.subTest(change=change):
                self.config=dict(original,**change)
                self.save_config()
                with self.assertRaises(self.boot.PilotConfigRejected):
                    self.load()
        self.config=original
        self.save_config()
        self.write('pilot.json',b'{"port":8443,"port":8444}')
        with self.assertRaises(self.boot.PilotConfigRejected):
            self.load()

    def test_private_files_reject_modes_links_and_mismatch(self):
        key=self.directory/'https-key.pem'
        key.chmod(0o644)
        with self.assertRaises(self.boot.PilotConfigRejected):
            self.load()
        key.chmod(0o600)
        renamed=key.with_name('renamed.pem')
        key.rename(renamed)
        key.symlink_to(renamed)
        with self.assertRaises(self.boot.PilotConfigRejected):
            self.load()
        key.unlink()
        renamed.rename(key)
        key.write_bytes(key.read_bytes()+b'changed')
        with self.assertRaises(self.boot.PilotConfigRejected):
            self.load()

    def test_password_read_is_deferred_and_rejects_insecure_input(self):
        provider=self.boot.password_provider(str(self.directory))
        with self.assertRaises(self.boot.PilotConfigRejected):
            provider()
        path=self.write('database-password',b'synthetic-only')
        self.assertEqual(provider(),'synthetic-only')
        path.chmod(0o644)
        with self.assertRaises(self.boot.PilotConfigRejected):
            provider()
        self.write('database-password',b'synthetic\n')
        with self.assertRaises(self.boot.PilotConfigRejected):
            provider()

    def test_child_composes_loopback_only_and_no_implicit_connection(self):
        connector=Mock()
        with patch.object(self.boot,'PilotConnectionFactory') as factory, \
                patch.object(self.boot,'review_connection') as review, \
                patch.object(self.boot,'PilotRuntime') as runtime, \
                patch.object(self.boot.socket,'socket') as sock, \
                patch.object(self.boot,'PilotListener') as listener, \
                patch.object(self.boot,'run_signal_child',return_value=0) as run:
            self.assertEqual(self.boot.run_reviewed_child(str(self.directory),expected_project_ref='x'*20,
                               watchdog_fd=5,connector=connector),0)
            review.assert_called_once()
            self.assertIs(review.call_args.args[0],factory.return_value)
            sock.return_value.bind.assert_called_once_with(('127.0.0.1',8443))
            sock.return_value.listen.assert_called_once_with(8)
            self.assertIs(runtime.call_args.kwargs['connector'],connector)
            listener.assert_called_once()
            run.assert_called_once_with(runtime.return_value,listener.return_value,watchdog_fd=5)
        connector.assert_not_called()

    def test_missing_or_changed_review_rejected_offline(self):
        path=self.directory/'database-review.json'
        self.write(path.name,path.read_bytes()+b' ')
        with self.assertRaises(self.boot.PilotConfigRejected):
            self.load()
        path.unlink()
        with self.assertRaises(self.boot.PilotConfigRejected):
            self.load()

    def test_failed_review_prevents_runtime_and_listener(self):
        with patch.object(self.boot,'PilotConnectionFactory'), \
                patch.object(self.boot,'review_connection',side_effect=self.boot.PilotConfigRejected('rejected')), \
                patch.object(self.boot,'PilotRuntime') as runtime, \
                patch.object(self.boot.socket,'socket') as sock:
            self.assertEqual(self.boot.run_reviewed_child(str(self.directory),expected_project_ref='x'*20,
                             watchdog_fd=5,connector=Mock()),1)
            runtime.assert_not_called()
            sock.assert_not_called()

    def test_explicit_project_mismatch_rejects_before_connection(self):
        with patch.object(self.boot,'PilotConnectionFactory') as factory, \
                patch.object(self.boot,'PilotRuntime') as runtime, \
                patch.object(self.boot.socket,'socket') as sock:
            self.assertEqual(self.boot.run_reviewed_child(str(self.directory),
                             expected_project_ref='y'*20,watchdog_fd=5,connector=Mock()),1)
            factory.assert_not_called()
            runtime.assert_not_called()
            sock.assert_not_called()

    def test_bind_failure_closes_runtime_and_socket(self):
        with patch.object(self.boot,'PilotConnectionFactory') as factory, \
                patch.object(self.boot,'review_connection') as review, \
                patch.object(self.boot,'PilotRuntime') as runtime, \
                patch.object(self.boot.socket,'socket') as sock, \
                patch.object(self.boot,'run_signal_child') as run:
            sock.return_value.bind.side_effect=OSError('private bind failure')
            self.assertEqual(self.boot.run_reviewed_child(str(self.directory),expected_project_ref='x'*20,
                               watchdog_fd=5,connector=Mock()),1)
            sock.return_value.close.assert_called_once()
            runtime.return_value.shutdown.assert_called_once_with(timeout_ms=0)
            run.assert_not_called()


if __name__=='__main__':
    unittest.main()
