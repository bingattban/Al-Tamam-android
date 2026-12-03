"""Offline unit template contract: no service installation or host mutation."""
import configparser
import contextlib
import io
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'server'))
import pilot_host_unit as host


class HostUnitTests(unittest.TestCase):
    def setUp(self):
        self.ref='x'*20
        self.unit=host.render_unit(self.ref)
        parser=configparser.ConfigParser(interpolation=None,strict=True)
        parser.read_string(self.unit)
        self.parser=parser
        self.service=parser['Service']

    def test_fixed_identity_and_explicit_project(self):
        self.assertEqual(self.service['User'],'altamam-pilot')
        self.assertEqual(self.service['Group'],'altamam-pilot')
        self.assertEqual(self.service['ExecStart'],
            '/opt/altamam-pilot/venv/bin/python -I /opt/altamam-pilot/server/cloud_pilot_launch.py run-reviewed /var/lib/altamam-pilot '+self.ref)
        self.assertEqual(self.service['StateDirectory'],'altamam-pilot')
        self.assertEqual(self.service['StateDirectoryMode'],'0700')
        self.assertEqual(self.service['UMask'],'0077')
        self.assertEqual(self.service['ReadWritePaths'],'/var/lib/altamam-pilot')

    def test_supervisor_owns_graceful_stop_and_cgroup_kill(self):
        self.assertEqual(self.service['Type'],'exec')
        self.assertEqual(self.service['Restart'],'no')
        self.assertEqual(self.service['KillMode'],'mixed')
        self.assertEqual(self.service['KillSignal'],'SIGTERM')
        self.assertEqual(self.service['SendSIGKILL'],'yes')
        self.assertEqual(self.service['TimeoutStopSec'],'40s')
        self.assertNotIn('Install',self.parser)
        self.assertNotIn('ExecStartPre',self.service)
        self.assertNotIn('ExecStop',self.service)

    def test_host_containment_and_network_scope(self):
        for key in ('NoNewPrivileges','ProtectHome','PrivateTmp','PrivateDevices',
                    'ProtectKernelTunables','ProtectKernelModules','ProtectKernelLogs',
                    'ProtectControlGroups','ProtectClock','RestrictSUIDSGID','RestrictNamespaces','LockPersonality'):
            self.assertEqual(self.service[key],'yes',key)
        self.assertEqual(self.service['ProtectSystem'],'strict')
        self.assertEqual(self.service['CapabilityBoundingSet'],'')
        self.assertEqual(self.service['AmbientCapabilities'],'')
        self.assertEqual(self.service['RestrictAddressFamilies'],'AF_UNIX AF_INET AF_INET6')
        self.assertNotIn('PrivateNetwork',self.service)
        self.assertNotIn('EnvironmentFile',self.service)
        self.assertNotIn('LoadCredential',self.service)
        self.assertEqual(self.service['Environment'],'LANG=C.UTF-8 LC_ALL=C.UTF-8')
        self.assertEqual(self.service['StandardInput'],'null')
        self.assertEqual(self.service['TasksMax'],'64')

    def test_reject_injection_or_unapproved_format(self):
        for value in (None,True,'x'*19,'X'*20,'x'*21,'x'*20+'\nExecStart=/bin/sh',
                      'x'*19+'%', 'https://example.com', 'x'*20+' '):
            with self.subTest(value=value),self.assertRaises(ValueError):
                host.render_unit(value)

    def test_cli_prints_only_and_does_not_install(self):
        output=io.StringIO()
        with contextlib.redirect_stdout(output),patch('subprocess.run') as run,patch('subprocess.Popen') as popen:
            self.assertEqual(host.main(['--project-ref',self.ref]),0)
            run.assert_not_called()
            popen.assert_not_called()
        self.assertEqual(output.getvalue(),self.unit)

    def test_same_input_is_deterministic(self):
        self.assertEqual(host.render_unit(self.ref),self.unit)
        self.assertEqual(host.render_unit('y'*20),self.unit.replace(self.ref,'y'*20))


if __name__=='__main__':
    unittest.main()
