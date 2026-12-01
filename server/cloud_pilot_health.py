"""One explicit watchdog tick for the trusted pilot child control loop.

Never schedule or fetch keys here. A failed observation withholds the pulse;
the external supervisor owns termination. Local liveness is not readiness,
JWT freshness, database reachability or proof of commit/rollback.
"""
from cloud_pilot_supervisor import pulse


def heartbeat_if_healthy(listener, fd, *, tls_max_age_ms=45000, db_max_age_ms=45000):
    for value in (tls_max_age_ms, db_max_age_ms):
        if type(value) is not int or not 10 <= value <= 120000:
            raise ValueError('invalid worker age budget')
    try:
        if listener.workers_healthy(tls_max_age_ms=tls_max_age_ms,
                                    db_max_age_ms=db_max_age_ms) is not True:
            return False
        pulse(fd)
        return True
    except Exception:
        return False
