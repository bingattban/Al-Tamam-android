"""Bounded in-process hosting candidate, without a listener or cloud activation.

The trusted transport must enforce TLS, raw framing, and receive/write deadlines.
A timed-out caller gets no final evidence. A running operation is NOT cancelled;
its slot remains occupied until it really exits, even after response timeout.
A production hard worker deadline and process supervision remain separate.
"""
from concurrent.futures import ThreadPoolExecutor
import threading
import time

from fence_gateway import MAX_BYTES
from fence_http_boundary import (MAX_HEADERS, MAX_HEADER_BYTES, handle_request,
                                 reject)


class FenceHost:
    def __init__(self, service, *, workers=4, response_timeout_ms=25000):
        if (not callable(getattr(service, 'settle', None)) or
                type(workers) is not int or not 1 <= workers <= 16 or
                type(response_timeout_ms) is not int or
                not 10 <= response_timeout_ms <= 60000):
            raise ValueError('invalid fence host configuration')
        self._service = service
        self._timeout = response_timeout_ms / 1000
        self._slots = threading.BoundedSemaphore(workers)
        self._lock = threading.Lock()
        self._pool = ThreadPoolExecutor(max_workers=workers, thread_name_prefix='fence')
        self._closed = False
        self._drained = threading.Condition()
        self._outstanding = 0
        self._started = {}

    def _finished(self, future, ticket):
        # Also releases a cancelled-before-start future. Never release merely
        # because a caller timed out, or submit another attempt automatically.
        self._release_slot(ticket)

    def _release_slot(self, ticket):
        with self._drained:
            del self._started[ticket]
            self._slots.release()
            self._outstanding -= 1
            self._drained.notify_all()

    def request(self, *, method, target, headers, body):
        deadline = time.monotonic() + self._timeout
        # Transport already bounds allocation; recheck before retaining data.
        if (type(method) is not str or len(method) > 16 or
                type(target) is not str or len(target) > 256 or
                type(headers) not in (tuple, list) or len(headers) > MAX_HEADERS or
                type(body) is not bytes):
            return reject(400)
        if len(body) > MAX_BYTES:
            return reject(413)
        snapshot = []
        total = 0
        for item in headers:
            if type(item) not in (tuple, list) or len(item) != 2:
                return reject(400)
            name, value = item
            if type(name) is not str or type(value) is not str:
                return reject(400)
            total += len(name) + len(value)
            if total > MAX_HEADER_BYTES:
                return reject(400)
            snapshot.append((name, value))
        with self._lock:
            if self._closed or time.monotonic() >= deadline:
                return reject(503)
            if not self._slots.acquire(blocking=False):
                return reject(503)
            ticket = object()
            with self._drained:
                self._outstanding += 1
                self._started[ticket] = time.monotonic()
            try:
                future = self._pool.submit(self._run, deadline, method, target,
                                           tuple(snapshot), body)
            except Exception:
                self._release_slot(ticket)
                return reject(503)
            future.add_done_callback(lambda done: self._finished(done, ticket))
        try:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return reject(503)
            response = future.result(timeout=remaining)
            if time.monotonic() >= deadline:
                return reject(503)
            return response
        except Exception:
            return reject(503)

    def _run(self, deadline, method, target, headers, body):
        if time.monotonic() >= deadline:
            return reject(503)
        return handle_request(self._service, method=method, target=target,
                              headers=headers, body=body)

    def workers_healthy(self, *, max_age_ms):
        """Nonblocking health snapshot; retain timed-out workers until completion."""
        if type(max_age_ms) is not int or not 10 <= max_age_ms <= 120000:
            return False
        if not self._drained.acquire(blocking=False):
            return False
        try:
            now = time.monotonic()
            return (not self._closed and len(self._started) == self._outstanding and
                    all(0 <= now-start < max_age_ms/1000 for start in self._started.values()))
        finally:
            self._drained.release()

    def close(self):
        """Stop admission, cancel work not started; running work retains slots.

        Does not close the underlying service/journal. The operator must first
        drain running calls before closing it. No promise of rollback or of
        terminating blocked threads; a supervised process is needed for that.
        """
        with self._lock:
            if self._closed:
                return
            self._closed = True
            self._pool.shutdown(wait=False, cancel_futures=True)

    def drain(self, *, timeout_ms=30000):
        """Stop admissions and wait for real worker completion within a budget.

        False means outstanding work may still commit: keep the service and
        journal open and escalate to an external supervisor. True permits
        trusted control-plane resource closure, not a claim of transaction
        success. This host cannot be reopened. No automatic retry.
        """
        if type(timeout_ms) is not int or not 0 <= timeout_ms <= 60000:
            raise ValueError('invalid drain timeout')
        deadline = time.monotonic() + timeout_ms / 1000
        self.close()
        with self._drained:
            return self._drained.wait_for(
                lambda: self._outstanding == 0,
                timeout=max(0, deadline - time.monotonic()))
