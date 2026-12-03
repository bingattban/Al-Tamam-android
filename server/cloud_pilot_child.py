"""Explicit foreground child lifecycle for the supervised pilot.

Only trusted startup code supplies an already provisioned runtime, listener
and watchdog pipe. Never invoked by HTTP, never binds a socket here, never
restarts or retries failed key refresh. The external supervisor enforces hard
deadlines even if this process is blocked. No cloud activation at import.
"""
import os
import signal
import stat
import threading
import time

from cloud_pilot_health import heartbeat_if_healthy

# PilotRuntime constructs FenceService with its default 120-second JWKS TTL.
# Refresh from the START of the last successful attempt, not its completion.
REFRESH_SECONDS = 60
TICK_SECONDS = 0.5


class SignalStop:
    """Main-thread signal flag: no Event lock acquisition from a handler."""
    def __init__(self):
        self.requested=False

    def is_set(self):
        return self.requested

    def request(self, signum, frame):
        self.requested=True

    def wait(self, seconds):
        if not self.requested:
            time.sleep(seconds)
        return self.requested


def run_child(runtime, listener, *, watchdog_fd, stop, shutdown_ms=25000):
    """Return 0 only for requested, confirmed orderly shutdown after startup.

    stop is a trusted threading.Event or a main-thread SignalStop flag.
    Unhealthy observations withhold pulses;
    the external supervisor decides when to terminate. Refresh failure stops
    admission and ends the process without retry or a claimed clean exit.
    """
    if (type(watchdog_fd) is not int or watchdog_fd < 3 or
            not isinstance(stop, (threading.Event, SignalStop)) or
            type(shutdown_ms) is not int or not 10 <= shutdown_ms <= 60000):
        raise ValueError('invalid child configuration')
    if not stat.S_ISFIFO(os.fstat(watchdog_fd).st_mode):
        raise ValueError('watchdog must be a pipe')
    os.set_inheritable(watchdog_fd, False)
    started = False
    normal_stop = False
    clean = False
    try:
        if not stop.is_set():
            refreshed_at = time.monotonic()
            runtime.refresh_keys()
            if not stop.is_set():
                listener.start()
                started = True
                next_refresh = refreshed_at + REFRESH_SECONDS
                while not stop.is_set():
                    now = time.monotonic()
                    if now >= next_refresh:
                        runtime.refresh_keys()
                        next_refresh = now + REFRESH_SECONDS
                        if stop.is_set():
                            break
                        # A refresh consuming an entire interval is abnormal.
                        if time.monotonic() >= next_refresh:
                            raise RuntimeError('refresh deadline exceeded')
                    if listener.failed:
                        raise RuntimeError('accept loop failed')
                    heartbeat_if_healthy(listener, watchdog_fd)
                    stop.wait(TICK_SECONDS)
                normal_stop = stop.is_set()
    except Exception:
        normal_stop = False
    finally:
        try:
            clean = listener.shutdown(timeout_ms=shutdown_ms) is True
        except Exception:
            clean = False
        # This function owns the descriptor after validation.
        os.close(watchdog_fd)
    return 0 if started and normal_stop and clean else 1


def run_signal_child(runtime, listener, *, watchdog_fd, shutdown_ms=25000):
    """Explicit main-thread entry for a trusted bootstrap. SIGTERM requests drain."""
    if threading.current_thread() is not threading.main_thread():
        raise RuntimeError('signal child requires main thread')
    stop = SignalStop()
    previous = signal.getsignal(signal.SIGTERM)
    signal.signal(signal.SIGTERM, stop.request)
    try:
        return run_child(runtime, listener, watchdog_fd=watchdog_fd,
                         stop=stop, shutdown_ms=shutdown_ms)
    finally:
        signal.signal(signal.SIGTERM, previous)
