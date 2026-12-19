import datetime
import json
import math
import os
import platform
import statistics
import subprocess
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from playwright.sync_api import sync_playwright

out = Path("evidence")
out.mkdir(exist_ok=True)


def command(*args):
    return subprocess.check_output(args, text=True).strip()


def report(rows, **extra):
    data = dict(
        commit=command("git", "rev-parse", "HEAD"),
        date=datetime.datetime.now(datetime.timezone.utc).isoformat(),
        os=platform.platform(),
        cpu=next(
            line.split(":")[-1].strip()
            for line in Path("/proc/cpuinfo").read_text().splitlines()
            if "model name" in line
        ),
        cores=os.cpu_count(),
        ram=Path("/proc/meminfo").read_text().splitlines()[0],
        driver=platform.python_version(),
        containers=command("docker", "compose", "images", "--format", "json"),
        rows=rows,
        **extra,
    )
    (out / "results.json").write_text(json.dumps(data, indent=2))


def measure(name, count, concurrency, fn):
    def timed(n):
        start = time.perf_counter()
        status = fn(n)
        return status, 1000 * (time.perf_counter() - start)

    start = time.perf_counter()
    with ThreadPoolExecutor(concurrency) as pool:
        values = list(pool.map(timed, range(count)))
    elapsed = time.perf_counter() - start
    times = sorted(t for _, t in values)
    return dict(
        scenario=name,
        n=count,
        concurrency=concurrency,
        seconds=round(elapsed, 4),
        per_second=round(count / elapsed, 2),
        p50_ms=round(statistics.median(times), 2),
        p95_ms=round(times[math.ceil(0.95 * count) - 1], 2),
        success=sum(s == "ok" for s, _ in values),
        rejected=sum(s == "conflict" for s, _ in values),
        errors=sum(s not in ("ok", "conflict") for s, _ in values),
    )


def wait(fn, timeout=60):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        if fn():
            return
        time.sleep(0.15)
    raise AssertionError("condition timed out")


def screenshots(url, actions, docs):
    with sync_playwright() as pw:
        browser = pw.chromium.launch(channel="chrome")
        page = browser.new_page(viewport={"width": 1440, "height": 970})

        def shot(name):
            page.wait_for_timeout(400)
            page.screenshot(path=out / (name + ".png"), full_page=True)

        page.goto(url)
        actions(page, shot)
        page.goto(url + docs)
        page.locator(".opblock").first.wait_for(timeout=45000)
        page.screenshot(path=out / "swagger.png")
        browser.close()
