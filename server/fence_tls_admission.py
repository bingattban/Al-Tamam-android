"""Bound accepted sockets before TLS handshake and HTTP ingress.

Caller supplies an independently configured server SSLContext and accepted
socket; no bind/listen, certificate provisioning, automatic network or restart.
The connection pool owns accepted sockets including rejection. A supervisor
must bound blocked runtime/control work and reconcile uncertain commits.
"""
from concurrent.futures import ThreadPoolExecutor
import re
import socket
import ssl
import threading
import time

from fence_https_ingress import serve_one


class TlsAdmission:
    def __init__(self, runtime, *, context, authority, workers=4,
                 handshake_timeout_ms=5000, request_timeout_ms=30000):
        if (not isinstance(context, ssl.SSLContext) or
                context.protocol != ssl.PROTOCOL_TLS_SERVER or
                context.minimum_version < ssl.TLSVersion.TLSv1_2 or
                not callable(getattr(runtime, 'request', None)) or
                type(authority) is not str or not 2 <= len(authority) <= 253 or
                not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9.-]*[A-Za-z0-9]', authority) or
                type(workers) is not int or not 1 <= workers <= 16 or
                type(handshake_timeout_ms) is not int or not 10 <= handshake_timeout_ms <= 15000 or
                type(request_timeout_ms) is not int or not 10 <= request_timeout_ms <= 60000):
            raise ValueError('invalid TLS admission configuration')
        self._runtime = runtime
        self._context = context
        self._authority = authority
        self._handshake = handshake_timeout_ms / 1000
        self._request = request_timeout_ms
        self._condition = threading.Condition()
        self._capacity = workers
        self._active = 0
        self._started = {}
        self._closed = False
        self._pool = ThreadPoolExecutor(max_workers=workers, thread_name_prefix='pilot-tls')

    @staticmethod
    def _close(sock):
        try:
            sock.close()
        except OSError:
            pass

    def offer(self, sock):
        """Take ownership of a raw accepted socket; no unbounded queue."""
        if not isinstance(sock, socket.socket) or isinstance(sock, ssl.SSLSocket):
            if isinstance(sock, socket.socket):
                self._close(sock)
            return False
        deadline = time.monotonic() + self._handshake
        with self._condition:
            if self._closed or self._active >= self._capacity:
                self._close(sock)
                return False
            ticket = object()
            self._active += 1
            self._started[ticket] = time.monotonic()
            try:
                future = self._pool.submit(self._serve, sock, deadline)
            except Exception:
                del self._started[ticket]
                self._active -= 1
                self._condition.notify_all()
                self._close(sock)
                return False
            # Condition uses an RLock, including callback on already-done future.
            future.add_done_callback(lambda done: self._finished(done, ticket))
            return True

    def _finished(self, future, ticket):
        with self._condition:
            del self._started[ticket]
            self._active -= 1
            self._condition.notify_all()

    def _serve(self, sock, deadline):
        tls = None
        try:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return
            # Blocking handshake uses a total timeout (not per received byte).
            sock.settimeout(remaining)
            tls = self._context.wrap_socket(sock, server_side=True,
                                            do_handshake_on_connect=False)
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return
            tls.settimeout(remaining)
            tls.do_handshake()
            if time.monotonic() >= deadline:
                return
            serve_one(tls, self._runtime, authority=self._authority,
                      timeout_ms=self._request)
        except Exception:
            # Opaque rejection; never retry or imply transaction rollback.
            pass
        finally:
            if tls is not None:
                self._close(tls)
            self._close(sock)

    def workers_healthy(self, *, max_age_ms):
        """Nonblocking snapshot of all admitted sockets, including handshakes."""
        if type(max_age_ms) is not int or not 10 <= max_age_ms <= 120000:
            return False
        if not self._condition.acquire(blocking=False):
            return False
        try:
            now = time.monotonic()
            return (not self._closed and len(self._started) == self._active and
                    all(0 <= now-start < max_age_ms/1000 for start in self._started.values()))
        finally:
            self._condition.release()

    def drain(self, *, timeout_ms=30000):
        """Stop admissions and wait for owned sockets to actually finish.

        No cancellation of pending jobs: each accepted socket must run cleanup.
        False leaves runtime resources open; a supervisor must handle escalation.
        """
        if type(timeout_ms) is not int or not 0 <= timeout_ms <= 60000:
            raise ValueError('invalid TLS drain timeout')
        deadline = time.monotonic() + timeout_ms / 1000
        with self._condition:
            if not self._closed:
                self._closed = True
                self._pool.shutdown(wait=False, cancel_futures=False)
            return self._condition.wait_for(lambda: self._active == 0,
                                           timeout=max(0, deadline-time.monotonic()))
