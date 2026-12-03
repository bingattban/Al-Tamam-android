"""Explicit single-host pilot composition. No listener or automatic network.

Construction verifies local provisioning and acquires the existing journal lease.
Only a trusted operator may refresh public keys or revoke them. The caller must
provide an independently approved project reference, CA, connector and password
provider. No HTTP request can select a project or trigger control-plane actions.
The dedicated-login runtime always uses the restricted SQL entry points.
Hard wall-clock supervision, TLS ingress and exact live privileges remain gates.
"""
import threading

from cloud_pilot_plan import PilotConfigRejected, prepare_pilot, require
from cloud_pilot_connection import PilotConnectionFactory
from fence_service import FenceService
from fence_host import FenceHost
from fence_http_boundary import reject


class PilotRuntime:
    def __init__(self, *, trusted_project_ref, state_directory, ca_sha256,
                 password_provider, connector, workers=4, response_timeout_ms=25000):
        require(type(workers) is int and 1 <= workers <= 16)
        require(type(response_timeout_ms) is int and 10 <= response_timeout_ms <= 60000)
        self._control = threading.Lock()
        self._state_lock = threading.Lock()
        self._state = 'prepared'
        service = None
        try:
            settings = dict(trusted_project_ref=trusted_project_ref,
                            state_directory=state_directory, ca_sha256=ca_sha256)
            plan = prepare_pilot(**settings)
            connect = PilotConnectionFactory(**settings, password_provider=password_provider,
                                             connector=connector)
            service = FenceService(plan['issuer'], connect=connect,
                                   revocation_path=plan['revocation_path'],
                                   max_inflight=workers, restricted_execution=True)
            self._host = FenceHost(service, workers=workers,
                                   response_timeout_ms=response_timeout_ms)
            self._service = service
        except Exception:
            if service is not None:
                try:
                    service.close()
                except Exception:
                    pass
            raise PilotConfigRejected('cloud pilot runtime rejected') from None

    @property
    def state(self):
        """Local lifecycle status only; not a live health or readiness proof."""
        with self._state_lock:
            return self._state

    def _set_state(self, state):
        with self._state_lock:
            self._state = state

    def refresh_keys(self):
        """Explicit trusted HTTPS refresh. No request-triggered refresh.
        Failure pauses admissions; a later operator refresh may restore them.
        A previously admitted operation may complete independently.
        """
        with self._control:
            require(self.state in ('prepared', 'active', 'paused'))
            self._set_state('paused')
            try:
                self._service.refresh_keys()
            except Exception:
                raise PilotConfigRejected('cloud pilot runtime rejected') from None
            self._set_state('active')

    def revoke_key(self, kid):
        """Pause new requests until explicit successful refresh.
        An unacknowledged revocation latches failure; do not restart blindly.
        """
        with self._control:
            require(self.state in ('prepared', 'active', 'paused'))
            self._set_state('paused')
            try:
                self._service.revoke_key(kid)
            except Exception:
                self._set_state('failed')
                raise PilotConfigRejected('cloud pilot runtime rejected') from None

    def request(self, *, method, target, headers, body):
        # No control-plane lock across request handling or network operations.
        # A request that races with a pause may already have been admitted;
        # the underlying verifier and SQL remain the authorization boundary.
        if self.state != 'active':
            return reject(503)
        return self._host.request(method=method, target=target, headers=headers, body=body)

    def workers_healthy(self, *, max_age_ms):
        """Local liveness only; not proof of Auth freshness or DB connectivity."""
        if not self._control.acquire(blocking=False):
            return False
        try:
            return self.state == 'active' and self._host.workers_healthy(max_age_ms=max_age_ms)
        finally:
            self._control.release()

    def shutdown(self, *, timeout_ms=30000):
        """Terminal shutdown. False means keep the service lease open.
        Trusted control-plane calls must be supervised externally; this budget
        applies to host drain, not waiting for a blocked refresh or journal fsync.
        """
        require(type(timeout_ms) is int and 0 <= timeout_ms <= 60000)
        with self._control:
            if self.state == 'closed':
                return True
            if self.state == 'close-failed':
                return False
            self._set_state('draining')
            try:
                if not self._host.drain(timeout_ms=timeout_ms):
                    return False
                self._service.close()
            except Exception:
                self._set_state('close-failed')
                return False
            self._set_state('closed')
            return True
