"""Host-only bridge to the JVM commitment worker. The loader is a trusted,
server-owned repository adapter, never an HTTP body or client-controlled callback.
The worker command and key pin must be provisioned by the authority operator.
"""
import subprocess
import uuid
from migration_reference_registry import require, digest, ident


class JvmReviewBridge:
    MAX_INPUT = 96 * 1024 * 1024

    def __init__(self, command, load_bundle, key_fingerprint, *, timeout=30):
        require(isinstance(command, (list, tuple)) and bool(command) and
                all(type(s) is str and bool(s) for s in command) and callable(load_bundle)
                and type(timeout) is int and 1 <= timeout <= 120)
        self._command = tuple(command)
        self._load = load_bundle
        self.key_fingerprint = digest(key_fingerprint)
        self._timeout = timeout

    def __call__(self, org, lineage, actor):
        prefix = b'ATR1' + ident(org) + ident(lineage) + ident(actor)
        raw = self._load(org, lineage, actor)
        require(type(raw) is bytes and len(prefix) < len(raw) <= self.MAX_INPUT and raw.startswith(prefix))
        # Read the fixed header before passing anything to the worker. The day and
        # DER key are length-prefixed; the independently provisioned pin follows.
        i = len(prefix) + 16
        for maximum in (64, 4096):
            require(i + 4 <= len(raw))
            n = int.from_bytes(raw[i:i+4], 'big'); i += 4
            require(0 < n <= maximum and i+n <= len(raw)); i += n
        require(raw[i:i+4] == b'\x00\x00\x00\x20' and raw[i+4:i+36] == self.key_fingerprint)
        result = subprocess.run(self._command, input=raw, stdout=subprocess.PIPE,
                                stderr=subprocess.DEVNULL, timeout=self._timeout, check=False)
        require(result.returncode == 0 and len(result.stdout) == 32)
        return result.stdout
