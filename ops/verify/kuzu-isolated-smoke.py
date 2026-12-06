"""Smoke-test the packaged Query service with a disposable PostgreSQL and Core fixture."""

import argparse
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import sys
import tempfile
from threading import Thread
import time
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import Request, urlopen

import psycopg
import pyarrow as pa
import pyarrow.parquet as pq


FIXTURE = """
INSERT INTO qry_achievement
    (generation, achievement_id, type, title, title_norm, data_nature, visibility, effective_status,
     aggregate_version, revision, publication_year)
VALUES
    ('gen0001', 'paper-real', 'PAPER', 'Graph indexing', 'graph indexing', 'REAL', 'PUBLIC', 'EFFECTIVE', 1, 10, 2023),
    ('gen0001', 'paper-demo', 'PAPER', 'Graph analytics', 'graph analytics', 'SIMULATED', 'PUBLIC', 'EFFECTIVE', 1, 10, 2024),
    ('gen0001', 'paper-hidden', 'PAPER', 'Graph runtime', 'graph runtime', 'REAL', 'PRIVATE', 'EFFECTIVE', 1, 10, 2023);
INSERT INTO qry_contribution (generation, achievement_id, scholar_id, role, relation_state)
VALUES
    ('gen0001', 'paper-real', 'confirmed-1', 'AUTHOR', 'AUTO'),
    ('gen0001', 'paper-real', 'confirmed-2', 'AUTHOR', 'SELF_CONFIRMED'),
    ('gen0001', 'paper-real', 'pending', 'AUTHOR', 'PENDING_VERIFY'),
    ('gen0001', 'paper-hidden', 'hidden-author', 'AUTHOR', 'AUTO');
INSERT INTO qry_achievement_topic (generation, achievement_id, topic_id, canonical_name)
VALUES ('gen0001', 'paper-real', 'topic-graph', 'Graph');
INSERT INTO qry_contribution_org (generation, achievement_id, scholar_id, organization)
VALUES ('gen0001', 'paper-real', 'confirmed-1', 'Lab A');
INSERT INTO qry_coauthor_edge (generation, achievement_id, scholar_a, scholar_b)
VALUES ('gen0001', 'paper-real', 'confirmed-1', 'confirmed-2');
UPDATE qry_consumer_state
SET received_revision = 10, highest_seen_revision = 10, published_revision = 10
WHERE consumer_id = 'query';
"""


@contextmanager
def core_fixture():
    revision = [10]

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path != "/internal/v1/public-barrier":
                self.send_error(404)
                return
            payload = json.dumps({"code": "OK", "data": {
                "catalogRevision": revision[0], "requiredPublicRevision": revision[0],
            }}).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def log_message(self, *_args):
            pass

    with HTTPServer(("127.0.0.1", 0), Handler) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server.server_port, revision
        finally:
            server.shutdown()
            thread.join(timeout=5)


def poll(read, description):
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        result = read()
        if result:
            return result
        time.sleep(0.25)
    raise RuntimeError(f"Timed out waiting for {description}")


def call(port, path, token=None, body=None):
    url = f"http://127.0.0.1:{port}{path}"
    headers = {"X-Service-Name": "core", "X-Service-Token": token} if token else {}
    if body is not None:
        headers["Content-Type"] = "application/json"
        body = json.dumps(body).encode()
    try:
        response = urlopen(Request(url, data=body, headers=headers), timeout=5)
    except HTTPError as exc:
        response = exc
    with response:
        return response.status, json.load(response)


def request(port, query, token=None):
    return call(port, f"/internal/v1/maintenance/kuzu/search?q=graph{query}", token)


def assert_search(port, token, revision, nature, expected):
    status, payload = request(port, f"&dataNature={nature}", token)
    if status != 200:
        raise AssertionError(f"Expected successful Kùzu search, got {status}: {payload}")
    result = payload["data"]
    assert result["publishedRevision"] == revision
    assert result["dataNatureScope"] == nature
    assert {item["id"] for item in result["items"]} == expected


def smoke(
    jar: Path, exporter: Path, pg_bin: Path | None, parent: Path,
    k6: Path | None = None, *, pg_service_port: int | None = None,
):
    parent.mkdir(parents=True, exist_ok=True)
    root = Path(tempfile.mkdtemp(prefix="cn-kuzu-smoke-", dir=parent)).resolve()
    print(f"Smoke test work directory: {root}", flush=True)
    database = root / "pg"
    token = secrets.token_urlsafe(24)
    if pg_service_port is None:
        with socket.socket() as port_probe:
            port_probe.bind(("127.0.0.1", 0))
            pg_port = port_probe.getsockname()[1]
        pg_database = "postgres"
        password = secrets.token_urlsafe(24)
    else:
        pg_port = pg_service_port
        pg_database = "cn_kuzu_smoke"
        password = os.environ["CN_KUZU_SMOKE_PG_PASSWORD"]
    connection_settings = {
        "host": "127.0.0.1", "port": pg_port, "user": "cn_smoke",
        "dbname": pg_database, "password": password, "connect_timeout": 5,
    }

    environment = {
        key: value for key, value in os.environ.items()
        if not key.startswith(("PG", "SPRING_", "CN_", "SMTP_"))
    }
    environment.update(
        PGHOST="127.0.0.1", PGPORT=str(pg_port), PGUSER="cn_smoke",
        PGDATABASE=pg_database, PGPASSWORD=password, SMTP_ENABLED="false",
        SPRING_DATASOURCE_PASSWORD=password, SPRING_FLYWAY_PASSWORD=password,
        CN_QUERY_INBOUND_CORE_TOKEN=token,
    )
    platform = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {}

    def run(args, *, capture=False, extra_env=None):
        result = subprocess.run(
            [str(arg) for arg in args], cwd=root, env={**environment, **(extra_env or {})}, timeout=90, check=True,
            text=True, stdout=subprocess.PIPE if capture else None, **platform,
        )
        return result.stdout.strip() if capture else None

    pg_ctl = None
    if pg_bin is not None:
        pg_ctl = pg_bin / "pg_ctl"
        password_file = root / "pg-password"
        password_file.write_text(password + "\n", encoding="ascii")
        try:
            run([
                pg_bin / "initdb", "-D", database, "--username=cn_smoke", f"--pwfile={password_file}",
                "--auth-local=scram-sha-256", "--auth-host=scram-sha-256", "--no-locale", "--encoding=UTF8",
            ], capture=True)
        finally:
            password_file.unlink()

        config_path = database / "postgresql.conf"
        with config_path.open("a", encoding="ascii") as config:
            config.write(
                f"\nlisten_addresses = '127.0.0.1'\nport = {pg_port}"
                "\nunix_socket_directories = ''\nshared_buffers = '24MB'\nmax_connections = 12\n"
            )
    else:
        with psycopg.connect(**connection_settings) as connection:
            if connection.info.server_version // 10000 != 16:
                raise RuntimeError("Kùzu smoke requires a PostgreSQL 16 service")
            occupied, = connection.execute("""
                SELECT EXISTS (
                    SELECT 1 FROM pg_catalog.pg_namespace
                    WHERE nspname NOT IN ('information_schema', 'public') AND nspname !~ '^pg_'
                    UNION ALL
                    SELECT 1 FROM pg_catalog.pg_class WHERE relnamespace = 'public'::regnamespace
                )
                """).fetchone()
            if occupied:
                raise RuntimeError("Kùzu smoke requires a fresh cn_kuzu_smoke database")

    java = ["java", "-Xmx224m", "-XX:ActiveProcessorCount=1", f"-Djava.io.tmpdir={root}"]
    builder = [
        *java, "-Dloader.main=com.cognitanexus.query.kuzu.KuzuSnapshotBuilder",
        "-cp", jar, "org.springframework.boot.loader.launch.PropertiesLauncher",
    ]
    snapshots = root / "snapshots"
    log_path = root / "query.log"

    def publish(works, scholars, authorships):
        output = Path(run([sys.executable, exporter, root / "exports", "--shard-rows", 1], capture=True))
        manifest = output / "manifest.properties"
        lines = dict(line.split("=", 1) for line in manifest.read_text().splitlines())
        assert [int(lines[key]) for key in ("works", "scholars", "authorships")] == [works, scholars, authorships]
        embeddings = output / "embeddings"
        embeddings.mkdir()
        pq.write_table(pa.table({
            "id": ["paper-real", "paper-demo"],
            "embedding": pa.array([[1, 0, 0], [0, 1, 0]], type=pa.list_(pa.float32(), 3)),
        }), embeddings / "part-000.parquet", compression="zstd")
        with manifest.open("a", encoding="ascii") as stream:
            stream.write("embedding_model=fixture-v1\nembedding_dimension=3\nembeddings=2\n")
        snapshot = run([*builder, "build", snapshots, output, "128"], capture=True)
        bitmap = root / "work-ids.bloom"
        bloom_key = run([
            sys.executable, exporter.with_name("build-kuzu-id-bloom.py"), output, snapshot, bitmap,
        ], capture=True)
        assert bloom_key == f"cn:query:kuzu:bloom:v1:{snapshot}:{lines['revision']}"
        assert bitmap.read_bytes() == b"CNBLM001\x0a\xf5\x54"
        run([*builder, "publish", snapshots, snapshot, "128"])

    def seed(statement):
        with psycopg.connect(**connection_settings) as connection:
            connection.execute(statement)

    url = f"jdbc:postgresql://127.0.0.1:{pg_port}/{pg_database}"
    try:
        if pg_ctl is not None:
            run([pg_ctl, "-D", database, "-l", root / "postgres.log", "-w", "-t", "15", "start"])
        with core_fixture() as (core_port, revision), log_path.open("wb") as log:
            process = subprocess.Popen(
                [*java, "-jar", str(jar), "--server.address=127.0.0.1", "--server.port=0",
                 f"--spring.datasource.url={url}", "--spring.datasource.username=cn_smoke",
                 "--spring.datasource.hikari.maximum-pool-size=4",
                 "--spring.datasource.hikari.minimum-idle=1",
                 f"--spring.flyway.url={url}", "--spring.flyway.user=cn_smoke",
                 "--management.health.redis.enabled=false",
                 "--management.endpoints.web.exposure.include=health,info,prometheus",
                 "--spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.neo4j.Neo4jAutoConfiguration",
                 f"--cn.core.base-url=http://127.0.0.1:{core_port}",
                 "--cn.projection.worker-enabled=false", "--cn.query.kuzu.enabled=true",
                 "--cn.query.kuzu.incremental-enabled=true", "--cn.query.kuzu.incremental-interval-ms=250",
                 "--cn.query.kuzu.public-search-enabled=true",
                 "--cn.query.graph.query.mode=KUZU_STRICT",
                 f"--cn.query.kuzu.snapshot-root={snapshots}", "--cn.query.kuzu.buffer-mib=128",
                 "--cn.query.kuzu.reload-interval-ms=250"],
                env=environment, cwd=root, stdout=log, stderr=subprocess.STDOUT, **platform,
            )
            try:
                def read_port():
                    if process.poll() is not None:
                        raise RuntimeError("Query exited during startup")
                    return re.search(r"Tomcat started on port (\d+)", log_path.read_text(errors="replace"))

                port = int(poll(read_port, "Query startup")[1])
                seed(FIXTURE)
                assert request(port, "")[0] == 403
                assert request(port, "", token)[0] == 503
                publish(2, 2, 2)
                poll(lambda: request(port, "", token)[0] == 200, "initial Kùzu snapshot")
                assert_search(port, token, 10, "REAL", {"paper-real"})
                assert_search(port, token, 10, "ALL", {"paper-real", "paper-demo"})
                indexed_url = "/api/v1/public/search/indexed-achievements/"
                status, lookup = call(port, indexed_url + "paper-real")
                assert status == 200 and lookup["data"]["publishedRevision"] == 10, lookup
                assert call(port, indexed_url + "paper-demo")[0] == 404
                assert call(port, indexed_url + "paper-demo?dataNature=ALL")[0] == 200
                assert call(port, indexed_url + "paper-hidden")[0] == 404
                vector_url = "/internal/v1/maintenance/kuzu/similar"
                vector = {"model": "fixture-v1", "embedding": [1, 0, 0], "limit": 2}
                assert call(port, vector_url, body=vector)[0] == 403
                status, real_neighbors = call(port, vector_url, token, vector)
                assert status == 200, real_neighbors
                assert [item["id"] for item in real_neighbors["data"]["items"]] == ["paper-real"]
                status, all_neighbors = call(port, vector_url, token, {**vector, "dataNature": "ALL"})
                assert status == 200, all_neighbors
                assert [item["id"] for item in all_neighbors["data"]["items"]] == ["paper-real", "paper-demo"]
                assert call(port, vector_url, token, {**vector, "model": "other-model"})[0] == 400
                assert call(port, vector_url, token, {**vector, "embedding": [0, 0, 0]})[0] == 400
                search_url = "/api/v1/public/search/indexed-achievements?"
                search_params = {"q": "graph", "dataNature": "ALL", "limit": 1}
                status, first_page = call(port, search_url + urlencode(search_params))
                assert status == 200, first_page
                cursor = first_page["data"]["nextCursor"]
                status, second_page = call(port, search_url + urlencode({**search_params, "cursor": cursor}))
                assert status == 200, second_page
                assert second_page["data"].get("nextCursor") is None
                items = first_page["data"]["items"] + second_page["data"]["items"]
                assert {item["id"] for item in items} == {"paper-real", "paper-demo"}
                status, scoped_search = call(port, search_url + urlencode({
                    "q": "graph", "topic": "topic-graph", "organization": "Lab A",
                }))
                assert status == 200 and [item["id"] for item in scoped_search["data"]["items"]] == ["paper-real"]
                status, by_year = call(port, search_url + urlencode({
                    "q": "graph", "dataNature": "ALL", "yearFrom": 2024, "yearTo": 2024,
                }))
                assert status == 200 and [item["id"] for item in by_year["data"]["items"]] == ["paper-demo"], by_year
                assert call(port, search_url + "q=graph&yearFrom=2024&yearTo=2023")[0] == 400
                path_url = "/api/v1/public/network/path?from=confirmed-1&to=confirmed-2"
                status, path = call(port, path_url + "&topic=topic-graph&organization=Lab%20A")
                assert status == 200 and path["data"]["reachable"], path
                assert path["data"]["hopEvidence"][0]["workId"] == "paper-real", path
                status, filtered = call(port, path_url + "&topic=unrelated-topic")
                assert status == 200 and not filtered["data"]["reachable"], filtered

                if k6 is not None:
                    cases = root / "load-cases.json"
                    cases.write_text(json.dumps([
                        {"kind": "search", "q": "graph", "dataNature": "ALL"},
                        {"kind": "work", "id": "paper-demo", "dataNature": "SIMULATED"},
                        {"kind": "work", "id": "paper-hidden", "dataNature": "ALL", "expectedStatus": 404},
                        {"kind": "path", "from": "confirmed-1", "to": "confirmed-2", "dataNature": "ALL"},
                    ]), encoding="utf-8")
                    scenario = exporter.parents[2] / "tests" / "perf" / "load-kuzu.js"
                    summary = run([k6, "run", "--quiet", scenario], capture=True, extra_env={
                        "K6_NO_USAGE_REPORT": "true",
                        "CN_TEST_QUERY_URL": f"http://127.0.0.1:{port}",
                        "CN_TEST_CASES": str(cases), "CN_TEST_VUS": "2",
                        "CN_TEST_RAMP": "1s", "CN_TEST_DURATION": "2s",
                    })
                    print(summary, flush=True)

                event = {
                    "consumerId": "query", "events": [{
                        "eventId": "smoke-claim-before-withdrawal", "eventType": "ClaimDecided",
                        "schemaVersion": 1, "catalogRevision": 11, "payload": {},
                    }],
                }
                revision[0] = 11
                status, receipt = call(port, "/internal/v1/inbox/batches", token, event)
                assert status == 200 and receipt["data"]["publishedRevision"] == 11, receipt
                poll(lambda: request(port, "", token)[0] == 200, "empty revision for current vector index")
                status, still_current = call(port, vector_url, token, vector)
                assert status == 200 and still_current["data"]["publishedRevision"] == 11, still_current
                assert [item["id"] for item in still_current["data"]["items"]] == ["paper-real"]

                revision[0] = 12
                status, failure = request(port, "", token)
                assert status == 503 and failure["code"] == "VIEW_UPDATING"
                event["events"] = [{
                        "eventId": "smoke-tighten", "eventType": "PublicVisibilityTightened",
                        "schemaVersion": 1, "catalogRevision": 12,
                        "payload": {"achievementId": "paper-real"},
                }]
                status, receipt = call(port, "/internal/v1/inbox/batches", token, event)
                assert status == 200 and receipt["data"]["publishedRevision"] == 12, receipt
                poll(lambda: request(port, "", token)[0] == 200, "incrementally updated Kùzu snapshot")
                assert_search(port, token, 12, "ALL", {"paper-demo"})
                assert call(port, indexed_url + "paper-real")[0] == 404
                status, stale_vector = call(port, vector_url, token, vector)
                assert status == 503 and stale_vector["code"] == "VIEW_UPDATING", stale_vector
                status, expired = call(port, search_url + urlencode({**search_params, "cursor": cursor}))
                assert status == 409 and expired["code"] == "VERSION_CONFLICT", expired
                status, after_withdrawal = call(port, path_url)
                assert status == 200 and not after_withdrawal["data"]["reachable"], after_withdrawal
                status, duplicate = call(port, "/internal/v1/inbox/batches", token, event)
                assert status == 200 and duplicate["data"]["duplicated"] == 1, duplicate

                event["events"] = [{
                    "eventId": "smoke-upsert", "eventType": "CatalogChangeCommitted",
                    "schemaVersion": 1, "catalogRevision": 13,
                    "payload": {
                        "changeKind": "UPSERT", "achievementId": "paper-added", "type": "PAPER",
                        "title": "Graph optimization", "dataNature": "REAL", "visibility": "PUBLIC",
                        "effectiveStatus": "EFFECTIVE", "publicationYear": 2025,
                    },
                }, {
                    "eventId": "smoke-claim", "eventType": "ClaimDecided",
                    "schemaVersion": 1, "catalogRevision": 14, "payload": {},
                }]
                revision[0] = 14
                status, receipt = call(port, "/internal/v1/inbox/batches", token, event)
                assert status == 200 and receipt["data"]["publishedRevision"] == 14, receipt
                poll(lambda: request(port, "", token)[0] == 200, "Kùzu upsert and empty revision")
                assert_search(port, token, 14, "REAL", {"paper-added"})
                status, new_year = call(port, search_url + "q=graph&yearFrom=2025&yearTo=2025")
                assert status == 200 and [item["id"] for item in new_year["data"]["items"]] == ["paper-added"], new_year
                status, still_stale = call(port, vector_url, token, vector)
                assert status == 503 and still_stale["code"] == "VIEW_UPDATING", still_stale

                event["events"] = [{
                    "eventId": "smoke-unsupported", "eventType": "UnsupportedFixtureEvent",
                    "schemaVersion": 1, "catalogRevision": 15, "payload": {},
                }]
                status, isolated = call(port, "/internal/v1/inbox/batches", token, event)
                assert status == 200 and isolated["data"]["publishedRevision"] == 14, isolated
                assert isolated["data"]["isolated"] == 1, isolated

                # A publication without the corresponding capture marker requires a new baseline.
                seed("UPDATE qry_consumer_state SET published_revision=15 WHERE consumer_id='query'")
                def scrape_after_gap():
                    try:
                        with urlopen(f"http://127.0.0.1:{port}/actuator/prometheus", timeout=5) as response:
                            sample = response.read().decode()
                    except TimeoutError:
                        return None
                    blocked = re.search(r'^cn_kuzu_replay_total\{outcome="blocked"\}\s+(\d+)', sample, re.M)
                    if blocked and int(blocked[1]) > 0 and "cn_kuzu_source_revision 15.0" in sample:
                        return sample
                    return None

                metrics = poll(scrape_after_gap, "Prometheus replay gap and source watermark")
                assert "cn_kuzu_projection_revision 14.0" in metrics
                assert "cn_kuzu_search_duration_seconds_bucket" in metrics
                assert "cn_query_inbox_publish_lag 1.0" in metrics
                assert "cn_query_inbox_isolated_total 1.0" in metrics
                assert "cn_query_internal_denied_total 2.0" in metrics
                assert request(port, "", token)[0] == 503
            finally:
                process.terminate()
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)
    except Exception:
        if log_path.is_file():
            print("\n".join(log_path.read_text(errors="replace").splitlines()[-35:]), file=sys.stderr)
        raise
    finally:
        if pg_ctl is not None and (database / "postmaster.pid").exists():
            run([pg_ctl, "-D", database, "-m", "fast", "-w", "-t", "15", "stop"])
    print("PASS: PostgreSQL export, Kuzu BM25/HNSW, Inbox replay, authorization, revocation, metrics and gap rejection")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("exporter", type=Path)
    parser.add_argument("scratch_parent", type=Path)
    postgres = parser.add_mutually_exclusive_group(required=True)
    postgres.add_argument("--pg-bin", type=Path, help="directory containing local PostgreSQL binaries")
    postgres.add_argument("--pg-service-port", type=int, help="port of a disposable PostgreSQL 16 service on loopback")
    parser.add_argument("--k6-bin", type=Path)
    args = parser.parse_args()
    if args.pg_service_port is not None:
        if not 1 <= args.pg_service_port <= 65535:
            parser.error("--pg-service-port must be between 1 and 65535")
        if not os.environ.get("CN_KUZU_SMOKE_PG_PASSWORD"):
            parser.error("--pg-service-port requires CN_KUZU_SMOKE_PG_PASSWORD")
    smoke(args.jar.resolve(strict=True), args.exporter.resolve(strict=True),
          args.pg_bin.resolve(strict=True) if args.pg_bin else None, args.scratch_parent.resolve(),
          args.k6_bin.resolve(strict=True) if args.k6_bin else None, pg_service_port=args.pg_service_port)


if __name__ == "__main__":
    main()
