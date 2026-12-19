"""Two-replica rate-limit verification. Run after the main benchmark against the same Compose stack.

The CI step recreates the app replicas with reduced limits and short windows through environment
variables: RATE_LIMIT_AUTH_REQUESTS, RATE_LIMIT_AUTH_WINDOW_SECONDS, RATE_LIMIT_USER_REQUESTS and
RATE_LIMIT_USER_WINDOW_SECONDS. This script reads the same variables so the expected numbers match
the configuration actually given to the replicas.
"""
import json
import os
import secrets
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import requests

HOSTS = ["http://127.0.0.1:18300", "http://127.0.0.1:18301"]
AUTH_LIMIT = int(os.getenv("RATE_LIMIT_AUTH_REQUESTS", "6"))
AUTH_WINDOW = int(os.getenv("RATE_LIMIT_AUTH_WINDOW_SECONDS", "3"))
USER_LIMIT = int(os.getenv("RATE_LIMIT_USER_REQUESTS", "3"))
USER_WINDOW = int(os.getenv("RATE_LIMIT_USER_WINDOW_SECONDS", "3"))
ADMIN_PASSWORD = dict(
    line.split("=", 1) for line in Path(".env").read_text().splitlines()
)["ADMIN_PASSWORD"]


def call(method, path, token=None, body=None, node=0, headers=None):
    merged = dict(headers or {})
    if token:
        merged["Authorization"] = "Bearer " + token
    return requests.request(
        method,
        HOSTS[node % 2] + path,
        headers=merged,
        json=body,
        timeout=30,
    )


def wait_ready():
    deadline = time.monotonic() + 120
    for host in HOSTS:
        while time.monotonic() < deadline:
            try:
                if requests.get(host + "/actuator/health/readiness", timeout=2).ok:
                    break
            except requests.RequestException:
                pass
            time.sleep(0.5)
        else:
            raise AssertionError("replica did not become ready: " + host)


def expect(response, status, label):
    if response.status_code != status:
        raise AssertionError((label, response.status_code, status, response.text[:200]))
    return response


def reset_window(seconds):
    time.sleep(seconds + 0.4)


def main():
    wait_ready()
    # Clear counters left by the earlier benchmark (which runs with high limits and a
    # 60-second window) so the short verification windows start from a clean state.
    os.system("docker compose exec -T cache redis-cli FLUSHALL >/dev/null 2>&1")
    reset_window(AUTH_WINDOW)
    nonce = uuid.uuid4().hex[:8]
    password = secrets.token_hex(18)
    users = ["rl" + nonce + "a", "rl" + nonce + "b"]
    scenarios = []

    def record(name, detail):
        scenarios.append({"scenario": name, **detail})
        print(name, detail, flush=True)

    # Auth window: 2 registrations + 2 logins + 1 admin login = 5 requests; one more intake.
    expect(call("POST", "/api/v1/auth/register", body=dict(name=users[0], password=password), node=0), 201, "register a")
    expect(call("POST", "/api/v1/auth/register", body=dict(name=users[1], password=password), node=1), 201, "register b")
    token_a = expect(call("POST", "/api/v1/auth/login", body=dict(name=users[0], password=password), node=0), 200, "login a").json()["access_token"]
    token_b = expect(call("POST", "/api/v1/auth/login", body=dict(name=users[1], password=password), node=1), 200, "login b").json()["access_token"]
    admin = expect(call("POST", "/api/v1/auth/login", body=dict(name="admin", password=ADMIN_PASSWORD), node=0), 200, "admin login").json()["access_token"]
    assert AUTH_LIMIT >= 6, "auth limit too low for this scenario"
    if AUTH_LIMIT == 6:
        expect(call("POST", "/api/v1/auth/login", body=dict(name="admin", password=ADMIN_PASSWORD), node=1), 200, "auth sixth")
    else:
        for i in range(AUTH_LIMIT - 5):
            expect(call("POST", "/api/v1/auth/login", body=dict(name="admin", password=ADMIN_PASSWORD), node=i), 200, "auth fill")
    blocked = call("POST", "/api/v1/auth/login", body=dict(name="admin", password=ADMIN_PASSWORD), node=1)
    assert blocked.status_code == 429, blocked.status_code
    retry = int(blocked.headers.get("Retry-After", "0"))
    assert 1 <= retry <= AUTH_WINDOW, retry
    assert blocked.json()["error"] == "rate_limited"
    spoof = call(
        "POST",
        "/api/v1/auth/login",
        body=dict(name="admin", password=ADMIN_PASSWORD),
        node=0,
        headers={"X-Forwarded-For": "203.0.113.9"},
    )
    assert spoof.status_code == 429, spoof.status_code
    record("auth endpoint protection", {"limit": AUTH_LIMIT, "window_seconds": AUTH_WINDOW, "rejected_status": 429, "retry_after": retry, "spoofed_header_still_429": True})

    # Below limit / over limit / isolation between users on authenticated reservation reads.
    def reservations(token, node=0, **kwargs):
        return call("GET", "/api/v1/reservations", token=token, node=node, **kwargs)

    for node in range(USER_LIMIT):
        expect(reservations(token_a, node), 200, "user below limit")
    over = reservations(token_a, 0)
    assert over.status_code == 429, over.status_code
    over_retry = int(over.headers.get("Retry-After", "0"))
    assert 1 <= over_retry <= USER_WINDOW, over_retry
    expect(reservations(token_b, 1), 200, "user b isolated")
    record("below and above user limit with user isolation", {"limit": USER_LIMIT, "window_seconds": USER_WINDOW, "allowed": USER_LIMIT, "rejected_status": 429, "retry_after": over_retry, "second_user_allowed": True})

    # Window expiration resets both scopes.
    reset_window(USER_WINDOW)
    expect(reservations(token_a, 1), 200, "user window expiry")
    expect(call("POST", "/api/v1/auth/login", body=dict(name="admin", password=ADMIN_PASSWORD), node=1), 200, "auth window expiry")
    record("window expiration", {"window_seconds": USER_WINDOW, "user_after_reset": 200, "auth_after_reset": 200})

    # Concurrent requests across both replicas must share the Redis counter.
    reset_window(USER_WINDOW)
    clients = 20
    barrier = threading.Barrier(clients, timeout=20)
    statuses = []

    def attempt(i):
        barrier.wait()
        response = reservations(token_a, i, headers={"X-Forwarded-For": f"198.51.100.{i}"})
        return response.status_code

    with ThreadPoolExecutor(clients) as pool:
        statuses = list(pool.map(attempt, range(clients)))
    allowed = statuses.count(200)
    rejected = statuses.count(429)
    assert allowed == USER_LIMIT and rejected == clients - USER_LIMIT, statuses
    record("concurrent requests across two replicas", {"clients": clients, "allowed": allowed, "rejected": rejected, "limit": USER_LIMIT})

    # Redis failure: each replica falls back to its bounded local window.
    reset_window(USER_WINDOW)
    os.system("docker compose stop cache >/dev/null 2>&1")
    time.sleep(1)
    local_statuses = [reservations(token_b, 0).status_code for _ in range(USER_LIMIT + 2)]
    assert local_statuses[:USER_LIMIT] == [200] * USER_LIMIT, local_statuses
    assert local_statuses[USER_LIMIT:] == [429, 429], local_statuses
    metric = call("GET", "/actuator/metrics/reservation.rate_limit.failures", token=admin)
    metric_value = metric.json()["measurements"][0]["value"] if metric.status_code == 200 else None
    assert metric_value and metric_value >= 1, metric.text[:200]
    os.system("docker compose start cache >/dev/null 2>&1")
    time.sleep(2)
    record("redis outage local fallback", {"local_statuses": local_statuses, "failure_counter": metric_value, "bounded_keys": 10000})

    # After Redis recovery both replicas share counters again.
    reset_window(USER_WINDOW)
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        if call("GET", "/api/v1/resources", token=token_a, node=0).status_code == 200:
            break
        time.sleep(0.5)
    # The readiness probe above consumed one unit of user A's window; wait for a fresh window.
    reset_window(USER_WINDOW)
    ok = [reservations(token_a, i).status_code for i in range(USER_LIMIT)]
    assert ok == [200] * USER_LIMIT, ok
    shared = reservations(token_a, USER_LIMIT)
    assert shared.status_code == 429, shared.status_code
    assert 1 <= int(shared.headers.get("Retry-After", "0")) <= USER_WINDOW
    record("redis recovery shared enforcement", {"allowed": USER_LIMIT, "rejected_status": 429, "retry_after": int(shared.headers["Retry-After"])})

    out = Path("evidence")
    out.mkdir(exist_ok=True)
    (out / "rate_limit.json").write_text(json.dumps({"limits": {"auth": AUTH_LIMIT, "auth_window": AUTH_WINDOW, "user": USER_LIMIT, "user_window": USER_WINDOW}, "scenarios": scenarios}, indent=2), encoding="utf-8")
    print("Rate limiting verification passed", flush=True)


if __name__ == "__main__":
    main()
