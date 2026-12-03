"""Explicit foreground Linux pilot launcher; never called by app or CI deployment.

Run only after independent host, project, certificate and database review.
No automatic restart, schema provisioning or external bind. A trusted OS
service manager must contain the entire process tree and protect code/state.
"""
import argparse
import fcntl
import os
from pathlib import Path
import re
import signal
import stat
import sys

# -I suppresses environment/user-site imports; this fixed reviewed source
# directory is needed for sibling modules. Operator must protect it from writes.
SCRIPT = Path(__file__).resolve()
sys.path.insert(0,str(SCRIPT.parent))

from cloud_pilot_supervisor import supervise, HEARTBEAT_FD
from cloud_pilot_plan import SOURCE_ROOT, require
from cloud_pilot_child import SignalStop

CHILD_ENV = {'LANG':'C.UTF-8','LC_ALL':'C.UTF-8'}
BUDGET = dict(startup_ms=60000,heartbeat_ms=20000,shutdown_ms=30000,kill_wait_ms=2000)


def check_launch(directory, project_ref):
    require(sys.platform=='linux' and os.geteuid()!=0 and os.geteuid()==os.getuid())
    require(type(project_ref) is str and re.fullmatch(r'[a-z0-9]{20}',project_ref))
    require(type(directory) is str)
    path=Path(directory)
    require(path.is_absolute() and path==path.resolve(strict=True) and not path.is_relative_to(SOURCE_ROOT))
    info=path.stat()
    require(stat.S_ISDIR(info.st_mode) and info.st_uid==os.geteuid() and stat.S_IMODE(info.st_mode)==0o700)


def launch(directory, project_ref, *, stop_requested):
    """Supervise fixed child entry point with minimal environment; no shell."""
    check_launch(directory,project_ref)
    require(HEARTBEAT_FD not in os.environ)
    require(callable(stop_requested))
    require(Path(sys.executable).is_absolute())
    return supervise([sys.executable,'-I',str(SCRIPT),'--child',directory,project_ref],
                     env=dict(CHILD_ENV),stop_requested=stop_requested,**BUDGET)


def child_entry(directory, project_ref):
    """Internal entry; validate inherited write pipe before importing connector."""
    check_launch(directory,project_ref)
    raw=os.environ.get(HEARTBEAT_FD,'')
    require(re.fullmatch(r'[0-9]{1,10}',raw))
    fd=int(raw)
    require(fd>=3 and stat.S_ISFIFO(os.fstat(fd).st_mode))
    require(fcntl.fcntl(fd,fcntl.F_GETFL)&os.O_ACCMODE==os.O_WRONLY)
    os.set_inheritable(fd,False)
    import psycopg
    from cloud_pilot_bootstrap import run_reviewed_child
    return run_reviewed_child(directory,expected_project_ref=project_ref,
                              watchdog_fd=fd,connector=psycopg.connect)


def main(argv=None):
    parser=argparse.ArgumentParser(description='Explicit reviewed pilot supervisor; no automatic restart')
    parser.add_argument('mode',choices=('run-reviewed','child'))
    parser.add_argument('directory')
    parser.add_argument('project_ref')
    # Internal subprocess uses a distinct flag; public CLI requires explicit mode.
    if argv is None:
        argv=sys.argv[1:]
    if argv and argv[0]=='--child':
        argv=['child',*argv[1:]]
    args=parser.parse_args(argv)
    try:
        if args.mode=='child':
            return child_entry(args.directory,args.project_ref)
        stop=SignalStop()
        previous={sig:signal.getsignal(sig) for sig in (signal.SIGTERM,signal.SIGINT)}
        try:
            for sig in previous:
                signal.signal(sig,stop.request)
            result=launch(args.directory,args.project_ref,stop_requested=stop.is_set)
        finally:
            for sig,handler in previous.items():
                signal.signal(sig,handler)
        if result.reason=='stopped' and result.exit_code==0 and not result.forced:
            print('PILOT_STOPPED')
            return 0
        print('PILOT_REQUIRES_OPERATOR_REVIEW')
        return 1
    except Exception:
        print('PILOT_LAUNCH_REJECTED')
        return 1


if __name__=='__main__':
    raise SystemExit(main())
