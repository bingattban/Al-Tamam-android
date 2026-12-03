"""Offline launcher contract tests; no cloud connection or service activation."""
import importlib.util
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import Mock,patch

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'server'))


@unittest.skipUnless(importlib.util.find_spec('jwt') and importlib.util.find_spec('cryptography'),
                     'JWT dependencies required by PostgreSQL acceptance')
class LauncherTests(unittest.TestCase):
    def setUp(self):
        import cloud_pilot_launch as launch
        self.m=launch
        self.ref='x'*20
        tmp=tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.directory=tmp.name

    def test_fixed_isolated_supervision_and_minimal_environment(self):
        stop=Mock(return_value=False)
        with patch.object(self.m,'check_launch'), \
                patch.dict(os.environ,{'PGPASSWORD':'synthetic-secret','PYTHONPATH':'/untrusted'},clear=True), \
                patch.object(self.m,'supervise') as supervise:
            self.assertIs(self.m.launch(self.directory,self.ref,stop_requested=stop),supervise.return_value)
            supervise.assert_called_once_with(
                [sys.executable,'-I',str(self.m.SCRIPT),'--child',self.directory,self.ref],
                env={'LANG':'C.UTF-8','LC_ALL':'C.UTF-8'},stop_requested=stop,
                startup_ms=60000,heartbeat_ms=20000,shutdown_ms=30000,kill_wait_ms=2000)

    def test_root_and_inherited_pipe_rejected(self):
        with patch.object(self.m.os,'geteuid',return_value=0), \
                patch.object(self.m,'supervise') as supervise:
            with self.assertRaises(Exception):
                self.m.launch(self.directory,self.ref,stop_requested=lambda:False)
            supervise.assert_not_called()
        with patch.object(self.m,'check_launch'),patch.dict(os.environ,{self.m.HEARTBEAT_FD:'5'}), \
                patch.object(self.m,'supervise') as supervise:
            with self.assertRaises(Exception):
                self.m.launch(self.directory,self.ref,stop_requested=lambda:False)
            supervise.assert_not_called()

    def test_missing_or_read_only_child_pipe_rejected(self):
        read,write=os.pipe()
        try:
            for value in ('','1',str(read)):
                with patch.object(self.m,'check_launch'), \
                        patch.dict(os.environ,{self.m.HEARTBEAT_FD:value},clear=True):
                    with self.assertRaises(Exception):
                        self.m.child_entry(self.directory,self.ref)
        finally:
            os.close(read)
            os.close(write)

    def test_supervisor_failure_not_success_and_handlers_restored(self):
        import signal
        from cloud_pilot_supervisor import SupervisionResult
        original={sig:signal.getsignal(sig) for sig in (signal.SIGINT,signal.SIGTERM)}
        for result,code in ((SupervisionResult('stopped',0,False),0),
                            (SupervisionResult('heartbeat-timeout',-9,True),1),
                            (SupervisionResult('unexpected-exit',0,False),1)):
            with patch.object(self.m,'launch',return_value=result),patch('builtins.print'):
                self.assertEqual(self.m.main(['run-reviewed',self.directory,self.ref]),code)
            self.assertEqual(original,{sig:signal.getsignal(sig) for sig in original})


if __name__=='__main__':
    unittest.main()
