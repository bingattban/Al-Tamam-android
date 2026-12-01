"""Linux pilot process supervision, with an explicit heartbeat protocol.

No automatic restart, command shell, remote access, or deployment. The trusted
child must send a pulse only while its health checks (including worker age) pass.
This supervisor enforces absence-of-pulse and shutdown deadlines independently
of child threads. Killing a worker does NOT establish whether a DB commit ran.
The child must not fork descendants; production containment needs an OS cgroup.
"""
from dataclasses import dataclass
import os
from pathlib import Path
import selectors
import signal
import subprocess
import time

HEARTBEAT_FD = 'ALTAMAM_WATCHDOG_FD'
PULSE = b'P'
MAX_READ = 4096


@dataclass(frozen=True)
class SupervisionResult:
    reason: str
    exit_code: int | None
    forced: bool


def pulse(fd):
    """Trusted child only: emit a single pulse without blocking indefinitely."""
    if type(fd) is not int or fd < 3:
        raise ValueError('invalid watchdog descriptor')
    os.set_blocking(fd, False)
    if os.write(fd, PULSE) != 1:
        raise RuntimeError('watchdog pulse failed')


def supervise(argv, *, env, stop_requested, startup_ms=15000,
              heartbeat_ms=10000, shutdown_ms=30000, kill_wait_ms=2000):
    """Supervise exactly one explicit, trusted executable in the foreground.

    env is explicitly supplied by the operator, never taken from HTTP input.
    A clean result requires a requested stop, a prior valid pulse, and a
    zero exit. All other results require operator review before restart.
    """
    if (type(argv) not in (list, tuple) or not argv or
            any(type(arg) is not str or not arg or '\x00' in arg for arg in argv) or
            not Path(argv[0]).is_absolute() or type(env) is not dict or
            HEARTBEAT_FD in env or not callable(stop_requested) or
            any(type(v) is not int or not 10 <= v <= 60000
                for v in (startup_ms, heartbeat_ms, shutdown_ms, kill_wait_ms))):
        raise ValueError('invalid supervision configuration')
    read_fd, write_fd = os.pipe2(os.O_CLOEXEC | os.O_NONBLOCK)
    child = None
    reason = 'supervisor-failure'
    seen = False
    stopping = False
    forced = False
    try:
        child_env = dict(env, **{HEARTBEAT_FD: str(write_fd)})
        child = subprocess.Popen(argv, env=child_env, stdin=subprocess.DEVNULL,
                                 stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                 close_fds=True, pass_fds=(write_fd,),
                                 start_new_session=True)
        os.close(write_fd)
        write_fd = None
        deadline = time.monotonic() + startup_ms / 1000
        with selectors.DefaultSelector() as selector:
            selector.register(read_fd, selectors.EVENT_READ)
            while True:
                status = child.poll()
                if status is not None:
                    reason = 'stopped' if stopping and seen and status == 0 else 'unexpected-exit'
                    break
                if not stopping and stop_requested():
                    stopping = True
                    deadline = time.monotonic() + shutdown_ms / 1000
                    child.send_signal(signal.SIGTERM)
                    # Once stopping, pulses cannot extend the shutdown deadline.
                now = time.monotonic()
                if now >= deadline:
                    reason = ('shutdown-timeout' if stopping else
                              'heartbeat-timeout' if seen else 'startup-timeout')
                    break
                if not selector.select(min(0.05, deadline-now)):
                    continue
                data = os.read(read_fd, MAX_READ)
                if not data:
                    selector.unregister(read_fd)
                    if not stopping:
                        reason = 'watchdog-closed'
                        break
                    continue
                if any(byte != PULSE[0] for byte in data):
                    reason = 'invalid-heartbeat'
                    break
                # Never let a late pulse rescue an already expired budget.
                if time.monotonic() >= deadline:
                    reason = ('shutdown-timeout' if stopping else
                              'heartbeat-timeout' if seen else 'startup-timeout')
                    break
                seen = True
                if not stopping:
                    deadline = time.monotonic() + heartbeat_ms / 1000
    except Exception:
        reason = 'supervisor-failure'
    finally:
        if child is not None and child.poll() is None:
            forced = True
            try:
                child.kill()
                child.wait(timeout=kill_wait_ms / 1000)
            except (OSError, subprocess.TimeoutExpired):
                reason = 'termination-unconfirmed'
        os.close(read_fd)
        if write_fd is not None:
            os.close(write_fd)
    return SupervisionResult(reason, child.poll() if child is not None else None, forced)
