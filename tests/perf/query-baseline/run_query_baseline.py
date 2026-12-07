"""Run the upstream Kùzu fixture and measure its read-only HTTP requests."""

import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from datetime import datetime, timezone
from http.client import HTTPConnection
from http.server import HTTPServer
import json
from math import ceil
from pathlib import Path
import platform
import re
import subprocess
import sys
from threading import Lock
from time import perf_counter
from urllib.parse import urlencode


class CountingCore(HTTPServer):
    count = 0
    lock = Lock()

    def __init__(self, address, handler):
        class CountingHandler(handler):
            def do_GET(self):
                if self.path == "/internal/v1/public-barrier":
                    with CountingCore.lock:
                        CountingCore.count += 1
                super().do_GET()

        super().__init__(address, CountingHandler)

    @classmethod
    def reads(cls):
        with cls.lock:
            return cls.count


@contextmanager
def query_peer(launch, environment, root, poll, name, options):
    command = [arg for arg in launch if not any(arg.startswith(key + "=") for key in options)]
    command += [f"{key}={value}" for key, value in options.items()]
    path = root / (name + ".log")
    with path.open("wb") as log:
        process = subprocess.Popen(command, env=environment, cwd=root, stdout=log, stderr=subprocess.STDOUT)
        try:
            def started():
                if process.poll() is not None:
                    raise RuntimeError(path.read_text(errors="replace")[-4000:])
                return re.search(r"Tomcat started on port (\d+)", path.read_text(errors="replace"))

            yield int(poll(started, f"{name} startup")[1])
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)


SEARCH = "/api/v1/public/search/"
PATH = "/api/v1/public/network/path?from=confirmed-1&to=confirmed-2"


def read(port, path):
    connection = HTTPConnection("127.0.0.1", port, timeout=5)
    try:
        connection.request("GET", path)
        response = connection.getresponse()
        return {"status": response.status, "body": json.loads(response.read())}
    finally:
        connection.close()


def data(result):
    return result["body"]["data"]


def ids(result):
    return [row["id"] for row in data(result)["items"]]


def benchmark(port, path, repetitions, warmup, concurrent_requests=1):
    for _ in range(warmup):
        assert read(port, path)["status"] == 200
    before = CountingCore.reads()
    def sample(_):
        started = perf_counter()
        result = read(port, path)
        return round((perf_counter() - started) * 1000, 3), result["status"]

    if concurrent_requests == 1:
        observations = list(map(sample, range(repetitions)))
    else:
        with ThreadPoolExecutor(max_workers=concurrent_requests) as pool:
            observations = list(pool.map(sample, range(repetitions)))
    samples, status_codes = zip(*observations)
    statuses = Counter(status_codes)
    assert statuses == {200: repetitions}, (path, statuses)
    elapsed = sorted(samples)
    return {
        "path": path,
        "concurrent_requests": concurrent_requests,
        "statuses": dict(statuses),
        "barrier_reads": CountingCore.reads() - before,
        **{f"p{p}_ms": elapsed[ceil(len(elapsed) * p / 100) - 1] for p in (50, 95, 99)},
        "latency_samples_ms": samples,
    }


def capture(primary_port, launch, environment, root, poll, options):
    pg_search = SEARCH + "achievements"
    kuzu_search = SEARCH + "indexed-achievements"
    workload = {
        "pg_search": pg_search + "?q=graph&dataNature=ALL",
        "kuzu_search": kuzu_search + "?q=graph&dataNature=ALL",
        "pg_facets": SEARCH + "facets?dataNature=ALL",
        "kuzu_facets": SEARCH + "indexed-facets?dataNature=ALL",
        "pg_overview": "/api/v1/public/analytics/overview?dataNature=ALL",
        "kuzu_overview": SEARCH + "indexed-overview?dataNature=ALL",
        "kuzu_detail": kuzu_search + "/paper-real",
        "kuzu_path": PATH,
        "pg_path": PATH,
    }
    with query_peer(launch, environment, root, poll, "pg-query", {
        "--cn.query.kuzu.enabled": "false",
        "--cn.query.kuzu.public-search-enabled": "false",
        "--cn.query.graph.query.mode": "POSTGRES_ONLY",
        "--spring.flyway.enabled": "false",
    }) as pg_port:
        def query(path, port=primary_port):
            return read(port, path)

        contracts = {name: query(path, pg_port if name == "pg_path" else primary_port)
                     for name, path in workload.items()}
        for name, expected in {
            "default_real": ["paper-real"],
            "year_2024": ["paper-demo"],
            "type_patent": [],
            "organization": ["paper-real"],
            "no_hit": [],
        }.items():
            params = {
                "default_real": "q=graph",
                "year_2024": "q=graph&dataNature=ALL&yearFrom=2024&yearTo=2024",
                "type_patent": "q=graph&dataNature=ALL&type=PATENT",
                "organization": "q=graph&dataNature=ALL&organization=Lab+A",
                "no_hit": "q=notfoundtoken&dataNature=ALL",
            }[name]
            pair = {label: query(path + "?" + params) for label, path in
                    (("pg", pg_search), ("kuzu", kuzu_search))}
            contracts[name] = pair
            if name != "organization":
                assert all(item["status"] == 200 and ids(item) == expected for item in pair.values()), (name, pair)
        page_one = query(kuzu_search + "?q=graph&dataNature=ALL&limit=1")
        cursor = data(page_one)["nextCursor"]
        pg_page_one = query(pg_search + "?q=graph&dataNature=ALL&page=1&size=1")
        pg_version = data(pg_page_one).get("queryVersion")
        pg_next = {"q": "graph", "dataNature": "ALL", "page": 2, "size": 1}
        if pg_version:
            pg_next["queryVersion"] = pg_version
        contracts.update({
            "pg_blank_query": query(pg_search + "?dataNature=ALL"),
            "kuzu_blank_query": query(kuzu_search + "?q="),
            "pg_page_one": pg_page_one,
            "pg_page_two": query(pg_search + "?" + urlencode(pg_next)),
            "pg_stale_query_version": query(pg_search + "?" + urlencode({**pg_next, "queryVersion": "stale"})),
            "kuzu_page_one": page_one,
            "kuzu_page_two": query(kuzu_search + "?" + urlencode(
                {"q": "graph", "dataNature": "ALL", "limit": 1, "cursor": cursor})),
            "kuzu_cursor_filter_changed": query(kuzu_search + "?" + urlencode(
                {"q": "graph", "dataNature": "ALL", "limit": 1, "yearFrom": 2024, "cursor": cursor})),
            "kuzu_hidden_detail": query(kuzu_search + "/paper-hidden"),
            "pg_invalid_years": query(pg_search + "?q=graph&yearFrom=2024&yearTo=2023"),
            "kuzu_invalid_years": query(kuzu_search + "?q=graph&yearFrom=2024&yearTo=2023"),
            "kuzu_detail_pg_only": query(kuzu_search + "/paper-real", pg_port),
        })
        assert sorted(ids(contracts["pg_search"])) == sorted(ids(contracts["kuzu_search"])) == ["paper-demo", "paper-real"]
        assert data(contracts["pg_path"])["hopEvidence"][0]["workId"] == data(contracts["kuzu_path"])["hopEvidence"][0]["workId"] == "paper-real"
        assert sorted(ids(contracts["kuzu_page_one"]) + ids(contracts["kuzu_page_two"])) == ["paper-demo", "paper-real"]
        assert contracts["kuzu_hidden_detail"]["status"] == 404
        assert contracts["kuzu_cursor_filter_changed"]["status"] == 409
        before_load = {
            name: benchmark(pg_port if name == "pg_path" else primary_port, path,
                            options.samples, options.warmup)
            for name, path in workload.items()
        }
        parallel_search = {name: benchmark(primary_port, workload[name], options.samples, options.warmup, 8)
                           for name in ("pg_search", "kuzu_search")}
    options.output.write_text(json.dumps({
        "dev_commit": options.revision,
        "timestamp_utc": datetime.now(timezone.utc).isoformat(),
        "platform": platform.platform(),
        "dataset": "Upstream smoke fixture, revision 10, 3 synthetic rows (2 public and 1 private)",
        "core": "Counted loopback public-barrier fixture",
        "kuzu_text_engine": "Kuzu FTS, Lucene disabled",
        "samples_per_route": options.samples,
        "warmup_per_route": options.warmup,
        "contracts": contracts,
        "measurements": before_load,
        "parallel_search": parallel_search,
    }, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print("Baseline saved:", options.output, flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, required=True)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--scratch", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--revision", required=True)
    parser.add_argument("--pg-port", type=int, required=True)
    parser.add_argument("--samples", type=int, default=40)
    parser.add_argument("--warmup", type=int, default=8)
    options = parser.parse_args()
    if options.samples < 1 or options.warmup < 0:
        parser.error("samples must be positive and warmup must be non-negative")
    repo = options.repo.resolve()
    source = repo / "ops/verify/kuzu-isolated-smoke.py"
    original = source.read_text(encoding="utf-8")
    # Add the measurement at the stable revision before the upstream mutation checks.
    before = '                vector_url = "/internal/v1/maintenance/kuzu/similar"'
    before_launch = "            process = subprocess.Popen(\n                [*java,"
    launch_end = "                env=environment, cwd=root, stdout=log, stderr=subprocess.STDOUT, **platform,"
    assert all(original.count(marker) == 1 for marker in (before, before_launch, launch_end))
    instrumented = original.replace(before_launch, "            launch = [*java,")
    instrumented = instrumented.replace(
        launch_end, "            process = subprocess.Popen(\n                launch,\n" + launch_end)
    instrumented = instrumented.replace('"--cn.query.kuzu.reload-interval-ms=250"],',
                                         '"--cn.query.kuzu.reload-interval-ms=250"]')
    instrumented = instrumented.replace(before, "                record(port, launch, environment, root, poll)\n" + before)
    instrumented = instrumented.replace("from http.server import BaseHTTPRequestHandler, HTTPServer",
                                         "from http.server import BaseHTTPRequestHandler")
    sys.argv = [str(source), str(options.jar.resolve()), str(repo / "ops/local/export-kuzu-projection.py"),
                str(options.scratch.resolve()), "--pg-service-port", str(options.pg_port)]
    exec(compile(instrumented, str(source), "exec"), {
        "__file__": str(source), "__name__": "__main__", "HTTPServer": CountingCore,
        "record": lambda *args: capture(*args, options),
    })


if __name__ == "__main__":
    main()
