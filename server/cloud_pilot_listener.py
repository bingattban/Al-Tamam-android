"""Explicit pilot TCP accept loop, with ordered shutdown.

A trusted operator supplies an already-bound listening socket and TLS context.
No automatic bind, public exposure, project activation or credential handling.
The process supervisor still owns hard deadlines and restart policy.
"""
import socket
import threading
import time

from fence_tls_admission import TlsAdmission


class PilotListener:
    def __init__(self, listener, runtime, *, context, authority, workers=4,
                 handshake_timeout_ms=5000, request_timeout_ms=30000):
        if (not isinstance(listener, socket.socket) or
                listener.family not in (socket.AF_INET, socket.AF_INET6) or
                not listener.getsockopt(socket.SOL_SOCKET, socket.SO_ACCEPTCONN) or
                not callable(getattr(runtime, 'shutdown', None))):
            raise ValueError('invalid pilot listener')
        self._runtime = runtime
        self._admission = TlsAdmission(
            runtime, context=context, authority=authority, workers=workers,
            handshake_timeout_ms=handshake_timeout_ms,
            request_timeout_ms=request_timeout_ms)
        self._listener = listener
        self._control = threading.Lock()
        self._stop = threading.Event()
        self._exited = threading.Event()
        self._thread = None
        self._closed = False
        self._failed = False
        self._listener.settimeout(0.2)

    def start(self):
        """Start once, explicitly, only after initial runtime refresh."""
        with self._control:
            if self._stop.is_set() or self._thread is not None:
                raise RuntimeError('listener cannot start')
            if self._runtime.state != 'active':
                raise RuntimeError('runtime is not active')
            thread = threading.Thread(target=self._accept_loop,
                                      name='pilot-accept', daemon=False)
            thread.start()
            self._thread = thread

    def _accept_loop(self):
        try:
            while not self._stop.is_set():
                try:
                    peer, _ = self._listener.accept()
                except socket.timeout:
                    continue
                except OSError:
                    if not self._stop.is_set():
                        self._failed = True
                    break
                if self._stop.is_set():
                    peer.close()
                    break
                try:
                    self._admission.offer(peer)
                except Exception:
                    peer.close()
                    self._failed = True
                    break
        finally:
            self._stop.set()
            self._listener.close()
            self._exited.set()

    @property
    def failed(self):
        """Accept loop failed; no automatic restart."""
        return self._failed

    def workers_healthy(self, *, tls_max_age_ms, db_max_age_ms):
        """Check local accept loop and both worker pools without network I/O."""
        if not self._control.acquire(blocking=False):
            return False
        try:
            return (not self._stop.is_set() and not self.failed and
                    self._thread is not None and self._thread.is_alive() and
                    self._admission.workers_healthy(max_age_ms=tls_max_age_ms) and
                    self._runtime.workers_healthy(max_age_ms=db_max_age_ms))
        finally:
            self._control.release()

    def shutdown(self, *, timeout_ms=30000):
        """Stop accept loop, drain TLS, then drain runtime and close resources.

        False indicates incomplete shutdown; a later explicit call may finish.
        Never close the runtime while a TLS worker still owns a connection.
        Timeout is shared across stages, but external supervision is required
        for blocking control-plane locks and persistent storage operations.
        """
        if type(timeout_ms) is not int or not 0 <= timeout_ms <= 60000:
            raise ValueError('invalid listener shutdown timeout')
        deadline = time.monotonic() + timeout_ms / 1000

        def remaining_ms():
            return max(0, int((deadline - time.monotonic()) * 1000))

        if not self._control.acquire(timeout=max(0, deadline-time.monotonic())):
            return False
        try:
            if self._closed:
                return True
            self._stop.set()
            if self._thread is None:
                self._listener.close()
                self._exited.set()
            else:
                self._thread.join(timeout=max(0, deadline-time.monotonic()))
                if self._thread.is_alive():
                    return False
            if not self._admission.drain(timeout_ms=remaining_ms()):
                return False
            if not self._runtime.shutdown(timeout_ms=remaining_ms()):
                return False
            self._closed = True
            return True
        finally:
            self._control.release()
