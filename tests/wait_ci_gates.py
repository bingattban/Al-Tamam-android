"""Fail-closed sibling-job gate: never upload the APK while another gate is pending."""
import http.client
import json
import os
import ssl
import sys
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

REQUIRED = ("android-core", "postgres-acceptance / postgres-acceptance")


def evaluate(payload, run_id, attempt, required=REQUIRED):
    jobs = payload["jobs"]
    if payload["total_count"] != len(jobs):
        raise ValueError("Incomplete job inventory")
    pending = []
    for name in required:
        matches = [j for j in jobs if j["name"] == name]
        if len(matches) > 1:
            raise ValueError("Duplicate gate: " + name)
        if not matches:
            pending.append(name)
            continue
        job = matches[0]
        if job["run_id"] != run_id or job["run_attempt"] != attempt:
            raise ValueError("Wrong run or attempt: " + name)
        if job["status"] != "completed":
            pending.append(name)
        elif job["conclusion"] != "success":
            raise ValueError("Gate did not succeed: " + name)
    return pending


def gate_names(required, env):
    """Only the dedicated caller may use its exact reusable-job namespace."""
    mode = env.get("CI_FULL_BENCHMARK", "false")
    if mode == "false":
        return required
    branches = {f"refs/heads/ci-full-benchmark-129-{n}" for n in (1, 2, 3)}
    ref = env.get("GITHUB_REF", "")
    repo = env.get("GITHUB_REPOSITORY", "")
    if (mode != "true" or env.get("GITHUB_EVENT_NAME") != "push" or ref not in branches
            or not repo or env.get("GITHUB_WORKFLOW_REF") !=
            f"{repo}/.github/workflows/full-acceptance-benchmark.yml@{ref}"):
        raise ValueError("invalid full benchmark caller")
    return tuple("full / " + name for name in required)


MAX_CONSECUTIVE_RETRIES = 4
RETRYABLE_HTTP = frozenset((408, 429, 500, 502, 503, 504))


def retry_delay(exc, failures):
    """Retry only transport failures and explicitly transient HTTP statuses."""
    delay = 10 * 2 ** (failures - 1)
    if isinstance(exc, HTTPError):
        code = exc.code
        headers = exc.headers or {}
        rate_limited = code == 403 and (headers.get("X-RateLimit-Remaining") == "0"
                                        or headers.get("Retry-After") is not None)
        if code not in RETRYABLE_HTTP and not rate_limited:
            return None
        if rate_limited or code == 429:
            delay = max(delay, 60)
        retry_after = headers.get("Retry-After", "")
        if retry_after.isascii() and retry_after.isdecimal() and len(retry_after) <= 10:
            delay = max(delay, int(retry_after))
        reset = headers.get("X-RateLimit-Reset", "")
        if headers.get("X-RateLimit-Remaining") == "0" and reset.isascii() and reset.isdecimal() and len(reset) <= 12:
            delay = max(delay, int(reset) - int(time.time()) + 1)
        return delay
    if isinstance(exc, (URLError, TimeoutError, ConnectionError, http.client.RemoteDisconnected,
                        http.client.IncompleteRead)):
        # Certificate verification failures are not transient transport failures.
        if isinstance(getattr(exc, "reason", exc), ssl.SSLCertVerificationError):
            return None
        return delay
    return None


def wait_for_gates(request, run_id, attempt, required, *, timeout=1800):
    start = time.monotonic()
    deadline = start + timeout
    failures = 0
    while time.monotonic() < deadline:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            break
        try:
            with urlopen(request, timeout=min(20, remaining)) as response:
                payload = json.load(response)
        except (URLError, TimeoutError, ConnectionError, http.client.IncompleteRead) as exc:
            failures += 1
            label = f"HTTP {exc.code}" if isinstance(exc, HTTPError) else type(exc).__name__
            delay = retry_delay(exc, failures)
            if isinstance(exc, HTTPError):
                exc.close()
            if delay is None or failures > MAX_CONSECUTIVE_RETRIES:
                raise OSError(f"GitHub jobs API {label}; retry refused or exhausted") from None
            if delay >= deadline - time.monotonic():
                raise TimeoutError(f"GitHub jobs API {label}; retry exceeds gate deadline") from None
            print(f"CI_RECOVERY: GitHub jobs API {label}; retry {failures}/{MAX_CONSECUTIVE_RETRIES} in {delay}s", flush=True)
            time.sleep(delay)
            continue
        # Invalid evidence and failed jobs are deliberately outside retry handling.
        pending = evaluate(payload, run_id, attempt, required)
        if time.monotonic() >= deadline:
            break
        failures = 0
        if not pending:
            print(f"PASS: all sibling gates succeeded; CI_TIMING gate-wait {time.monotonic()-start:.3f} seconds")
            return
        print("Awaiting current-attempt gates: " + ", ".join(pending), flush=True)
        time.sleep(min(10, max(0, deadline - time.monotonic())))
    raise TimeoutError("Sibling gates not confirmed; use Re-run all jobs, not a partial retry")


def main():
    required = REQUIRED
    if sys.argv[1:] == ["--parallel"]:
        required += ("android-build", "android-device / attendance", "android-device / repository", "android-device / foundation")
    elif sys.argv[1:]:
        raise ValueError("invalid gate mode")
    required = gate_names(required, os.environ)
    run_id = int(os.environ["GITHUB_RUN_ID"])
    attempt = int(os.environ["GITHUB_RUN_ATTEMPT"])
    repo = os.environ["GITHUB_REPOSITORY"]
    api = os.environ["GITHUB_API_URL"]
    url = f"{api}/repos/{repo}/actions/runs/{run_id}/attempts/{attempt}/jobs?per_page=100"
    request = Request(url, headers={
        "Authorization": "Bearer " + os.environ["GH_TOKEN"],
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
    })
    wait_for_gates(request, run_id, attempt, required)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, TypeError) as exc:
        detail = str(exc) if isinstance(exc, OSError) and str(exc).startswith("GitHub jobs API ") else type(exc).__name__
        print(f"FAIL: sibling gate not confirmed ({detail}); no APK publication. Re-run all jobs.", file=sys.stderr)
        sys.exit(1)
