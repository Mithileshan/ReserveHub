import datetime
import secrets
import threading
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import requests

from .common import command, measure, report, screenshots, wait

hosts = ["http://127.0.0.1:18300", "http://127.0.0.1:18301"]
admin_password = dict(
    line.split("=", 1) for line in Path(".env").read_text().splitlines()
)["ADMIN_PASSWORD"]


def api(path, token="", body=None, expected=200, node=0, key=None, method=None):
    headers = {"Authorization": "Bearer " + token} if token else {}
    if key:
        headers["Idempotency-Key"] = key
    r = requests.request(
        method or ("GET" if body is None else "POST"),
        hosts[node % 2] + "/api/v1/" + path,
        headers=headers,
        json=body,
        timeout=40,
    )
    if r.status_code not in (expected if isinstance(expected, tuple) else (expected,)):
        raise AssertionError((path, r.status_code, expected))
    return r


def login(name, password, register=False):
    body = dict(name=name, password=password)
    if register:
        api("auth/register", body=body, expected=201)
    return api("auth/login", body=body).json()["access_token"]


def compose(*args):
    return command("docker", "compose", *args)


def sql(statement):
    return compose("exec", "-T", "db", "psql", "-U", "postgres", "-Atc", statement)


def check(slot, count):
    observed = sql(
        f"select reserved,(select count(*) from reservations where slot=s.id and status in ('HELD','CONFIRMED')) from slots s where id='{slot}'"
    )
    assert observed == f"{count}|{count}", observed


def room(admin, name, capacity):
    id = api("admin/resources", admin, dict(name=name, capacity=capacity), 201).json()[
        "id"
    ]
    tomorrow = datetime.datetime.now(datetime.timezone.utc).replace(
        hour=14, minute=0, second=0, microsecond=0
    ) + datetime.timedelta(days=2)
    body = dict(
        starts=tomorrow.isoformat(),
        ends=(tomorrow + datetime.timedelta(hours=1)).isoformat(),
    )
    path = f"admin/resources/{id}/slots"
    slot = api(path, admin, body, 201).json()["id"]
    api(path, admin, body, 409)
    return id, slot


def book(user, slot, node=0, key=None, hold=False, expected=201):
    return api(
        "reservations",
        user,
        dict(slot=slot, hold=hold),
        expected,
        node,
        key or uuid.uuid4().hex,
    )


def race(users, slot, cap):
    gate = threading.Barrier(100, timeout=25)

    def attempt(i):
        gate.wait()
        r = book(users[i], slot, i, expected=(201, 409))
        return "ok" if r.status_code == 201 else "conflict"

    row = measure("capacity " + str(cap), 100, 100, attempt)
    assert row["success"] == cap and row["rejected"] == 100 - cap, row
    check(slot, cap)
    return row


def evidence_page(page, title, lines):
    page.set_content(
        "<style>body{background:#122535;color:#d7eff5;font:19px/1.65 monospace;padding:40px}h1{color:#6ce0bd}pre{white-space:pre-wrap}</style><h1></h1><pre></pre>"
    )
    page.locator("h1").evaluate("(e,t)=>e.textContent=t", title)
    page.locator("pre").evaluate("(e,t)=>e.textContent=t", lines)


def main():
    admin = login("admin", admin_password)
    api("resources", expected=401)
    api("resources", "invalid", expected=401)
    nonce = uuid.uuid4().hex[:8]

    def account(i):
        return login("member" + nonce + str(i), secrets.token_hex(18), True)

    with ThreadPoolExecutor(6) as pool:
        users = list(pool.map(account, range(100)))
    user = users[0]
    api("admin/statistics", user, expected=403)
    api(
        "auth/login",
        body=dict(name="member" + nonce + "0", password=secrets.token_hex(16)),
        expected=401,
    )
    id, slot = room(admin, "Atlas Studio", 3)
    meta = "resources/" + id
    assert api(meta, user).headers["X-Cache"] == "miss"
    assert api(meta, user, node=1).headers["X-Cache"] == "hit"
    api(
        "admin/resources/" + id + "/slots",
        admin,
        dict(starts="2020-01-01T00:00:00Z", ends="2019-01-01T00:00:00Z"),
        400,
    )
    api("admin/resources/" + id, admin, dict(active=False), method="PATCH")
    book(user, slot, expected=409)
    api("admin/resources/" + id, admin, dict(active=True), method="PATCH")
    assert api(meta, user, node=1).headers["X-Cache"] == "miss"
    url = "resources/" + id + "/availability"
    assert api(url, user).headers["X-Cache"] == "miss"
    assert api(url, user, node=1).headers["X-Cache"] == "hit"
    key = uuid.uuid4().hex
    reservation = book(user, slot, key=key).json()["id"]
    assert book(user, slot, node=1, key=key).json()["id"] == reservation
    book(user, slot, key=key, hold=True, expected=409)
    book(user, slot, expected=409)
    check(slot, 1)
    assert api(url, user, node=1).json()[0]["available"] == 2
    path = "reservations/" + reservation
    api(path, users[1], expected=403)
    api(path + "/cancel", users[1], {}, 403)
    api("admin/resources/" + id, admin, dict(active=False), 409, method="PATCH")

    cancellation_gate = threading.Barrier(32, timeout=25)

    def cancel(i):
        cancellation_gate.wait()
        assert api(path + "/cancel", user, {}, node=i).json()["status"] == "CANCELLED"
        return "ok"

    rows = [measure("cancel one booking", 32, 32, cancel)]
    check(slot, 0)
    assert (
        int(
            sql(
                f"select count(*) from history where reservation='{reservation}' and status='CANCELLED'"
            )
        )
        == 1
    )
    assert [h["status"] for h in api(path, user).json()["history"]] == [
        "CONFIRMED",
        "CANCELLED",
    ]
    hold = book(user, slot, hold=True).json()["id"]
    assert (
        api("reservations/" + hold + "/confirm", user, {}, node=1).json()["status"]
        == "CONFIRMED"
    )
    exp = book(users[1], slot, hold=True).json()["id"]
    api("admin/resources/" + id, admin, dict(capacity=1), 409, method="PATCH")
    print("Access, idempotency, cache and cancellation passed", flush=True)
    for cap in (1, 10):
        _, s = room(admin, "Meeting room " + str(cap), cap)
        rows.append(race(users, s, cap))
    print("Capacity races passed", flush=True)
    for n in (1, 8, 24):
        for rep in range(2):
            _, s = room(admin, "Lab " + str(n) + "-" + str(rep), 36)

            def submit(i):
                book(users[i], s, i)
                return "ok"

            rows.append(measure("booking", 36, n, submit))
            check(s, 36)
            for fresh in [True, False]:
                target = url + ("?fresh=true" if fresh else "")
                api(target, user)
                misses = []

                def read(i):
                    r = api(target, user, node=i)
                    assert r.headers["X-Cache"] in (
                        ("bypass",) if fresh else ("hit", "miss")
                    )
                    if r.headers["X-Cache"] == "miss":
                        misses.append(i)
                    return "ok"

                row = measure("fresh" if fresh else "cached", 60, n, read)
                row["misses"] = len(misses)
                rows.append(row)
    wait(lambda: api("reservations/" + exp, users[1]).json()["status"] == "EXPIRED", 45)
    check(slot, 1)
    cache_id, cache_slot = room(admin, "Network lab", 1)
    query = "resources/" + cache_id + "/availability"
    assert api(query, user).json()[0]["available"] == 1
    compose("stop", "cache")
    try:
        assert api(query, user, node=1).headers["X-Cache"] == "offline"
        rows.append(race(users, cache_slot, 1))
        assert api(query, user).json()[0]["available"] == 0
    finally:
        compose("start", "cache")
    rows[-1]["scenario"] = "capacity 1 without Redis"
    wait(lambda: api(query, user, node=1).headers["X-Cache"] == "hit")
    assert api(query, user).json()[0]["available"] == 0
    compose("restart", "second")

    def ready():
        try:
            return requests.get(hosts[1] + "/actuator/health/readiness", timeout=2).ok
        except requests.RequestException:
            return False

    wait(ready, 120)
    assert api(path, user, node=1).json()["status"] == "CANCELLED"
    violations = int(
        sql(
            "select count(*) from slots s where reserved>capacity or reserved<>(select count(*) from reservations where slot=s.id and status in ('HELD','CONFIRMED'))"
        )
    )
    assert violations == 0
    report(
        rows,
        violations=violations,
        runtime=compose("exec", "-T", "app", "java", "--version"),
        warmup="100 logins and functional booking, one read before each query series",
    )
    print("Expiry, Redis interruption, recovery and replica restart passed", flush=True)

    def browser(page, shot):
        page.fill("#name", "admin")
        page.fill("#password", admin_password)
        page.click("#signin")
        page.wait_for_selector("#stats span")
        page.select_option("#rooms", id)
        page.get_by_role("button", name="Reserve", exact=True).click()
        page.get_by_text("Atlas Studio · CONFIRMED", exact=True).wait_for()
        shot("booking")
        page.get_by_role("button", name="Cancel", exact=True).click()
        page.get_by_text("Atlas Studio · CANCELLED", exact=True).wait_for()
        page.click("#bookings button")
        page.wait_for_function(
            "document.querySelector('#history').textContent.includes('CANCELLED')"
        )
        shot("history")
        lines = [
            "Two API replicas   /   PostgreSQL reconciliation",
            "",
            f"{'Scenario':32}   HTTP OK    Conflicts   Errors",
        ]
        for row in rows:
            if row["scenario"].startswith(("cancel", "capacity")):
                lines.append(
                    f"{row['scenario']:32} {row['success']:8} {row['rejected']:11} {row['errors']:8}"
                )
        lines += ["", "Counter mismatches or capacity violations    " + str(violations)]
        evidence_page(page, "ReserveHub / Concurrency checks", "\n".join(lines))
        shot("concurrency")

    screenshots(hosts[0], browser, "/swagger-ui/index.html")


if __name__ == "__main__":
    main()
